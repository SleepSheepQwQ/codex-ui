import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createHost, DEFAULT_SCRIPTS } from '../public/host.js';
import { createSessionEvents } from '../public/session-events.js';

function done(threadId, id, text) {
  const items = text ? [{ type: 'agentMessage', text }] : [];
  return { threadId, turn: { id, status: 'completed', items } };
}

test('four concurrent sends keep their own turn, text, usage and errors across a focus change', async () => {
  const state = { threadId: 'A' };
  const starts = [];
  const host = createHost({ state, call: (method, p) => {
    assert.equal(method, 'turn/start');
    return new Promise(resolve => starts.push({ id: p.threadId, resolve }));
  } });
  const ids = ['A', 'B', 'C', 'D'];
  const runs = ids.map(id => host.run(`
    await api.send("test", {threadId: "${id}"});
    var result = await api.wait("turn/completed", 500);
    return [ctx.threadId, result.turn.id, ctx.lastAgentText, ctx.used, ctx.lastError.message];
  `));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(starts.length, 4);
  state.threadId = 'other';
  // All notifications arrive before the corresponding RPC results.
  for (const { id, resolve } of starts.reverse()) {
    host.acceptNote('turn/started', { threadId: id, turn: { id: 'r' } });
    host.acceptNote('turn/completed', done(id, 'old', 'wrong'));
    assert.equal(host.session(id).turnId, 'r');
    host.acceptNote('thread/tokenUsage/updated', {
      threadId: id, turnId: 'r', tokenUsage: { last: { inputTokens: ids.indexOf(id) + 1 } },
    });
    host.acceptNote('error', { threadId: id, turnId: 'r', error: { message: id } });
    host.acceptNote('item/completed', {
      threadId: id, turnId: 'r', item: { type: 'agentMessage', text: `text-${id}` },
    });
    host.acceptNote('turn/completed', done(id, 'r'));
    assert.equal(host.acceptNote('turn/completed', done(id, 'r')), false);
    assert.equal(host.session(id).turnCount, 2);
    resolve({ turn: { id: 'r' } });
  }
  for (const [index, result] of (await Promise.all(runs)).entries()) {
    const id = ids[index];
    assert.equal(result.ok, true, result.error);
    assert.deepEqual(result.value, [id, 'r', `text-${id}`, index + 1, id]);
  }
});

test('wait rejects a wrong thread, missing identifiers and stale turn; consumes a record once', async () => {
  const hub = createSessionEvents();
  const target = hub.scope('A', 'r');
  const wait = target.wait('turn/completed', 500);
  hub.accept('turn/completed', done('B', 'r'));
  hub.accept('turn/completed', done(null, 'r'));
  hub.accept('turn/completed', done('A', 'earlier'));
  hub.accept('turn/completed', done('A', 'r'));
  assert.deepEqual(await wait, done('A', 'r'));
  await assert.rejects(target.wait('turn/completed', 10), /超时/);
});

test('replay never resolves a wait; disconnect invalidates both live waits and old scopes', async () => {
  const hub = createSessionEvents();
  const target = hub.scope('A', 'r');
  const wait = target.wait('turn/completed', 500);
  hub.accept('turn/completed', done('A', 'r'), true);
  hub.disconnect();
  await assert.rejects(wait, /连接中断/);
  await assert.rejects(target.wait('turn/completed', 500), /连接已变更/);
});

test('bridge event IDs deduplicate replay across disconnect without merging identical live deltas', () => {
  const hub = createSessionEvents();
  const delta = { threadId: 'A', turnId: 'a', itemId: 'i', delta: 'same' };
  assert.equal(hub.accept('item/agentMessage/delta', delta, false, 'bridge:1'), true);
  hub.disconnect();
  assert.equal(hub.accept('item/agentMessage/delta', delta, true, 'bridge:1'), false);
  assert.equal(hub.accept('item/agentMessage/delta', delta, false, 'bridge:2'), true);
  assert.equal(hub.accept('item/agentMessage/delta', delta, true, 'new-bridge:1'), true);
});

test('early completion survives a busy background session before the RPC reply', async () => {
  let finish;
  const host = createHost({ state: { threadId: 'A' }, call: () => new Promise(resolve => { finish = resolve; }) });
  const run = host.run('await api.send("test"); await api.wait("turn/completed", 100); return ctx.lastAgentText;');
  await new Promise(resolve => setImmediate(resolve));
  host.acceptNote('turn/completed', done('A', 'a', 'complete-A'));
  for (let i = 0; i < 600; i++) {
    host.acceptNote('item/agentMessage/delta', { threadId: 'B', turnId: 'b', itemId: 'i', delta: 'x' });
  }
  finish({ turn: { id: 'a' } });
  const result = await run;
  assert.equal(result.ok, true, result.error);
  assert.equal(result.value, 'complete-A');
});

test('background thread starts without changing selection and can be interrupted explicitly', async () => {
  const state = { threadId: 'A', turnId: 'a', model: 'foreground', effort: 'high', cwd: '/a' };
  const calls = [];
  const host = createHost({
    state, switchThread: id => { state.threadId = id; },
    call: async (method, params) => {
      calls.push([method, params]);
      if (method === 'thread/start') return { thread: { id: 'B' } };
      return { turn: { id: 'b' } };
    },
  });
  const result = await host.run(`
    await api.newThread({background:true, model:"worker", cwd:"/b"});
    await api.send("work");
    return [ctx.threadId, ctx.model, ctx.cwd];
  `);
  assert.deepEqual(result.value, ['B', 'worker', '/b']);
  assert.equal(calls.at(-1)[1].model, 'worker');
  assert.equal(calls.at(-1)[1].effort, undefined);
  assert.equal(state.threadId, 'A');
  host.acceptNote('turn/started', { threadId: 'B', turn: { id: 'b' } });
  assert.equal((await host.run('return await api.interrupt("B");')).value, true);
  assert.deepEqual(calls.at(-1), ['turn/interrupt', { threadId: 'B', turnId: 'b' }]);
});

for (const failure of ['send', 'missing summary', 'interrupted', null]) {
  test(`handoff: ${failure || 'confirmed'}; archive only after successful takeover`, async () => {
    const state = { threadId: 'A', usage: { modelContextWindow: 250000, last: { inputTokens: 230000 } } };
    const calls = [];
    const host = createHost({
      state, switchThread: id => { state.threadId = id; },
      call: async (method, p) => {
        calls.push([method, p]);
        if (method === 'thread/start') return { thread: { id: 'C' } };
        if (method !== 'turn/start') return {};
        if (p.threadId === 'C' && failure === 'send') throw new Error('simulated offline failure');
        const result = done(p.threadId, 'r', failure === 'missing summary' ? null : `reply-${p.threadId}`);
        if (p.threadId === 'C' && failure === 'interrupted') result.turn.status = 'interrupted';
        host.acceptNote('turn/completed', result);
        host.acceptNote('turn/completed', done('B', 'other', 'wrong'));
        return { turn: { id: 'r' } };
      },
    });
    const result = await host.run(DEFAULT_SCRIPTS.find(s => s.id === 'auto-handoff').code);
    assert.equal(result.ok, failure !== 'send', result.error);
    const sent = calls.find(([method, p]) => method === 'turn/start' && p.threadId === 'C');
    if (failure === 'missing summary') assert.equal(sent, undefined);
    else assert.match(sent[1].input[0].text, /reply-A/);
    if (failure) assert.equal(calls.some(([method]) => method === 'thread/archive'), false);
    else assert.deepEqual(calls.at(-1), ['thread/archive', { threadId: 'A' }]);
  });
}
