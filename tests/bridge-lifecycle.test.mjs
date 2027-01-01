import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { EventEmitter, once } from 'node:events';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import WebSocket from 'ws';

const root = fileURLToPath(new URL('../', import.meta.url));
const fixture = fileURLToPath(new URL('./fixtures/lifecycle/', import.meta.url));
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

function temporaryLog(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'codex-ui-lifecycle-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return path.join(dir, 'backend.jsonl');
}

function launch(t, file, env = {}) {
  const child = spawn(process.execPath, ['server.mjs'], {
    cwd: root,
    env: { ...process.env, PORT: '0', HOST: '127.0.0.1', CODEX_BIN: process.execPath,
      CODEX_CWD: fixture, CODEX_UI_TASKS: '0', TEST_LIFECYCLE_LOG: file, ...env },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let output = '';
  child.stderr.on('data', chunk => { output += chunk; });
  const lines = createInterface({ input: child.stdout });
  const events = new EventEmitter();
  let address = null;
  lines.on('line', line => {
    output += line + '\n';
    if (line.startsWith('[bridge] http://')) { address = line.split(' ')[1]; events.emit('ready', address); }
  });
  const exited = new Promise(resolve => child.once('exit', (code, signal) => resolve({ code, signal })));
  t.after(async () => {
    if (child.exitCode === null && child.signalCode === null) child.kill('SIGTERM');
    await exited;
    lines.close();
  });
  return {
    child, exited, output: () => output,
    async ready() {
      if (address) return address;
      return await Promise.race([
        once(events, 'ready').then(([url]) => url),
        exited.then(({ code, signal }) => { throw new Error(`bridge exited before listen: ${code}/${signal}\n${output}`); }),
      ]);
    },
  };
}

async function connect(t, httpUrl) {
  const ws = new WebSocket(httpUrl.replace('http:', 'ws:') + '/ws');
  const events = new EventEmitter();
  const frames = [];
  let seq = 0;
  ws.on('message', raw => { const frame = JSON.parse(raw); frames.push(frame); events.emit('frame', frame); });
  t.after(() => ws.terminate());
  await once(ws, 'open');
  const waitFor = (predicate, timeoutMs = 4000) => {
    const found = frames.find(predicate);
    if (found) return Promise.resolve(found);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => { events.off('frame', check); reject(new Error('frame timeout: ' + JSON.stringify(frames))); }, timeoutMs);
      function check(frame) {
        if (!predicate(frame)) return;
        clearTimeout(timer);
        events.off('frame', check);
        resolve(frame);
      }
      events.on('frame', check);
    });
  };
  return { frames, waitFor, call(method) {
    const id = ++seq;
    const answer = waitFor(frame => frame.id === id && (frame.type === 'result' || frame.type === 'error'));
    ws.send(JSON.stringify({ type: 'call', id, method }));
    return answer;
  } };
}

test('occupied HTTP port never starts a second backend or touches task persistence', { timeout: 7000 }, async t => {
  const owner = http.createServer();
  await new Promise(resolve => owner.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => owner.close(resolve)));
  const file = temporaryLog(t);
  const taskFile = path.join(path.dirname(file), 'tasks', 'board.json');
  const bridge = launch(t, file, { PORT: String(owner.address().port), CODEX_UI_TASKS: '1', CODEX_UI_TASKS_FILE: taskFile });
  const exited = await bridge.exited;
  assert.equal(exited.code, 1, bridge.output());
  assert.match(bridge.output(), /listen failed:.*EADDRINUSE/);
  assert.equal(fs.existsSync(file), false);
  assert.equal(fs.existsSync(path.dirname(taskFile)), false);
});

test('spawn ENOENT leaves HTTP alive and a signal cancels the pending restart', { timeout: 7000 }, async t => {
  const file = temporaryLog(t);
  const bridge = launch(t, file, { CODEX_BIN: path.join(path.dirname(file), 'missing-backend') });
  const address = await bridge.ready();
  let health;
  for (let i = 0; i < 30; i++) {
    health = await (await fetch(address + '/api/health')).json();
    if (health.backendState === 'backoff') break;
    await delay(10);
  }
  assert.equal(health.ok, true);
  assert.equal(health.codex, false);
  assert.equal(health.backendState, 'backoff', bridge.output());
  bridge.child.kill('SIGTERM');
  assert.deepEqual(await bridge.exited, { code: 0, signal: null });
  assert.equal(fs.existsSync(file), false);
  assert.ok((bridge.output().match(/backend backoff/g) || []).length >= 1);
});

test('failed in-flight RPC is not replayed after restart; stale requests and notes are cleared; stop awaits child', { timeout: 10000 }, async t => {
  const file = temporaryLog(t);
  const bridge = launch(t, file);
  const address = await bridge.ready();
  const client = await connect(t, address);
  await client.waitFor(frame => frame.type === 'bridge' && frame.state === 'started');
  assert.equal((await client.call('initialize')).type, 'result');
  const result = await client.call('hangAndCrash');
  assert.equal(result.type, 'error');
  assert.match(result.message, /codex exited/);
  await client.waitFor(() => client.frames.filter(frame => frame.type === 'bridge' && frame.state === 'started').length >= 2);
  const replacement = await connect(t, address);
  assert.equal((await replacement.call('initialize')).type, 'result');
  const probe = await replacement.call('probe');
  assert.equal(probe.type, 'result');
  assert.equal(probe.result.history.filter(event => event.method === 'hangAndCrash').length, 1);
  assert.equal(probe.result.history.filter(event => event.event === 'spawn').length, 2);
  assert.ok(!replacement.frames.some(frame => frame.type === 'request' || frame.method === 'beforeCrash'));
  bridge.child.kill('SIGTERM');
  const exited = await bridge.exited;
  assert.deepEqual(exited, { code: 0, signal: null }, bridge.output());
  const history = fs.readFileSync(file, 'utf8').trim().split('\n').map(line => JSON.parse(line));
  assert.equal(history.filter(event => event.event === 'signal').length, 1);
  assert.equal(history.at(-1).event, 'stopped', 'bridge may exit only after backend stop has completed');
  const pid = history.at(-1).pid;
  assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' });
});

test('enabled task storage is lazy; task corruption cannot break chat and shutdown releases only its lock', { timeout: 7000 }, async t => {
  const file = temporaryLog(t);
  const taskFile = path.join(path.dirname(file), 'board.json');
  const bridge = launch(t, file, { CODEX_UI_TASKS: '1', CODEX_UI_TASKS_FILE: taskFile });
  const address = await bridge.ready();
  assert.equal(fs.existsSync(taskFile), false);
  assert.equal(fs.existsSync(taskFile + '.lock'), false);
  // 未授权 Origin 的 POST 必须在读文件和取得写锁之前被 adapter 拒绝。
  const rejected = await fetch(address + '/api/tasks/command', {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ command: 'publish', args: [], expectedRevision: 0 }),
  });
  assert.equal(rejected.status, 403);
  assert.equal(fs.existsSync(taskFile + '.lock'), false);
  const forgedStatus = await new Promise((resolve, reject) => {
    const req = http.request(address + '/api/tasks/command', {
      method: 'POST', headers: { host: 'forged.invalid', origin: 'http://forged.invalid', 'content-type': 'application/json' },
    }, res => { res.resume(); res.once('end', () => resolve(res.statusCode)); });
    req.once('error', reject);
    req.end(JSON.stringify({ command: 'publish', args: [], expectedRevision: 0 }));
  });
  assert.equal(forgedStatus, 403, 'Origin and forged Host matching each other do not establish the bound identity');
  assert.equal(fs.existsSync(taskFile + '.lock'), false);
  fs.writeFileSync(taskFile, '{broken-json');
  const unavailable = await fetch(address + '/api/tasks');
  assert.equal(unavailable.status, 503);
  assert.equal(fs.existsSync(taskFile + '.lock'), true);
  assert.equal((await fetch(address + '/api/health')).status, 200);
  assert.equal((await fetch(address + '/')).status, 200);
  const client = await connect(t, address);
  await client.waitFor(frame => frame.type === 'bridge' && frame.state === 'started');
  assert.equal((await client.call('initialize')).type, 'result');
  assert.equal((await client.call('probe')).type, 'result');
  bridge.child.kill('SIGTERM');
  assert.deepEqual(await bridge.exited, { code: 0, signal: null }, bridge.output());
  assert.equal(fs.existsSync(taskFile + '.lock'), false);
  assert.equal(fs.readFileSync(taskFile, 'utf8'), '{broken-json', 'shutdown must not repair or remove user data');
});

test('SIGTERM closes an unfinished task HTTP body, releases the lock and waits for the child without restarting', { timeout: 7000 }, async t => {
  const file = temporaryLog(t);
  const taskFile = path.join(path.dirname(file), 'board.json');
  const bridge = launch(t, file, { CODEX_UI_TASKS: '1', CODEX_UI_TASKS_FILE: taskFile });
  const address = await bridge.ready();
  const client = await connect(t, address);
  await client.waitFor(frame => frame.type === 'bridge' && frame.state === 'started');
  assert.equal((await client.call('initialize')).type, 'result');
  assert.equal((await fetch(address + '/api/tasks')).status, 200);
  assert.equal(fs.existsSync(taskFile + '.lock'), true);
  const slow = http.request(address + '/api/tasks/command', {
    method: 'POST', headers: {
      origin: address, 'content-type': 'application/json', 'content-length': '1000', expect: '100-continue',
    },
  });
  // 服务器主动断开未完正文会产生 ECONNRESET；这是本测试预期的关闭路径。
  slow.on('error', () => {});
  t.after(() => slow.destroy());
  const continued = once(slow, 'continue');
  slow.flushHeaders();
  await continued;
  await new Promise((resolve, reject) => slow.write('{"command":', error => error ? reject(error) : resolve()));
  assert.equal((await fetch(address + '/api/health')).status, 200);
  let timeout;
  const promptly = new Promise((resolve, reject) => {
    timeout = setTimeout(() => {
      // 回归失败时也释放测试客户端，让清理钩子不会被同一慢正文再次卡住。
      slow.destroy();
      reject(new Error('bridge shutdown stalled on an unfinished HTTP body'));
    }, 2500);
    bridge.exited.then(resolve, reject);
  });
  bridge.child.kill('SIGTERM');
  let exited;
  try { exited = await promptly; } finally { clearTimeout(timeout); }
  assert.deepEqual(exited, { code: 0, signal: null }, bridge.output());
  assert.equal(slow.destroyed, true);
  assert.equal(fs.existsSync(taskFile + '.lock'), false);
  const history = fs.readFileSync(file, 'utf8').trim().split('\n').map(line => JSON.parse(line));
  assert.equal(history.filter(event => event.event === 'spawn').length, 1);
  assert.equal(history.at(-1).event, 'stopped');
  assert.throws(() => process.kill(history.at(-1).pid, 0), { code: 'ESRCH' });
});
