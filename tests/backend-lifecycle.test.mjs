import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import http from 'node:http';
import { PassThrough } from 'node:stream';
import { test } from 'node:test';
import { BackendLifecycle, listenBeforeBackend } from '../lib/backend-lifecycle.mjs';

function clock() {
  const jobs = new Map();
  const delays = [];
  let next = 0;
  return {
    jobs, delays,
    setTimer(fn, ms) { delays.push(ms); jobs.set(++next, fn); return next; },
    clearTimer(id) { jobs.delete(id); },
    tick() {
      const [id, fn] = jobs.entries().next().value || [];
      assert.ok(fn, 'a timer must be scheduled');
      jobs.delete(id);
      fn();
    },
  };
}

function fakeChild(pid = 100) {
  const child = new EventEmitter();
  Object.assign(child, { pid, stdin: new PassThrough(), stdout: new PassThrough(), stderr: new PassThrough(), kills: [], writes: [] });
  child.stdin.on('data', data => child.writes.push(JSON.parse(String(data))));
  child.kill = signal => { child.kills.push(signal); return true; };
  return child;
}

function harness(options = {}) {
  const timers = clock();
  const children = [];
  const lifecycle = new BackendLifecycle({
    spawnBackend: () => { const child = fakeChild(100 + children.length); children.push(child); return child; },
    ...timers, baseDelayMs: 10, maxDelayMs: 15, maxRestarts: 2, stopGraceMs: 30, ...options,
  });
  return { lifecycle, timers, children };
}

test('construction is lazy; spawn throws and async spawn errors consume a finite budget', async () => {
  const timers = clock();
  let attempts = 0;
  const badChild = fakeChild(undefined);
  badChild.pid = undefined;
  const lifecycle = new BackendLifecycle({
    ...timers, maxRestarts: 2, baseDelayMs: 10, maxDelayMs: 15,
    spawnBackend: () => {
      attempts++;
      if (attempts !== 2) throw new Error('spawn failed');
      return badChild;
    },
  });
  const unavailable = [];
  lifecycle.on('unavailable', status => unavailable.push(status));
  assert.equal(attempts, 0);
  assert.equal(lifecycle.start(), true);
  assert.equal(lifecycle.start(), false);
  assert.equal(lifecycle.state, 'backoff');
  timers.tick();
  badChild.emit('error', new Error('ENOENT'));
  badChild.emit('close', -2, null);
  assert.equal(lifecycle.state, 'backoff');
  timers.tick();
  assert.equal(attempts, 3);
  assert.equal(lifecycle.state, 'exhausted');
  assert.deepEqual(timers.delays, [10, 15]);
  assert.equal(timers.jobs.size, 0);
  assert.equal(unavailable.length, 3);
  await lifecycle.stop();
});

test('rapid successful spawns still exhaust restart budget; delay is capped', async () => {
  const { lifecycle, timers, children } = harness({ maxRestarts: 3, maxDelayMs: 25 });
  lifecycle.start();
  for (let i = 0; i < 4; i++) {
    children[i].emit('spawn');
    assert.equal(lifecycle.running, true);
    children[i].emit('exit', 1, null);
    children[i].emit('close', 1, null);
    assert.equal(lifecycle.state, i < 3 ? 'backoff' : 'exhausted');
    if (i < 3) timers.tick();
  }
  assert.equal(children.length, 4);
  assert.deepEqual(timers.delays, [10, 20, 25]);
  assert.equal(timers.jobs.size, 0);
  await lifecycle.stop();
});

test('stop during backoff cancels retries and cannot be restarted', async () => {
  const { lifecycle, timers, children } = harness();
  lifecycle.start();
  children[0].emit('exit', 1, null);
  const staleRetry = [...timers.jobs.values()][0];
  const stopping = lifecycle.stop();
  assert.equal(lifecycle.stop(), stopping);
  await stopping;
  assert.equal(timers.jobs.size, 0);
  staleRetry();
  assert.equal(children.length, 1);
  assert.equal(lifecycle.start(), false);
  assert.equal(lifecycle.state, 'stopped');
});

test('old generation data, stderr, error and exit cannot affect a replacement', async () => {
  const { lifecycle, timers, children } = harness();
  const messages = [];
  const stderr = [];
  lifecycle.on('message', (msg, generation) => messages.push({ msg, generation }));
  lifecycle.on('stderr', data => stderr.push(data));
  lifecycle.start();
  const first = children[0];
  first.emit('spawn');
  first.stdout.emit('data', '{"method":"old-partial');
  first.emit('exit', 1, null);
  timers.tick();
  const second = children[1];
  second.emit('spawn');
  first.stdout.emit('data', '"}\n{"method":"stale"}\n');
  first.stderr.emit('data', 'stale error');
  first.emit('error', new Error('late error'));
  first.emit('exit', 1, null);
  first.emit('close', 1, null);
  second.stdout.emit('data', 'malformed\nnull\n[]\n{"method":"new"}\n');
  assert.deepEqual(messages, [{ msg: { method: 'new' }, generation: 2 }]);
  assert.deepEqual(stderr, []);
  assert.equal(lifecycle.running, true);
  assert.equal(lifecycle.child, second);
  assert.equal(timers.jobs.size, 0);
  const stopping = lifecycle.stop();
  second.emit('exit', 0, 'SIGTERM');
  await stopping;
});

test('stop fences messages immediately and waits for child exit, escalating if needed', async () => {
  const { lifecycle, timers, children } = harness();
  const messages = [];
  lifecycle.on('message', msg => messages.push(msg));
  lifecycle.start();
  children[0].emit('spawn');
  const stopping = lifecycle.stop();
  let finished = false;
  stopping.then(() => { finished = true; });
  await Promise.resolve();
  assert.equal(finished, false);
  assert.equal(lifecycle.send({ method: 'never' }), false);
  children[0].stdout.emit('data', '{"method":"late"}\n');
  assert.deepEqual(messages, []);
  assert.deepEqual(children[0].kills, ['SIGTERM']);
  timers.tick();
  assert.deepEqual(children[0].kills, ['SIGTERM', 'SIGKILL']);
  assert.equal(finished, false);
  children[0].emit('exit', null, 'SIGKILL');
  await stopping;
  assert.equal(lifecycle.state, 'stopped');
  assert.equal(timers.jobs.size, 0);
});

test('stdio failure fails current generation and waits for exit before retry; sends are never replayed', async () => {
  const { lifecycle, timers, children } = harness();
  const failures = [];
  lifecycle.on('unavailable', failure => failures.push(failure));
  lifecycle.start();
  children[0].emit('spawn');
  assert.equal(lifecycle.send({ id: 1, method: 'sideEffect' }), true);
  children[0].stdin.emit('error', new Error('EPIPE'));
  assert.equal(failures.length, 1);
  assert.equal(lifecycle.state, 'terminating');
  assert.equal(lifecycle.send({ id: 2, method: 'never' }), false);
  assert.equal(children.length, 1);
  children[0].emit('exit', 1, null);
  assert.equal(failures.length, 1);
  timers.tick();
  children[1].emit('spawn');
  assert.deepEqual(children[0].writes, [{ id: 1, method: 'sideEffect' }]);
  assert.deepEqual(children[1].writes, []);
  const stopping = lifecycle.stop();
  children[1].emit('close', 0, null);
  await stopping;
});

test('stdio lines have a byte limit even without newline; overflow is fenced and consumes the finite restart budget', async () => {
  const validLine = JSON.stringify({ method: '好好好' });
  const maxLineBytes = Buffer.byteLength(validLine, 'utf8');
  assert.equal(new BackendLifecycle({ spawnBackend: () => {} }).maxLineBytes, 4 * 1024 * 1024);
  for (const invalid of [0, -1, 1.5, Infinity]) {
    assert.throws(() => new BackendLifecycle({ spawnBackend: () => {}, maxLineBytes: invalid }), /maxLineBytes/);
  }
  const { lifecycle, timers, children } = harness({ maxLineBytes, maxRestarts: 1 });
  const messages = [];
  const failures = [];
  lifecycle.on('message', (message, generation) => messages.push({ message, generation }));
  lifecycle.on('unavailable', failure => failures.push(failure));
  lifecycle.start();
  children[0].emit('spawn');
  children[0].stdout.emit('data', ' '.repeat(maxLineBytes));
  assert.equal(lifecycle.running, true, 'exact limit without newline may wait for completion');
  assert.equal(lifecycle.active.bufferBytes, maxLineBytes);
  children[0].stdout.emit('data', ' ');
  assert.equal(lifecycle.state, 'terminating');
  assert.equal(lifecycle.active.bufferBytes, 0);
  assert.equal(lifecycle.active.buffer, '');
  assert.equal(failures[0].error.code, 'BACKEND_LINE_TOO_LARGE');
  children[0].stdout.emit('data', `\n${validLine}\n`);
  assert.deepEqual(messages, []);
  assert.equal(children.length, 1, 'overflow must not spawn a replacement before old child exit');
  children[0].emit('exit', 1, null);
  timers.tick();
  children[1].emit('spawn');
  children[1].stdout.emit('data', `${validLine}\n${validLine}\n`);
  assert.deepEqual(messages, [
    { message: { method: '好好好' }, generation: 2 },
    { message: { method: '好好好' }, generation: 2 },
  ], 'limit is per line, not the aggregate chunk length');
  const oversized = JSON.stringify({ method: '好'.repeat(4) });
  assert.ok(oversized.length < maxLineBytes && Buffer.byteLength(oversized, 'utf8') > maxLineBytes);
  children[1].stdout.emit('data', `${oversized}\n${validLine}\n`);
  assert.equal(lifecycle.state, 'terminating');
  assert.equal(messages.length, 2, 'oversized UTF-8 line and all following data from that generation are discarded');
  children[1].emit('exit', 1, null);
  assert.equal(failures.length, 2);
  assert.equal(lifecycle.state, 'exhausted');
  assert.equal(timers.jobs.size, 0);
  await lifecycle.stop();
});

test('port ownership is acquired before spawn and a conflicting listener never spawns', async t => {
  const owner = http.createServer();
  const conflicting = http.createServer();
  t.after(() => { owner.close(); conflicting.close(); });
  let starts = 0;
  const address = await listenBeforeBackend(owner, { port: 0, host: '127.0.0.1', startBackend: bound => {
    assert.ok(bound.port > 0);
    assert.equal(owner.listening, true);
    starts++;
  } });
  await assert.rejects(listenBeforeBackend(conflicting, {
    port: address.port, host: '127.0.0.1', startBackend: () => { starts++; },
  }), { code: 'EADDRINUSE' });
  assert.equal(starts, 1);
  assert.equal(conflicting.listening, false);
});
