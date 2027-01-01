import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createPluginData } from '../public/plugin-data.js';
import { createTaskBoard, TaskBoardError, TASK_BOARD_LIMITS } from '../public/task-board.js';

// 全部夹具纯离线；不读取用户数据，不启动桥、应用或真实模型。
function fixture(options) {
  const data = new Map();
  const storage = {
    writes: 0,
    getItem: key => data.get(key) ?? null,
    setItem(key, value) { data.set(key, value); this.writes++; },
  };
  const store = createPluginData(storage);
  const board = createTaskBoard({ store, ...options });
  return { data, storage, store, board };
}
const spec = (id = 'root', extra = {}) => ({ id, title: `任务 ${id}`, requirements: '保留原始要求', acceptance: ['离线验证通过'], ...extra });
const code = expected => error => error instanceof TaskBoardError && error.code === expected;
const byId = (value, id = 'root') => value.board.tasks.find(task => task.id === id);
const revision = board => board.snapshot().revision;
function publish(board, value = spec()) { return board.publish(value, revision(board)); }
function claim(board, id = 'root', agentId = 'worker', sessionId = `session-${agentId}`) {
  const value = board.claim(id, { agentId, sessionId }, revision(board));
  return { agentId, claimToken: byId(value, id).claim.token };
}
function submit(board, actor, id = 'root') { return board.submit(id, actor, revision(board)); }
function review(board, id = 'root', accepted = true, reviewerId = 'reviewer') {
  return board.review(id, { accepted, note: accepted ? '已独立验证' : '需要返工', reviewerId }, revision(board));
}
function complete(board, id, agentId = `worker-${id}`) {
  const actor = claim(board, id, agentId);
  submit(board, actor, id);
  return review(board, id);
}

test('空任务板不写存储；简单根任务无需拆解且提交不归档', () => {
  const { board, storage } = fixture();
  assert.deepEqual(board.snapshot(), { revision: 0, board: { version: 1, rootId: null, tokenSequence: 0, eventSequence: 0, tasks: [], audit: [] } });
  assert.equal(storage.writes, 0);
  publish(board);
  const actor = claim(board);
  assert.equal(byId(submit(board, actor)).status, 'pending_review');
  assert.equal(board.snapshot().board.tasks.length, 1);
  const accepted = review(board);
  assert.equal(byId(accepted).status, 'archived');
  assert.equal(accepted.board.audit.length, 4);
  assert.equal(storage.writes, 4);
});

test('每个空间只能有一个根，归档任务仍保留且 ID 永不复用', () => {
  const { board } = fixture();
  publish(board);
  assert.throws(() => publish(board, spec('other')), code('INVALID_STATE'));
  complete(board, 'root');
  assert.throws(() => publish(board), code('DUPLICATE_ID'));
  assert.throws(() => publish(board, spec('child', { parentId: 'root' })), code('INVALID_STATE'));
  assert.equal(board.snapshot().board.tasks.length, 1);
});

test('默认两次拆解，第三次必须有理由，第四次即使有理由也拒绝', () => {
  const { board } = fixture();
  publish(board);
  publish(board, spec('child', { parentId: 'root' }));
  publish(board, spec('grandchild', { parentId: 'child' }));
  assert.throws(() => publish(board, spec('third', { parentId: 'grandchild' })), code('DEPTH_LIMIT'));
  publish(board, spec('third', { parentId: 'grandchild', allowThirdLevelReason: '独立兼容层需单独验收' }));
  assert.equal(byId(board.snapshot(), 'third').depth, 3);
  assert.throws(() => publish(board, spec('fourth', { parentId: 'third', allowThirdLevelReason: '任意理由' })), code('DEPTH_LIMIT'));
  assert.throws(() => publish(board, spec('missing', { parentId: 'unknown' })), code('NOT_FOUND'));
});

test('子任务只允许在未领取父任务下发布', () => {
  const { board } = fixture();
  publish(board);
  claim(board);
  assert.throws(() => publish(board, spec('child', { parentId: 'root' })), code('INVALID_STATE'));
});

test('优先级稳定排序，不改变父子身份；返回值修改不写回', () => {
  const { board } = fixture();
  publish(board);
  publish(board, spec('low', { parentId: 'root', priority: -1 }));
  publish(board, spec('high', { parentId: 'root', priority: 9 }));
  const value = publish(board, spec('equal', { parentId: 'root', priority: 9 }));
  assert.deepEqual(value.board.tasks.map(task => task.id), ['high', 'equal', 'root', 'low']);
  value.board.tasks[0].requirements = '篡改';
  value.board.audit.pop();
  assert.equal(byId(board.snapshot(), 'high').requirements, '保留原始要求');
  assert.equal(board.snapshot().board.audit.length, 4);
});

test('依赖必须存在、唯一且不能依赖自己或等待自己的祖先', () => {
  const { board, storage } = fixture();
  publish(board);
  for (const dependencies of [['missing'], ['child'], ['root']]) {
    assert.throws(() => publish(board, spec('child', { parentId: 'root', dependencies })), error => ['INVALID_GRAPH', 'DEPENDENCY_CYCLE'].includes(error.code));
  }
  publish(board, spec('a', { parentId: 'root' }));
  assert.throws(() => publish(board, spec('child', { parentId: 'root', dependencies: ['a', 'a'] })), code('INVALID_GRAPH'));
  assert.equal(storage.writes, 2);
});

test('依赖未验收不能领取，依赖归档后可以领取', () => {
  const { board } = fixture();
  publish(board);
  publish(board, spec('a', { parentId: 'root' }));
  publish(board, spec('b', { parentId: 'root', dependencies: ['a'] }));
  assert.throws(() => claim(board, 'b'), code('DEPENDENCIES_PENDING'));
  complete(board, 'a');
  assert.equal(claim(board, 'b').claimToken, 2);
});

test('两个工人同 revision 争领只有一个成功，冲突不自动重试', async () => {
  const { board, storage } = fixture();
  const published = publish(board);
  const outcomes = await Promise.allSettled(['one', 'two'].map(agentId => Promise.resolve().then(() =>
    board.claim('root', { agentId, sessionId: `s-${agentId}` }, published.revision))));
  assert.equal(outcomes.filter(outcome => outcome.status === 'fulfilled').length, 1);
  const error = outcomes.find(outcome => outcome.status === 'rejected').reason;
  assert.equal(error.code, 'REVISION_CONFLICT');
  assert.equal(error.expectedRevision, 1);
  assert.equal(error.actualRevision, 2);
  assert.equal(byId(board.snapshot()).claim.agentId, 'one');
  assert.equal(storage.writes, 2);
});

test('每个变更都要求显式正确 revision，陈旧写不丢失既有进度', () => {
  const { board } = fixture();
  publish(board);
  const actor = claim(board);
  board.report('root', { ...actor, progress: 40, note: '已完成核心' }, revision(board));
  const before = board.snapshot();
  for (const attempt of [
    () => board.publish(spec('x', { parentId: 'root' }), 0),
    () => board.claim('root', { agentId: 'x', sessionId: 'x' }, 0),
    () => board.report('root', { ...actor, progress: 1 }, 0),
    () => board.submit('root', actor, 0),
    () => board.review('root', { accepted: true, note: '完成', reviewerId: 'reviewer' }, 0),
    () => board.pause('root', 0), () => board.resume('root', 0),
    () => board.reconcile('root', { confirmedStopped: true, note: '已核对' }, 0),
  ]) assert.throws(attempt, code('REVISION_CONFLICT'));
  assert.throws(() => board.report('root', { ...actor, progress: 1 }), code('INVALID_INPUT'));
  assert.deepEqual(board.snapshot(), before);
});

test('工人只能持当前 token 汇报自己的任务，身份和状态不能注入', () => {
  const { board } = fixture();
  publish(board);
  const actor = claim(board);
  for (const input of [{ ...actor, agentId: 'other', note: '冒充' }, { ...actor, claimToken: actor.claimToken + 1, note: '旧写入' }]) {
    assert.throws(() => board.report('root', input, revision(board)), code('NOT_OWNER'));
    assert.throws(() => submit(board, { agentId: input.agentId, claimToken: input.claimToken }), code('NOT_OWNER'));
  }
  for (const extra of [{ id: 'other' }, { status: 'archived' }, { claim: { agentId: 'other' } }, { pluginId: 'other' }, { sessionId: 'other' }]) {
    assert.throws(() => board.report('root', { ...actor, note: '注入', ...extra }, revision(board)), code('INVALID_INPUT'));
  }
  assert.equal(byId(board.snapshot()).status, 'claimed');
  assert.equal(byId(board.snapshot()).claim.agentId, 'worker');
});

test('汇报保留清单、证据、留言和序号，不改变原始要求', () => {
  const { board } = fixture();
  const input = spec();
  publish(board, input);
  input.acceptance[0] = '外部修改';
  const actor = claim(board);
  const evidence = ['测试：node --test，12/12'];
  board.report('root', { ...actor, progress: 75, note: '主要实现已完成', evidence, acceptanceChecks: [true] }, revision(board));
  evidence[0] = '篡改';
  const value = board.snapshot();
  const task = byId(value);
  assert.equal(task.requirements, '保留原始要求');
  assert.deepEqual(task.acceptance, ['离线验证通过']);
  assert.deepEqual(task.acceptanceChecks, [true]);
  assert.deepEqual(task.evidence, ['测试：node --test，12/12']);
  assert.deepEqual(task.reports[0], { sequence: 3, agentId: 'worker', progress: 75, note: '主要实现已完成', evidence: ['测试：node --test，12/12'], acceptanceChecks: [true] });
  assert.deepEqual(value.board.audit.map(entry => entry.action), ['publish', 'claim', 'report']);
  assert.throws(() => board.report('root', { ...actor, acceptanceChecks: [] }, revision(board)), code('INVALID_INPUT'));
  assert.throws(() => board.report('root', actor, revision(board)), code('INVALID_INPUT'));
});

test('提交后写入冻结，参与者不能自验收，也不能用返工后的另一位工人洗掉身份', () => {
  const { board } = fixture();
  publish(board);
  const first = claim(board);
  submit(board, first);
  assert.throws(() => board.report('root', { ...first, note: '提交后补写' }, revision(board)), code('NOT_OWNER'));
  assert.throws(() => review(board, 'root', true, 'worker'), code('SELF_REVIEW'));
  review(board, 'root', false);
  const second = claim(board, 'root', 'second');
  submit(board, second);
  assert.throws(() => review(board, 'root', true, 'worker'), code('SELF_REVIEW'));
  assert.throws(() => review(board, 'root', true, 'second'), code('SELF_REVIEW'));
  assert.equal(byId(review(board)).status, 'archived');
});

test('有限返工：第三次驳回进入可见的 rework_exhausted，不能暂停恢复绕过', () => {
  const { board } = fixture();
  publish(board);
  for (let i = 0; i < TASK_BOARD_LIMITS.maxReviewRejections; i++) {
    const actor = claim(board);
    submit(board, actor);
    review(board, 'root', false);
  }
  const task = byId(board.snapshot());
  assert.equal(task.status, 'rework_exhausted');
  assert.equal(task.reviewRejections, 3);
  assert.throws(() => claim(board), code('INVALID_STATE'));
  assert.throws(() => board.pause('root', revision(board)), code('INVALID_STATE'));
  assert.throws(() => board.reconcile('root', { confirmedStopped: true, note: '绕过' }, revision(board)), code('INVALID_STATE'));
});

test('子任务全部通过也不会自动关闭根任务，根必须独立提交集成验收', () => {
  const { board } = fixture();
  publish(board);
  publish(board, spec('child', { parentId: 'root' }));
  const rootActor = claim(board);
  submit(board, rootActor);
  assert.throws(() => review(board), code('DEPENDENCIES_PENDING'));
  complete(board, 'child');
  assert.equal(byId(board.snapshot()).status, 'pending_review');
  assert.equal(byId(review(board)).status, 'archived');
});

test('根和父任务验收人必须独立于整个子树，不能只换根任务工人身份', () => {
  const { board } = fixture();
  publish(board);
  publish(board, spec('child', { parentId: 'root' }));
  publish(board, spec('grandchild', { parentId: 'child' }));
  complete(board, 'grandchild', 'grandchild-worker');
  const childActor = claim(board, 'child', 'child-worker');
  submit(board, childActor, 'child');
  assert.throws(() => review(board, 'child', true, 'grandchild-worker'), code('SELF_REVIEW'));
  review(board, 'child');
  const rootActor = claim(board, 'root', 'integrator');
  submit(board, rootActor);
  for (const contributor of ['integrator', 'child-worker', 'grandchild-worker']) {
    assert.throws(() => review(board, 'root', true, contributor), code('SELF_REVIEW'));
  }
  assert.equal(byId(review(board, 'root', true, 'independent-reviewer')).status, 'archived');
});

test('暂停立即撤销 token；恢复只待核对，确认停止后仍需显式重新领取', () => {
  const { board } = fixture();
  publish(board);
  const first = claim(board);
  board.pause('root', revision(board));
  assert.equal(byId(board.snapshot()).claim, null);
  assert.throws(() => board.report('root', { ...first, note: '暂停后旧写入' }, revision(board)), code('NOT_OWNER'));
  board.resume('root', revision(board));
  assert.equal(byId(board.snapshot()).status, 'needs_reconcile');
  assert.throws(() => claim(board), code('INVALID_STATE'));
  assert.throws(() => board.reconcile('root', { confirmedStopped: false, note: '租约已超时' }, revision(board)), code('RECONCILE_REQUIRED'));
  board.reconcile('root', { confirmedStopped: true, note: '已核对旧执行者停止且工作区完整' }, revision(board));
  assert.equal(byId(board.snapshot()).claim, null);
  assert.equal(byId(board.snapshot()).status, 'ready');
  const next = claim(board);
  assert.ok(next.claimToken > first.claimToken);
  assert.throws(() => board.report('root', { ...first, note: '旧token' }, revision(board)), code('NOT_OWNER'));
});

test('重建实例恢复树、领取、单调 token 和待验收；不自动派发', () => {
  const { board, storage } = fixture();
  publish(board);
  const first = claim(board);
  const restored = createTaskBoard({ store: createPluginData(storage) });
  assert.deepEqual(restored.snapshot(), board.snapshot());
  restored.report('root', { ...first, note: '重载后继续' }, revision(restored));
  submit(restored, first);
  const pending = createTaskBoard({ store: createPluginData(storage) });
  assert.equal(byId(pending.snapshot()).status, 'pending_review');
  review(pending, 'root', false);
  const next = claim(pending);
  assert.equal(next.claimToken, first.claimToken + 1);
});

test('暂停与待核对在重载后仍有效，旧 token 不会复活', () => {
  const { board, storage } = fixture();
  publish(board);
  const first = claim(board);
  board.pause('root', revision(board));
  const restored = createTaskBoard({ store: createPluginData(storage) });
  restored.resume('root', revision(restored));
  const again = createTaskBoard({ store: createPluginData(storage) });
  assert.equal(byId(again.snapshot()).status, 'needs_reconcile');
  assert.throws(() => again.report('root', { ...first, note: '重载后旧写入' }, revision(again)), code('NOT_OWNER'));
});

test('插件与根空间隔离，调用参数不能改 scope，其他空间键保留', () => {
  const { store, board } = fixture();
  store.set({ pluginId: 'task-board' }, 'other', { keep: true });
  publish(board);
  for (const options of [{ pluginId: 'other' }, { taskId: 'other' }]) {
    const isolated = createTaskBoard({ store, ...options });
    assert.equal(isolated.snapshot().revision, 0);
    publish(isolated);
    assert.equal(isolated.snapshot().revision, 1);
  }
  assert.deepEqual(store.read({ pluginId: 'task-board' }, 'other'), { keep: true });
  assert.equal(board.snapshot().revision, 2);
});

test('存储失败保留原值，恢复后仍按旧 revision 写；从不缓存失败状态', () => {
  const { board, storage, data } = fixture();
  publish(board);
  const before = board.snapshot();
  const raw = [...data.entries()];
  const save = storage.setItem;
  storage.setItem = () => { throw new Error('空间不足'); };
  assert.throws(() => claim(board), error => error.code === 'STORAGE_WRITE_FAILED');
  assert.deepEqual([...data.entries()], raw);
  assert.deepEqual(board.snapshot(), before);
  storage.setItem = save;
  assert.equal(claim(board).claimToken, 1);
});

test('危险ID、原型路径、访问器、稀疏数组、非JSON输入均被拒绝且不触发 getter', () => {
  const { board, storage } = fixture();
  for (const invalid of ['__proto__', 'constructor', 'x.prototype.y', 'x/constructor/y', 'x["__proto__"]', '', ' x', 'x\n']) {
    assert.throws(() => publish(board, spec(invalid)), code('INVALID_INPUT'));
  }
  let calls = 0;
  const accessor = { ...spec() };
  Object.defineProperty(accessor, 'title', { enumerable: true, get() { calls++; return '访问器'; } });
  const cycle = spec(); cycle.extra = cycle;
  for (const value of [accessor, cycle, spec('root', { acceptance: Array(1) }), spec('root', { priority: NaN }), spec('root', { title: undefined }),
    spec('root', { acceptance: ['x'], toJSON() { calls++; return {}; } }), JSON.parse('{"id":"root","title":"x","requirements":"x","acceptance":["x"],"__proto__":{}}')]) {
    assert.throws(() => publish(board, value), code('INVALID_INPUT'));
  }
  assert.equal(calls, 0);
  assert.equal(storage.writes, 0);
  assert.equal({}.polluted, undefined);
});

test('无效清单、优先级、报告和验收输入不会产生部分变更', () => {
  const { board } = fixture();
  for (const extra of [{ acceptance: [] }, { acceptance: '不是数组' }, { priority: 1001 }, { requirements: '' }, { title: 'x'.repeat(257) }, { status: 'archived' }]) {
    assert.throws(() => publish(board, spec('root', extra)), code('INVALID_INPUT'));
  }
  publish(board);
  const actor = claim(board);
  const before = board.snapshot();
  for (const extra of [{ progress: -1 }, { progress: Infinity }, { note: '' }, { evidence: [null] }, { evidence: ['x'.repeat(2049)] }, { acceptanceChecks: [1] }]) {
    assert.throws(() => board.report('root', { ...actor, ...extra }, revision(board)), code('INVALID_INPUT'));
  }
  assert.deepEqual(board.snapshot(), before);
});

test('损坏或未知版本 board 不会被覆盖；缺失 board 则可在现有空间发布', () => {
  const cases = [null, {}, { ...fixture().board.snapshot().board, version: 2 },
    { ...fixture().board.snapshot().board, tokenSequence: -1 }];
  for (const value of cases) {
    const { board, store, storage } = fixture();
    store.set({ pluginId: 'task-board' }, 'board', value);
    const writes = storage.writes;
    const expected = value?.version === 2 ? 'UNSUPPORTED_VERSION' : 'CORRUPT_DATA';
    assert.throws(() => board.snapshot(), code(expected));
    assert.throws(() => board.publish(spec(), 1), code(expected));
    assert.equal(storage.writes, writes);
  }
});

test('篡改持久化领取状态、审计、树环和归档会显式报损坏', () => {
  const mutations = [
    value => { value.tasks[0].claim = null; },
    value => { value.tasks[0].claim.token = 0; },
    value => { value.audit[0].sequence = 9; },
    value => { value.tasks[0].parentId = 'root'; },
    value => { value.tasks[0].status = 'archived'; value.tasks[0].claim = null; },
    value => { value.tasks[0].id = 'constructor'; },
  ];
  for (const mutate of mutations) {
    const { board, store } = fixture();
    publish(board); claim(board);
    const value = board.snapshot().board;
    mutate(value);
    store.set({ pluginId: 'task-board' }, 'board', value);
    assert.throws(() => board.snapshot(), code('CORRUPT_DATA'));
  }
});

test('汇报和证据有限，不静默删历史或证据', () => {
  const { board } = fixture();
  publish(board);
  const actor = claim(board);
  for (let i = 0; i < TASK_BOARD_LIMITS.maxReportsPerTask; i++) {
    board.report('root', { ...actor, note: `留言${i}`, evidence: [`证据${i}`] }, revision(board));
  }
  const before = board.snapshot();
  assert.throws(() => board.report('root', { ...actor, note: '超限留言' }, revision(board)), code('LIMIT_EXCEEDED'));
  assert.throws(() => board.report('root', { ...actor, evidence: ['超限证据'] }, revision(board)), code('LIMIT_EXCEEDED'));
  assert.deepEqual(board.snapshot(), before);
});

test('审计到达128项后显式停止，不删除记录、不发布部分状态', () => {
  const { board } = fixture();
  publish(board);
  const cycle = ['pause', 'resume', 'reconcile'];
  for (let i = 1; i < TASK_BOARD_LIMITS.maxAudit; i++) {
    const action = cycle[(i - 1) % cycle.length];
    if (action === 'reconcile') board.reconcile('root', { confirmedStopped: true, note: '人工核对' }, revision(board));
    else board[action]('root', revision(board));
  }
  const before = board.snapshot();
  assert.equal(before.board.audit.length, 128);
  const next = cycle[(TASK_BOARD_LIMITS.maxAudit - 1) % cycle.length];
  assert.throws(() => next === 'reconcile'
    ? board.reconcile('root', { confirmedStopped: true, note: '人工核对' }, revision(board))
    : board[next]('root', revision(board)), code('LIMIT_EXCEEDED'));
  assert.deepEqual(board.snapshot(), before);
});

test('任务数量和60KiB整板大小主动限额，默认插件存储可完整承载', () => {
  const { board } = fixture();
  publish(board);
  for (let i = 1; i < TASK_BOARD_LIMITS.maxTasks; i++) publish(board, spec(`child-${i}`, { parentId: 'root' }));
  assert.throws(() => publish(board, spec('over', { parentId: 'root' })), code('LIMIT_EXCEEDED'));
  assert.equal(board.snapshot().board.tasks.length, 48);
  const { board: large } = fixture();
  publish(large, spec('root', { requirements: '测'.repeat(4096) }));
  let stopped = false;
  for (let i = 0; i < 12; i++) {
    const before = large.snapshot();
    try { publish(large, spec(`large-${i}`, { parentId: 'root', requirements: '测'.repeat(4096) })); }
    catch (error) {
      assert.equal(error.code, 'LIMIT_EXCEEDED');
      assert.deepEqual(large.snapshot(), before);
      stopped = true;
      break;
    }
  }
  assert.equal(stopped, true);
});

test('缺失、异步或不递增的存储适配器不会被当作成功', () => {
  for (const store of [null, {}, { snapshot() {} }]) assert.throws(() => createTaskBoard({ store }), code('INVALID_STORE'));
  for (const value of [null, { revision: -1, values: {} }, { revision: 0, values: null }, Promise.resolve({ revision: 0, values: {} })]) {
    const board = createTaskBoard({ store: { snapshot: () => value, transact() {} } });
    assert.throws(() => board.snapshot(), code('INVALID_STORE'));
  }
  for (const saved of [undefined, { revision: 0 }, Promise.resolve({ revision: 1 })]) {
    const board = createTaskBoard({ store: { snapshot: () => ({ revision: 0, values: {} }), transact: () => saved } });
    assert.throws(() => board.publish(spec(), 0), code('INVALID_STORE'));
  }
});

test('底层CAS在读取与提交之间检测并发时，冲突原样传播且不吞掉其他写入', () => {
  const { store } = fixture();
  let race = true;
  const board = createTaskBoard({ store: {
    snapshot: scope => store.snapshot(scope),
    transact(scope, expectedRevision, changes, removeKeys) {
      if (race) { race = false; store.set(scope, 'other-writer', 'preserved'); }
      return store.transact(scope, expectedRevision, changes, removeKeys);
    },
  } });
  assert.throws(() => board.publish(spec(), 0), error => error.code === 'REVISION_CONFLICT');
  assert.equal(board.snapshot().board.tasks.length, 0);
  assert.equal(board.snapshot().revision, 1);
  assert.equal(store.read({ pluginId: 'task-board' }, 'other-writer'), 'preserved');
});
