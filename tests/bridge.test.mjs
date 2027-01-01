import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createInterface } from 'node:readline';
import WebSocket from 'ws';

test('shared initialization and pending-only request replay', { timeout: 10000 }, async t => {
  const bridge = spawn(process.execPath, ['server.mjs'], {
    env: {
      ...process.env, PORT: '0', HOST: '127.0.0.1', CODEX_BIN: process.execPath,
      CODEX_CWD: fileURLToPath(new URL('./fixtures/', import.meta.url)),
    },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  t.after(() => bridge.kill());
  let url;
  for await (const line of createInterface({ input: bridge.stdout })) {
    if (line.startsWith('[bridge] http://')) {
      url = line.split(' ')[1].replace('http:', 'ws:') + '/ws';
      break;
    }
  }
  assert.ok(url);
  function connect() {
    const ws = new WebSocket(url);
    t.after(() => ws.terminate());
    const frames = [];
    const pending = new Map();
    ws.on('message', raw => {
      const frame = JSON.parse(raw);
      frames.push(frame);
      if (frame.type === 'result') pending.get(frame.id)?.(frame.result);
    });
    let id = 0;
    return new Promise((resolve, reject) => {
      ws.once('error', reject);
      ws.once('open', () => resolve({
        frames,
        call: method => new Promise(done => {
          pending.set(++id, done);
          ws.send(JSON.stringify({ type: 'call', method, id }));
        }),
        respond: (requestId, result, backendId) => ws.send(JSON.stringify({ type: 'respond', id: requestId, result, backendId })),
      }));
    });
  }

  const a = await connect();
  assert.deepEqual(await a.call('initialize'), { count: 1 });
  assert.deepEqual(await a.call('ask'), { ready: true });
  const b = await connect();
  assert.deepEqual(await b.call('initialize'), { count: 1 });
  assert.equal(b.frames.filter(f => f.type === 'request').length, 1);
  const answer = { answers: { choice: { answers: ['A'] } } };
  b.respond('q1', answer, 'old-backend-generation');
  await b.call('initialize'); // same socket preserves ordering after stale reply
  assert.ok(b.frames.some(f => f.type === 'error' && f.message === 'request no longer pending'));
  b.respond('q1', answer, b.frames.find(f => f.type === 'request').backendId);
  assert.deepEqual(await b.call('check'), { ready: true, answer });
  assert.deepEqual(await b.call('askNumeric'), { ready: true });
  b.respond(2, answer);
  assert.deepEqual(await b.call('check'), { ready: true, answer });
  const c = await connect();
  await c.call('initialize');
  assert.ok(b.frames.some(f => f.method === 'serverRequest/resolved' && !f.replay));
  assert.ok(c.frames.some(f => f.method === 'serverRequest/resolved' && f.replay === true));
  const liveResolved = b.frames.find(f => f.method === 'serverRequest/resolved');
  const replayResolved = c.frames.find(f => f.method === 'serverRequest/resolved');
  assert.equal(typeof liveResolved.eventId, 'string');
  assert.equal(replayResolved.eventId, liveResolved.eventId);
  assert.equal(typeof b.frames.find(f => f.type === 'request').backendId, 'string');
  assert.ok(!c.frames.some(f => f.type === 'request'));
  assert.equal(c.frames.filter(f => f.type === 'bridge').length, 1);
});
