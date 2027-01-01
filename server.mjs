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
import { BackendLifecycle, listenBeforeBackend } from './lib/backend-lifecycle.mjs';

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

let seq = 1;
const waiters = new Map();      // our rpc id -> {resolve, reject, timer}
const clients = new Set();      // browser sockets
const recent = [];              // ring buffer of last events, for late-joining pages
const requests = new Map();     // only outstanding requests may be replayed
let initialization = null;      // one handshake per stdio connection, not per WebSocket
const bridgeId = randomUUID();
let eventSequence = 0;
const backend = new BackendLifecycle({
  spawnBackend: () => spawn(CODEX_BIN, ['app-server', '--stdio'], {
    cwd: WORKDIR,
    env: process.env,
    stdio: ['pipe', 'pipe', 'pipe'],
  }),
});
let taskService = null;
let taskHandler = null;
let shuttingDown = false;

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

backend.on('state', status => {
  if (status.state === 'running') {
    console.log(`[bridge] codex app-server pid=${status.pid} cwd=${WORKDIR}`);
    broadcast({ type: 'bridge', state: 'started', pid: status.pid, cwd: WORKDIR });
  } else if (status.state === 'backoff' || status.state === 'exhausted') {
    console.error(`[bridge] backend ${status.state} generation=${status.generation} restarts=${status.restartsUsed}`);
  }
});
backend.on('stderr', data => {
  const text = data.trim();
  if (text) console.error('[codex:stderr]', text.slice(0, 400));
});
backend.on('unavailable', ({ code, signal, error }) => {
  initialization = null;
  requests.clear();
  recent.length = 0;
  // 发送结果不确定的在途 RPC 只能失败，绝不跨代次自动重发。
  for (const [, w] of waiters) { clearTimeout(w.timer); w.reject(error || new Error('codex exited')); }
  waiters.clear();
  broadcast({ type: 'bridge', state: 'exited', code, signal, message: error?.message });
});
backend.on('message', handleFromCodex);

function handleFromCodex(msg, generation) {
  // response to one of our calls
  if (msg.id !== undefined && msg.method === undefined) {
    const key = requestKey(msg.id);
    const w = waiters.get(key);
    if (!w || w.generation !== generation) return;
    waiters.delete(key);
    clearTimeout(w.timer);
    if (msg.error) w.reject(new Error(msg.error.message || JSON.stringify(msg.error)));
    else w.resolve(msg.result);
    return;
  }
  // server -> client request (approval etc): forward, expect a respond frame
  if (msg.id !== undefined && msg.method) {
    const request = { type: 'request', id: msg.id, method: msg.method, params: msg.params, backendId: `${bridgeId}:${generation}` };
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
  const generation = backend.generation;
  initialization = rpc('initialize', params, timeoutMs).then(result => {
    if (generation !== backend.generation || !backend.send({ jsonrpc: '2.0', method: 'initialized' })) throw new Error('codex exited');
    return result;
  }).catch(error => {
    if (generation === backend.generation) initialization = null;
    throw error;
  });
  return initialization;
}

function rpc(method, params, timeoutMs = 30000) {
  if (!backend.running || !backend.child.stdin.writable) {
    return Promise.reject(new Error('codex backend not running'));
  }
  const id = seq++;
  const key = requestKey(id);
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      waiters.delete(key);
      reject(new Error(`${method} timed out after ${timeoutMs}ms`));
    }, timeoutMs);
    waiters.set(key, { resolve, reject, timer, generation: backend.generation });
    if (!backend.send({ jsonrpc: '2.0', id, method, params: params || {} })) {
      waiters.delete(key);
      clearTimeout(timer);
      reject(new Error('codex backend not running'));
    }
  });
}

function respondToCodex(id, result, error, backendId) {
  if (!backend.running || !backend.child.stdin.writable) return false;
  const request = requests.get(requestKey(id));
  if (!request || (backendId !== undefined && request.backendId !== backendId)) return false;
  requests.delete(requestKey(id));
  const payload = error
    ? { jsonrpc: '2.0', id, error }
    : { jsonrpc: '2.0', id, result: result || {} };
  return backend.send(payload);
}

/* -------------------------------------------------------------------- http */

const server = http.createServer(async (req, res) => {
  if (taskHandler) {
    try { if (await taskHandler(req, res)) return; }
    catch (error) {
      console.error('[bridge] task board request failed:', error.message);
      if (!res.headersSent) res.writeHead(503, { 'content-type': 'application/json' });
      if (!res.writableEnded) res.end(JSON.stringify({ error: 'task board unavailable' }));
      return;
    }
  }
  const url = new URL(req.url, 'http://localhost');

  if (url.pathname === '/api/health') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, codex: backend.running, pid: backend.child?.pid ?? null, backendState: backend.state, generation: backend.generation, cwd: WORKDIR, node: process.version }));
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
wss.on('error', error => console.error('[bridge] websocket server error:', error.message));

wss.on('connection', (ws) => {
  clients.add(ws);
  ws.send(JSON.stringify({ type: 'bridge', state: backend.running ? 'started' : 'pending', pid: backend.child?.pid ?? null, cwd: WORKDIR }));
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
        if (ws.readyState === 1) ws.send(JSON.stringify({ type: 'result', id: msg.id, result }));
      } catch (e) {
        if (ws.readyState === 1) ws.send(JSON.stringify({ type: 'error', id: msg.id, message: e.message }));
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

let shutdownPromise;
function shutdown() {
  if (shutdownPromise) return shutdownPromise;
  shuttingDown = true;
  // 关闭新连接与浏览器长连接，同时等待后端真正退出，不能 process.exit 留下孩子。
  const httpClosed = new Promise(resolve => server.close(resolve));
  for (const ws of clients) ws.terminate();
  const socketsClosed = new Promise(resolve => wss.close(resolve));
  // server.close 只停止接收连接，未传完正文的 HTTP 请求必须主动断开。
  // 放在 close 之后，避免关闭旧连接与接收新连接之间出现竞态；升级的 WS 已单独终止。
  server.closeIdleConnections();
  server.closeAllConnections();
  shutdownPromise = Promise.all([backend.stop(), httpClosed, socketsClosed]).finally(() => {
    try { taskService?.close(); } catch (error) { console.error('[bridge] task board close failed:', error.message); }
  });
  return shutdownPromise;
}

for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => { void shutdown(); });

try {
  await listenBeforeBackend(server, { port: PORT, host: HOST, startBackend: async address => {
    if (shuttingDown) return;
    const originHost = address.family === 'IPv6' ? `[${address.address}]` : address.address;
    const origin = new URL(`http://${originHost}:${address.port}`).origin;
    if (process.env.CODEX_UI_TASKS === '1') {
      try {
        const { createTaskBoardService, createTaskBoardHttpHandler } = await import('./lib/task-board-service.mjs');
        if (shuttingDown) return;
        taskService = createTaskBoardService({ file: process.env.CODEX_UI_TASKS_FILE || path.join(WORKDIR, '.codex-ui', 'tasks.v1.json') });
        taskHandler = createTaskBoardHttpHandler({ service: taskService, origin });
      } catch (error) { console.error('[bridge] task board unavailable:', error.message); }
    }
    if (!shuttingDown) {
      console.log(`[bridge] ${origin}`);
      backend.start();
    }
  } });
} catch (error) {
  console.error(`[bridge] listen failed: ${error.message}`);
  process.exitCode = 1;
  await shutdown();
}
