import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createTaskClient } from '../public/task-client.js';

const snapshot = revision => ({ revision, board: { tasks: [], audit: [] } });
const response = (body, ok = true) => ({ ok, json: async () => structuredClone(body) });

test('读取快照只发GET，提交携带已观察版本且不重试', async () => {
  const calls = [];
  const client = createTaskClient(async (...args) => {
    calls.push(args);
    return response(snapshot(calls.length - 1));
  });
  await assert.rejects(client.execute('pause', ['root']), /先刷新/u);
  await client.refresh();
  assert.equal(calls[0][0], '/api/tasks');
  assert.equal(calls[0][1].method, undefined);
  await client.execute('pause', ['root']);
  assert.deepEqual(JSON.parse(calls[1][1].body), { command: 'pause', args: ['root'], expectedRevision: 0 });
  assert.equal(calls[1][1].credentials, 'same-origin');
  assert.equal(client.snapshot.revision, 1);
  const copy = client.snapshot; copy.board.tasks.push({ id: 'injected' });
  assert.deepEqual(client.snapshot.board.tasks, []);
});

test('失去响应可能已经提交，必须刷新核对而不能自动重放', async () => {
  let calls = 0;
  const client = createTaskClient(async () => {
    calls++;
    if (calls === 2) throw new Error('connection lost');
    return response(snapshot(calls));
  });
  await client.refresh();
  await assert.rejects(client.execute('pause', ['root']), /connection lost/u);
  assert.equal(client.needsRefresh, true);
  assert.equal(client.snapshot.revision, 1);
  await assert.rejects(client.execute('pause', ['root']), /先刷新/u);
  assert.equal(calls, 2);
  await client.refresh();
  assert.equal(client.snapshot.revision, 3);
  assert.equal(client.needsRefresh, false);
});

test('冲突、坏响应和读取失败不清除旧记录且锁定写操作', async () => {
  const replies = [response(snapshot(1)), response({ code: 'REVISION_CONFLICT', message: '版本冲突' }, false),
    response(snapshot(2)), response({ revision: 3 }), response(snapshot(4)), { ok: false, json: async () => { throw new Error('坏JSON'); } }];
  const client = createTaskClient(async () => replies.shift());
  await client.refresh();
  await assert.rejects(client.execute('pause', ['root']), { code: 'REVISION_CONFLICT' });
  assert.equal(client.needsRefresh, true);
  await client.refresh();
  await assert.rejects(client.execute('pause', ['root']), /无效快照/u);
  assert.equal(client.snapshot.revision, 2);
  await client.refresh();
  await assert.rejects(client.refresh(), /坏JSON/u);
  assert.equal(client.snapshot.revision, 4);
  assert.equal(client.needsRefresh, true);
});

test('慢请求期间不允许第二条命令或刷新穿插，结束后解除busy', async () => {
  let resolve;
  let calls = 0;
  const client = createTaskClient(() => ++calls === 1 ? Promise.resolve(response(snapshot(0))) :
    new Promise(done => { resolve = done; }));
  await client.refresh();
  const pending = client.execute('pause', ['root']);
  assert.equal(client.busy, true);
  await assert.rejects(client.refresh(), /尚未结束/u);
  await assert.rejects(client.execute('pause', ['other']), /尚未结束/u);
  assert.equal(calls, 2);
  resolve(response(snapshot(1)));
  await pending;
  assert.equal(client.busy, false);
});

test('不接受无法渲染的快照或非递增提交版本，失败后仍需刷新', async () => {
  const replies = [response({ revision: 0, board: { tasks: [], audit: null } }), response(snapshot(1)),
    response(snapshot(1)), response({ revision: 2, board: { tasks: [{ id: 'root' }], audit: [] } })];
  const client = createTaskClient(async () => replies.shift());
  await assert.rejects(client.refresh(), /无效快照/u);
  assert.equal(client.snapshot, null);
  await client.refresh();
  await assert.rejects(client.execute('pause', ['root']), /提交版本异常/u);
  assert.equal(client.snapshot.revision, 1);
  assert.equal(client.needsRefresh, true);
  await assert.rejects(client.refresh(), /无效快照/u);
  assert.equal(client.needsRefresh, true);
});
