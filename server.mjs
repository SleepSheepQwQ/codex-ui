#!/usr/bin/env node
// codex-ui bridge: HTTP static server + WebSocket <-> `codex app-server --stdio`
// No native modules. No PTY. The agent process is the real codex in PATH.

import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { WebSocketServer } from 'ws';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || '127.0.0.1';
const CODEX_BIN = process.env.CODEX_BIN || 'codex';
const WORKDIR = process.env.CODEX_CWD || process.env.HOME || '.';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.json': 'application/json; charset=utf-8',
};

/* ------------------------------------------------------------------ state */

let child = null;
let childUp = false;
let seq = 1;
const waiters = new Map();      // our rpc id -> {resolve, reject, timer}
const clients = new Set();      // browser sockets
const recent = [];              // ring buffer of last events, for late-joining pages
const requests = new Map();     // only outstanding requests may be replayed
let initialization = null;      // one handshake per stdio connection, not per WebSocket
const bridgeId = randomUUID();
let eventSequence = 0;
let backendGeneration = 0;

// JSON-RPC permits numeric and string IDs. Keep the original ID on the wire,
// but normalize Map keys so request resolution cannot miss on a type mismatch.
function requestKey(id) {
  return String(id);
}

function remember(obj) {
  recent.push(obj);
  if (recent.length > 400) recent.shift();
}

function broadcast(obj) {
  if (obj.type === 'note') {
    obj = { ...obj, eventId: `${bridgeId}:${++eventSequence}` };
    remember(obj);
  }
  const data = JSON.stringify(obj);
  for (const ws of clients) if (ws.readyState === 1) ws.send(data);
}

/* ------------------------------------------------------------ codex child */

function startChild() {
  backendGeneration++;
  child = spawn(CODEX_BIN, ['app-server', '--stdio'], {
    cwd: WORKDIR,
    env: process.env,
    stdio: ['pipe', 'pipe', 'pipe'],
  });
  childUp = true;
  console.log(`[bridge] codex app-server pid=${child.pid} cwd=${WORKDIR}`);

  let buf = '';
  child.stdout.setEncoding('utf8');
  child.stdout.on('data', (chunk) => {
    buf += chunk;
    let nl;
    while ((nl = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, nl).trim();
      buf = buf.slice(nl + 1);
      if (!line) continue;
      let msg;
      try { msg = JSON.parse(line); } catch { continue; }
      handleFromCodex(msg);
    }
  });

  child.stderr.setEncoding('utf8');
  child.stderr.on('data', (d) => {
    const text = String(d).trim();
    if (text) console.error('[codex:stderr]', text.slice(0, 400));
  });

  child.on('exit', (code, signal) => {
    childUp = false;
    initialization = null;
    requests.clear();
    recent.length = 0;
    console.error(`[bridge] codex exited code=${code} signal=${signal}`);
    for (const [, w] of waiters) { clearTimeout(w.timer); w.reject(new Error('codex exited')); }
    waiters.clear();
    broadcast({ type: 'bridge', state: 'exited', code, signal });
    setTimeout(() => { if (!childUp) startChild(); }, 700);
  });

  broadcast({ type: 'bridge', state: 'started', pid: child.pid, cwd: WORKDIR });
}

function handleFromCodex(msg) {
  // response to one of our calls
  if (msg.id !== undefined && msg.method === undefined) {
    const w = waiters.get(msg.id);
    if (!w) return;
    waiters.delete(msg.id);
    clearTimeout(w.timer);
    if (msg.error) w.reject(new Error(msg.error.message || JSON.stringify(msg.error)));
    else w.resolve(msg.result);
    return;
  }
  // server -> client request (approval etc): forward, expect a respond frame
  if (msg.id !== undefined && msg.method) {
    const request = { type: 'request', id: msg.id, method: msg.method, params: msg.params, backendId: `${bridgeId}:${backendGeneration}` };
    requests.set(requestKey(msg.id), request);
    broadcast(request);
    return;
  }
  // notification
  if (msg.method === 'serverRequest/resolved') {
    const requestId = msg.params?.requestId;
    if (requestId !== undefined && requestId !== null) {
      requests.delete(requestKey(requestId));
    }
  }
  if (msg.method) broadcast({ type: 'note', method: msg.method, params: msg.params });
}

function initialize(params, timeoutMs) {
  if (initialization) return initialization;
  const backend = child;
  initialization = rpc('initialize', params, timeoutMs).then(result => {
    if (backend !== child || !childUp) throw new Error('codex exited');
    backend.stdin.write(JSON.stringify({ jsonrpc: '2.0', method: 'initialized' }) + '\n');
    return result;
  }).catch(error => {
    if (backend === child) initialization = null;
    throw error;
  });
  return initialization;
}

function rpc(method, params, timeoutMs = 30000) {
  if (!child || !childUp || !child.stdin.writable) {
    return Promise.reject(new Error('codex backend not running'));
  }
  const id = seq++;
  const payload = JSON.stringify({ jsonrpc: '2.0', id, method, params: params || {} });
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      waiters.delete(id);
      reject(new Error(`${method} timed out after ${timeoutMs}ms`));
    }, timeoutMs);
    waiters.set(id, { resolve, reject, timer });
    child.stdin.write(payload + '\n');
  });
}

function respondToCodex(id, result, error, backendId) {
  if (!child || !childUp || !child.stdin.writable) return false;
  const request = requests.get(requestKey(id));
  if (!request || (backendId !== undefined && request.backendId !== backendId)) return false;
  requests.delete(requestKey(id));
  const payload = error
    ? { jsonrpc: '2.0', id, error }
    : { jsonrpc: '2.0', id, result: result || {} };
  child.stdin.write(JSON.stringify(payload) + '\n');
  return true;
}

/* -------------------------------------------------------------------- http */

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');

  if (url.pathname === '/api/health') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, codex: childUp, pid: child?.pid ?? null, cwd: WORKDIR, node: process.version }));
    return;
  }

  let rel = url.pathname === '/' ? '/index.html' : url.pathname;
  rel = path.normalize(rel).replace(/^(\.\.[/\\])+/, '');
  const file = path.join(__dirname, 'public', rel);

  fs.readFile(file, (err, data) => {
    if (err) {
      res.writeHead(404, { 'content-type': 'text/plain; charset=utf-8' });
      res.end('not found');
      return;
    }
    res.writeHead(200, {
      'content-type': MIME[path.extname(file)] || 'application/octet-stream',
      'cache-control': 'no-store',
    });
    res.end(data);
  });
});

/* --------------------------------------------------------------------- ws */

const wss = new WebSocketServer({ server, path: '/ws' });

wss.on('connection', (ws) => {
  clients.add(ws);
  ws.send(JSON.stringify({ type: 'bridge', state: childUp ? 'started' : 'pending', pid: child?.pid ?? null, cwd: WORKDIR }));
  // replay recent traffic so a refreshed page re-renders the running turn
  for (const ev of recent.slice(-120)) ws.send(JSON.stringify({ ...ev, replay: true }));
  for (const request of requests.values()) ws.send(JSON.stringify(request));

  ws.on('message', async (raw) => {
    let msg;
    try { msg = JSON.parse(String(raw)); } catch { return; }

    if (msg.type === 'call') {
      try {
        const timeout = msg.timeoutMs || 60000;
        const result = msg.method === 'initialize'
          ? await initialize(msg.params, timeout)
          : await rpc(msg.method, msg.params, timeout);
        ws.send(JSON.stringify({ type: 'result', id: msg.id, result }));
      } catch (e) {
        ws.send(JSON.stringify({ type: 'error', id: msg.id, message: e.message }));
      }
      return;
    }

    if (msg.type === 'respond') {
      const ok = respondToCodex(msg.id, msg.result, msg.error, msg.backendId);
      if (!ok) ws.send(JSON.stringify({ type: 'error', message: 'request no longer pending' }));
    }
  });

  ws.on('close', () => clients.delete(ws));
  ws.on('error', () => clients.delete(ws));
});

/* ------------------------------------------------------------------ spawn */

startChild();

server.listen(PORT, HOST, () => {
  console.log(`[bridge] http://${HOST}:${server.address().port}`);
});

for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    try { child?.kill(); } catch {}
    process.exit(0);
  });
}
