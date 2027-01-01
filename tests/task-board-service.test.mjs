import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  chmodSync, existsSync, mkdtempSync, readFileSync, readdirSync, renameSync, rmSync, symlinkSync, writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createServer, request } from 'node:http';
import { spawnSync } from 'node:child_process';
import { setImmediate as nextTurn } from 'node:timers/promises';
import { createTaskBoardService, createTaskBoardHttpHandler } from '../lib/task-board-service.mjs';
import { PLUGIN_DATA_LIMITS } from '../public/plugin-data.js';

// 全部使用真实临时文件和 loopback HTTP，不启动服务器后端或真实模型。
const moduleUrl = new URL('../lib/task-board-service.mjs', import.meta.url).href;
const root = { id: 'root', title: '根任务', requirements: '保留原始要求', acceptance: ['离线验收通过'] };
const code = expected => error => error.code === expected;
function fixture(t) {
  const dir = mkdtempSync(join(tmpdir(), 'codex-task-service-'));
  const file = join(dir, 'tasks.json');
  const services = [];
  const service = () => {
    const result = createTaskBoardService({ file });
    services.push(result);
    return result;
  };
  t.after(() => {
    chmodSync(dir, 0o700);
    for (const item of services) item.close();
    rmSync(dir, { recursive: true, force: true });
  });
  return { dir, file, service };
}

test('construction and unrelated HTTP routes never touch corrupt or unavailable storage', async t => {
  const { file, service } = fixture(t);
  writeFileSync(file, '{');
  const board = service();
  assert.equal(existsSync(`${file}.lock`), false);
  const handler = createTaskBoardHttpHandler({ service: board });
  assert.equal(await handler({ url: '/api/chat' }, {}), false);
  assert.equal(existsSync(`${file}.lock`), false);
  assert.throws(() => board.snapshot(), code('CORRUPT_DATA'));
  assert.equal(readFileSync(file, 'utf8'), '{');
});

test('real atomic file commits reload exactly, close is idempotent, and snapshots are detached', t => {
  const { file, service } = fixture(t);
  const first = service();
  assert.equal(first.snapshot().revision, 0);
  const published = first.execute('publish', [root], 0);
  assert.equal(published.revision, 1);
  const durable = readFileSync(file, 'utf8');
  assert.equal(JSON.parse(durable).version, 1);
  published.board.tasks[0].title = '不得修改持久化状态';
  assert.equal(first.snapshot().board.tasks[0].title, root.title);
  const expected = first.snapshot();
  first.close(); first.close();
  assert.equal(existsSync(`${file}.lock`), false);
  assert.throws(() => first.snapshot(), code('SERVICE_CLOSED'));
  assert.deepEqual(service().snapshot(), expected);
});

test('shared service contenders use one synchronous CAS without retry or lost update', async t => {
  const { file, service } = fixture(t);
  const board = service();
  board.execute('publish', [root], 0);
  const results = await Promise.allSettled(['worker-a', 'worker-b'].map(agentId => Promise.resolve().then(() =>
    board.execute('claim', ['root', { agentId, sessionId: `session-${agentId}` }], 1))));
  assert.equal(results.filter(result => result.status === 'fulfilled').length, 1);
  assert.equal(results.find(result => result.status === 'rejected').reason.code, 'REVISION_CONFLICT');
  assert.equal(board.snapshot().revision, 2);
  assert.equal(JSON.parse(readFileSync(file)).scopes[0].revision, 2);
});

test('same-file services and independent processes are rejected while a lock is owned', t => {
  const { dir, file, service } = fixture(t);
  const first = service(); first.snapshot();
  const second = createTaskBoardService({ file: join(dir, '.', 'tasks.json') });
  t.after(() => second.close());
  assert.throws(() => second.snapshot(), code('LOCKED'));
  const child = spawnSync(process.execPath, ['--input-type=module', '-e', `
    import {createTaskBoardService} from ${JSON.stringify(moduleUrl)};
    try { createTaskBoardService({file:${JSON.stringify(file)}}).snapshot(); process.exitCode=2; }
    catch (error) { console.log(error.code); }
  `], { encoding: 'utf8', timeout: 5000 });
  assert.equal(child.status, 0, child.stderr);
  assert.equal(child.stdout.trim(), 'LOCKED');
  second.close();
  assert.equal(existsSync(`${file}.lock`), true, 'failed contender must not remove owner lock');
});

test('a process-exit lock is never reclaimed from PID or timestamp guesses', t => {
  const { file, service } = fixture(t);
  const child = spawnSync(process.execPath, ['--input-type=module', '-e', `
    import {createTaskBoardService} from ${JSON.stringify(moduleUrl)};
    createTaskBoardService({file:${JSON.stringify(file)}}).snapshot();
  `], { encoding: 'utf8', timeout: 5000 });
  assert.equal(child.status, 0, child.stderr);
  const oldLock = readFileSync(`${file}.lock`, 'utf8');
  assert.throws(() => service().snapshot(), code('LOCKED'));
  assert.equal(readFileSync(`${file}.lock`, 'utf8'), oldLock);
});

test('replaced or malformed locks are not stolen or removed on close', t => {
  const { file, service } = fixture(t);
  const board = service(); board.snapshot();
  renameSync(`${file}.lock`, `${file}.original-lock`);
  writeFileSync(`${file}.lock`, 'not a PID or valid lock document');
  assert.throws(() => board.snapshot(), code('LOCK_LOST'));
  assert.throws(() => board.execute('publish', [root], 0), code('LOCK_LOST'));
  board.close();
  assert.equal(readFileSync(`${file}.lock`, 'utf8'), 'not a PID or valid lock document');
  assert.throws(() => service().snapshot(), code('LOCKED'));
});

test('every allowed manual command delegates to core and returns a durable board snapshot', t => {
  const { service } = fixture(t);
  const board = service();
  let revision = 0;
  const run = (command, args) => {
    const result = board.execute(command, args, revision++);
    assert.equal(result.revision, revision);
    assert.deepEqual(result, board.snapshot());
    return result;
  };
  run('publish', [root]);
  run('pause', ['root']);
  run('resume', ['root']);
  run('reconcile', ['root', { confirmedStopped: true, note: '人工确认旧执行者已经停止' }]);
  const claimed = run('claim', ['root', { agentId: 'worker', sessionId: 'session' }]);
  const worker = { agentId: 'worker', claimToken: claimed.board.tasks[0].claim.token };
  run('report', ['root', { ...worker, progress: 100, note: '完成', evidence: ['离线检查通过'], acceptanceChecks: [true] }]);
  run('submit', ['root', worker]);
  assert.equal(run('review', ['root', { accepted: true, reviewerId: 'reviewer', note: '独立验收通过' }]).board.tasks[0].status, 'archived');
});

test('command allowlist and exact argument arity cannot call properties or smuggle a revision', t => {
  const { service } = fixture(t);
  const board = service();
  for (const command of ['constructor', 'snapshot', 'close', 'toString', '__proto__', 'transact']) {
    assert.throws(() => board.execute(command, [], 0), code('INVALID_COMMAND'));
  }
  assert.throws(() => board.execute('publish', [root, 0], 999), code('INVALID_ARGUMENTS'));
  assert.throws(() => board.execute('publish', root, 0), code('INVALID_ARGUMENTS'));
  assert.throws(() => board.execute('publish', [root], '0'), code('INVALID_REVISION'));
  assert.throws(() => board.execute('publish', [{ ...root, script: 'must not run' }], 0), code('INVALID_INPUT'));
  assert.equal(board.snapshot().revision, 0);
});

test('truncated JSON, invalid UTF-8, oversize and symlinked task files fail closed without overwrite', t => {
  const { dir, file, service } = fixture(t);
  const cases = [Buffer.from('{'), Buffer.from([0xc3, 0x28]), Buffer.alloc(PLUGIN_DATA_LIMITS.maxTotalBytes + 1, 32), Buffer.from('{"version":2,"scopes":[]}')];
  for (const input of cases) {
    writeFileSync(file, input);
    const board = service();
    assert.throws(() => board.snapshot());
    assert.throws(() => board.execute('publish', [root], 0));
    assert.deepEqual(readFileSync(file), input);
    board.close();
  }
  const other = join(dir, 'other.json');
  writeFileSync(other, '{');
  rmSync(file);
  symlinkSync(other, file);
  const board = service();
  assert.throws(() => board.snapshot(), code('STORAGE_READ_FAILED'));
  assert.equal(readFileSync(other, 'utf8'), '{');
});

test('a write failure preserves durable bytes and live revision and leaves no temp files', t => {
  const { dir, file, service } = fixture(t);
  const board = service();
  board.execute('publish', [root], 0);
  const previous = readFileSync(file, 'utf8');
  const state = board.snapshot();
  chmodSync(dir, 0o500);
  try {
    assert.throws(() => board.execute('pause', ['root'], 1), code('STORAGE_WRITE_FAILED'));
    assert.deepEqual(board.snapshot(), state);
    assert.equal(readFileSync(file, 'utf8'), previous);
  } finally { chmodSync(dir, 0o700); }
  assert.equal(readdirSync(dir).some(name => name.includes('.tmp-')), false);
  assert.equal(board.execute('pause', ['root'], 1).revision, 2);
});

async function httpFixture(t, options = {}) {
  const fs = fixture(t);
  const service = fs.service();
  const { onRequest, ...handlerOptions } = options;
  const handler = createTaskBoardHttpHandler({ service, ...handlerOptions });
  const server = createServer((req, res) => {
    onRequest?.(req);
    handler(req, res).then(handled => { if (!handled) { res.writeHead(404); res.end(); } });
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); }));
  const port = server.address().port;
  const origin = `http://127.0.0.1:${port}`;
  async function send({ method = 'GET', path = '/api/tasks', headers = {}, body, chunks } = {}) {
    return new Promise((resolveResponse, reject) => {
      const req = request({ host: '127.0.0.1', port, method, path, headers }, res => {
        const data = [];
        res.on('data', chunk => data.push(chunk));
        res.on('end', () => {
          const raw = Buffer.concat(data).toString();
          resolveResponse({ status: res.statusCode, headers: res.headers, body: raw ? JSON.parse(raw) : null });
        });
      });
      req.on('error', reject);
      for (const chunk of chunks ?? []) req.write(chunk);
      req.end(body);
    });
  }
  const command = (commandName, args, revision, extra = {}) => send({
    method: 'POST', path: '/api/tasks/command',
    headers: { Origin: origin, 'Content-Type': 'application/json', ...extra.headers },
    body: JSON.stringify({ command: commandName, args, expectedRevision: revision }), ...extra,
  });
  return { ...fs, service, send, command, origin };
}

test('loopback clients share CAS state; GET is read-only and never enables CORS', async t => {
  const { send, command } = await httpFixture(t);
  const initial = await send();
  assert.equal(initial.status, 200);
  assert.equal(initial.body.revision, 0);
  assert.equal(initial.headers['access-control-allow-origin'], undefined);
  assert.equal(initial.headers['cache-control'], 'no-store');
  assert.equal((await command('publish', [root], 0)).status, 200);
  const results = await Promise.all(['a', 'b'].map(agentId => command('claim', ['root', { agentId, sessionId: agentId }], 1)));
  assert.deepEqual(results.map(result => result.status).sort(), [200, 409]);
  assert.equal(results.find(result => result.status === 409).body.code, 'REVISION_CONFLICT');
  assert.equal((await send()).body.revision, 2);
});

test('HTTP rejects CSRF, opaque/foreign Origin, forged Host, preflights and non-JSON before opening storage', async t => {
  const { file, send, origin } = await httpFixture(t);
  const payload = JSON.stringify({ command: 'publish', args: [root], expectedRevision: 0 });
  for (const headers of [
    { 'Content-Type': 'application/json' },
    { Origin: 'null', 'Content-Type': 'application/json' },
    { Origin: 'http://evil.example', 'Content-Type': 'application/json' },
    { Origin: origin, Host: 'evil.example', 'Content-Type': 'application/json' },
  ]) {
    assert.equal((await send({ method: 'POST', path: '/api/tasks/command', headers, body: payload })).status, 403);
  }
  assert.equal((await send({ headers: { Origin: 'http://evil.example' } })).status, 403);
  assert.equal((await send({ method: 'OPTIONS', path: '/api/tasks/command', headers: { Origin: origin } })).status, 405);
  for (const contentType of ['text/plain', 'application/x-www-form-urlencoded', 'application/json; charset=latin1']) {
    assert.equal((await send({ method: 'POST', path: '/api/tasks/command', headers: { Origin: origin, 'Content-Type': contentType }, body: payload })).status, 415);
  }
  assert.equal(existsSync(`${file}.lock`), false);
});

test('HTTP rejects malformed envelopes, invalid UTF-8 and both sized and chunked bodies over 64 KiB', async t => {
  const { send, origin, command } = await httpFixture(t);
  const post = body => send({ method: 'POST', path: '/api/tasks/command', headers: { Origin: origin, 'Content-Type': 'application/json' }, body });
  for (const body of ['{', 'null', '[]', '{"command":"close","args":[],"expectedRevision":0}', '{"command":"publish","args":[],"expectedRevision":0,"extra":1}', Buffer.from([0xc3, 0x28])]) {
    assert.equal((await post(body)).status, 400);
  }
  assert.equal((await post(' '.repeat(64 * 1024 + 1))).status, 413);
  assert.equal((await send({ method: 'POST', path: '/api/tasks/command', headers: { Origin: origin, 'Content-Type': 'application/json' }, chunks: [Buffer.alloc(40000, 32), Buffer.alloc(40000, 32)] })).status, 413);
  assert.equal((await command('publish', [root], 0)).status, 200);
});

test('HTTP storage failure is a path-free 503 and does not break unrelated routing', async t => {
  const { file, send } = await httpFixture(t);
  writeFileSync(file, '{');
  const response = await send();
  assert.equal(response.status, 503);
  assert.equal(response.body.code, 'CORRUPT_DATA');
  assert.equal(JSON.stringify(response.body).includes(file), false);
  assert.equal((await send({ path: '/api/chat' })).status, 404);
});

test('disconnect during a partial JSON body does not emit unhandled errors or mutate durable state', async t => {
  const received = Promise.withResolvers();
  const disconnected = Promise.withResolvers();
  const { file, send, command, origin } = await httpFixture(t, { onRequest(req) {
    if (req.headers['content-length'] !== '1000') return;
    req.once('data', received.resolve);
    req.once('close', disconnected.resolve);
    // 故意不监听服务端 req.error；若 aborted 后产生未处理异常，node:test 必须失败。
  } });
  const published = await command('publish', [root], 0);
  const durable = readFileSync(file, 'utf8');
  const partial = request(new URL('/api/tasks/command', origin), { method: 'POST', headers: {
    Origin: origin, 'Content-Type': 'application/json', 'Content-Length': '1000',
  } });
  partial.on('error', () => {}); // 客户端主动断开产生的预期错误。
  t.after(() => partial.destroy());
  partial.write('{"command":"pause","args":');
  await received.promise;
  partial.destroy();
  await disconnected.promise;
  await nextTurn();
  assert.deepEqual((await send()).body, published.body);
  assert.equal(readFileSync(file, 'utf8'), durable);
  assert.equal((await command('pause', ['root'], 1)).body.revision, 2);
});

test('a trickling partial body reaches its absolute deadline, closes its connection and never commits', { timeout: 3000 }, async t => {
  const { file, send, command, origin } = await httpFixture(t, { bodyTimeoutMs: 50 });
  const published = await command('publish', [root], 0);
  const durable = readFileSync(file, 'utf8');
  const response = Promise.withResolvers();
  const closed = Promise.withResolvers();
  const partial = request(new URL('/api/tasks/command', origin), { method: 'POST', headers: {
    Origin: origin, 'Content-Type': 'application/json', 'Content-Length': '1000',
  } }, res => {
    const chunks = [];
    res.on('data', chunk => chunks.push(chunk));
    res.on('end', () => response.resolve({ status: res.statusCode, headers: res.headers,
      body: JSON.parse(Buffer.concat(chunks).toString()) }));
  });
  partial.on('error', () => {});
  partial.once('close', closed.resolve);
  partial.write('{"command":"pause","args":');
  const trickle = setInterval(() => { if (!partial.destroyed) partial.write(' '); }, 5);
  t.after(() => { clearInterval(trickle); partial.destroy(); });
  const timedOut = await response.promise;
  assert.equal(timedOut.status, 408);
  assert.equal(timedOut.body.code, 'BODY_TIMEOUT');
  assert.equal(timedOut.headers.connection, 'close');
  await closed.promise;
  clearInterval(trickle);
  assert.deepEqual((await send()).body, published.body);
  assert.equal(readFileSync(file, 'utf8'), durable);
  assert.equal((await command('pause', ['root'], 1)).body.revision, 2);
});

test('body deadlines have a valid default and reject non-finite or out-of-range configuration', () => {
  const service = { snapshot() {}, execute() {} };
  for (const bodyTimeoutMs of [null, 0, -1, NaN, Infinity, '50', 0.5, 10_001]) {
    assert.throws(() => createTaskBoardHttpHandler({ service, bodyTimeoutMs }), code('INVALID_OPTIONS'));
  }
  assert.equal(typeof createTaskBoardHttpHandler({ service }), 'function');
  assert.equal(typeof createTaskBoardHttpHandler({ service, bodyTimeoutMs: 1 }), 'function');
});

test('a configured origin constrains Host even on no-Origin GET, and invalid origins are rejected', async t => {
  const { send } = await httpFixture(t, { origin: 'http://localhost:1' });
  assert.equal((await send()).status, 403);
  for (const origin of ['*', 'null', 'https://localhost', 'http://localhost/', 'http://user@localhost']) {
    assert.throws(() => createTaskBoardHttpHandler({ service: { snapshot() {}, execute() {} }, origin }), code('INVALID_OPTIONS'));
  }
});
