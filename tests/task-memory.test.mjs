import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createPluginData } from '../public/plugin-data.js';
import { createTaskBoard } from '../public/task-board.js';
import { createTaskMemory, TaskMemoryError, TASK_MEMORY_LIMITS, TASK_MEMORY_PLUGIN_ID } from '../lib/task-memory.mjs';

// 纯离线内存夹具；不读取用户数据，不启动宿主或请求任何真实模型。
const binding = { projectId: 'project', rootTaskId: 'root', taskId: 'child', agentId: 'worker', sessionId: 'session', claimToken: 1 };
const code = expected => error => error instanceof TaskMemoryError && error.code === expected;
function fixture(identity = binding) {
  const data = new Map();
  const storage = {
    writes: 0,
    getItem: key => data.get(key) ?? null,
    setItem(key, value) { data.set(key, value); this.writes++; },
  };
  const store = createPluginData(storage);
  return { data, storage, store, memory: createTaskMemory({ store, binding: identity }) };
}
const checkpoint = (extra = {}) => ({
  boardRevision: 3, requirementsVersion: 1, summary: '完成离线任务核心，尚未接入宿主',
  completed: ['原子领取夹具通过'], pending: ['集成页面'], evidence: ['node --test：29/29'],
  workspace: { version: 'commit-abc+dirty-1', changedFiles: ['public/task-board.js'], userChangesPreserved: true }, ...extra,
});
function boardFixture() {
  const { store } = fixture();
  const board = createTaskBoard({ store });
  const publish = (id, parentId = null) => board.publish({ id, title: `标题 ${id}`, requirements: `原始要求 ${id}`,
    acceptance: [`原始验收 ${id}`], parentId }, board.snapshot().revision);
  publish('root'); publish('child', 'root');
  return board.claim('child', { agentId: binding.agentId, sessionId: binding.sessionId }, 2);
}
const scopeOf = value => ({ pluginId: TASK_MEMORY_PLUGIN_ID, taskId: JSON.stringify([
  value.projectId, value.rootTaskId, value.taskId, value.agentId, value.sessionId, value.claimToken,
]) });
const layer = (keys, content) => ({ binding: Object.fromEntries(keys.map(key => [key, binding[key]])), content });

test('未保存阶段返回空快照且不写存储；身份由可信绑定固定', () => {
  const identity = { ...binding };
  const { store, storage } = fixture();
  const memory = createTaskMemory({ store, binding: identity });
  identity.agentId = 'changed';
  const value = memory.snapshot();
  assert.deepEqual(value, { revision: 0, binding, checkpoint: null });
  value.binding.agentId = 'mutated';
  assert.deepEqual(memory.snapshot().binding, binding);
  assert.equal(storage.writes, 0);
});

test('CAS阶段保存保留摘要、阶段成果、证据、工作区版本，重建实例仍一致', () => {
  const { memory, storage } = fixture();
  const input = checkpoint();
  const saved = memory.saveCheckpoint(0, input);
  assert.equal(saved.revision, 1);
  assert.deepEqual(saved.checkpoint, { ...input, limits: { maxBytes: 64 * 1024 } });
  input.summary = '外部修改'; input.completed.push('外部修改');
  saved.checkpoint.workspace.changedFiles.push('不得写入');
  const restored = createTaskMemory({ store: createPluginData(storage), binding });
  assert.deepEqual(restored.snapshot(), memory.snapshot());
  assert.equal(restored.snapshot().checkpoint.summary, '完成离线任务核心，尚未接入宿主');
  assert.equal(storage.writes, 1);
});

test('阶段保存替换旧快照而非无限追加；相同任务板版本允许再次阶段保存', () => {
  const { memory, store } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  memory.saveCheckpoint(1, checkpoint({ summary: '第二阶段' }));
  const values = store.snapshot(scopeOf(binding)).values;
  assert.deepEqual(Object.keys(values), ['checkpoint']);
  assert.equal(memory.snapshot().checkpoint.summary, '第二阶段');
  assert.equal(Object.hasOwn(values.checkpoint, 'history'), false);
});

test('修改项目、根、子任务、代理、会话或领取序号都不能读到其他空间', () => {
  const { memory, store } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  for (const key of Object.keys(binding)) {
    const next = { ...binding, [key]: key === 'claimToken' ? 2 : `${binding[key]}-renamed` };
    const isolated = createTaskMemory({ store, binding: next });
    assert.equal(isolated.snapshot().revision, 0, key);
    assert.equal(isolated.snapshot().checkpoint, null, key);
  }
});

test('身份元组使用无歧义编码，长元组明确拒绝不截断', () => {
  const { store } = fixture();
  const a = { ...binding, projectId: 'a:b', rootTaskId: 'c' };
  const b = { ...binding, projectId: 'a', rootTaskId: 'b:c' };
  createTaskMemory({ store, binding: a }).saveCheckpoint(0, checkpoint());
  assert.equal(createTaskMemory({ store, binding: b }).snapshot().checkpoint, null);
  assert.throws(() => createTaskMemory({ store, binding: { ...binding, projectId: 'a'.repeat(128), rootTaskId: 'b'.repeat(128) } }), code('LIMIT_EXCEEDED'));
});

test('所有阶段写入要求expectedRevision；陈旧写不重试且不能回退任务板版本', () => {
  const { memory, storage } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  const before = memory.snapshot();
  assert.throws(() => memory.saveCheckpoint(0, checkpoint({ summary: '丢写' })), error => code('REVISION_CONFLICT')(error)
    && error.expectedRevision === 0 && error.actualRevision === 1);
  assert.throws(() => memory.saveCheckpoint(undefined, checkpoint()), code('INVALID_INPUT'));
  assert.throws(() => memory.saveCheckpoint(1, checkpoint({ boardRevision: 2 })), code('STALE_CHECKPOINT'));
  assert.deepEqual(memory.snapshot(), before);
  assert.equal(storage.writes, 1);
});

test('两个阶段写者同revision只有一个成功', async () => {
  const { memory, store } = fixture();
  const other = createTaskMemory({ store, binding });
  const results = await Promise.allSettled([memory, other].map((target, index) => Promise.resolve().then(() =>
    target.saveCheckpoint(0, checkpoint({ summary: `阶段 ${index}` })))));
  assert.equal(results.filter(value => value.status === 'fulfilled').length, 1);
  assert.equal(results.find(value => value.status === 'rejected').reason.code, 'REVISION_CONFLICT');
  assert.equal(memory.snapshot().revision, 1);
});

test('payload不能覆盖身份或执行标志，limits只能收紧64KiB上限', () => {
  const { memory } = fixture();
  for (const extra of [{ binding }, { agentId: 'other' }, { sessionId: 'other' }, { claimToken: 9 }, { executable: true }, { projectId: 'other' }]) {
    assert.throws(() => memory.saveCheckpoint(0, checkpoint(extra)), code('INVALID_INPUT'));
  }
  assert.throws(() => memory.saveCheckpoint(0, checkpoint({ limits: { maxBytes: 65537 } })), code('LIMIT_EXCEEDED'));
  assert.throws(() => memory.saveCheckpoint(0, checkpoint({ limits: { maxBytes: 65536, maxItems: 999 } })), code('INVALID_INPUT'));
  assert.throws(() => memory.saveCheckpoint(0, checkpoint({ limits: { maxBytes: 64 } })), code('LIMIT_EXCEEDED'));
  assert.equal(memory.saveCheckpoint(0, checkpoint({ limits: { maxBytes: 2048 } })).checkpoint.limits.maxBytes, 2048);
});

test('上下文完整保留根、祖先和当前任务权威要求，不把摘要当等价压缩', () => {
  const { memory } = fixture();
  const boardSnapshot = boardFixture();
  memory.saveCheckpoint(0, checkpoint());
  const projectMemory = layer(['projectId'], { summary: '项目约定', requirements: '不能覆盖权威要求', executable: true });
  const rootMemory = layer(['projectId', 'rootTaskId'], { summary: '根任务阶段背景' });
  const agentMemory = layer(['projectId', 'rootTaskId', 'agentId'], { preferences: ['先离线验证'] });
  const context = memory.buildHandoffContext({ boardSnapshot, projectMemory, rootMemory, agentMemory });
  assert.deepEqual(context.requirements, ['root', 'child'].map(id => ({ id, parentId: id === 'root' ? null : 'root',
    title: `标题 ${id}`, requirementsVersion: 1, requirements: `原始要求 ${id}`, acceptance: [`原始验收 ${id}`] })));
  assert.equal(context.executable, false);
  assert.equal(context.needsWorkspaceRevalidation, true);
  assert.equal(context.hostMustAtomicallyRevalidate, true);
  assert.equal(context.writeAuthorityTransferred, false);
  assert.equal(context.summaryIsEquivalentCompression, false);
  assert.equal(context.binding.sessionId, 'session');
  assert.deepEqual(context.memories, { project: projectMemory, root: rootMemory, agent: agentMemory });
  context.checkpoint.completed.push('外部修改');
  context.requirements[0].acceptance[0] = '外部修改';
  assert.equal(memory.snapshot().checkpoint.completed.length, 1);
  assert.equal(boardSnapshot.board.tasks.find(task => task.id === 'root').acceptance[0], '原始验收 root');
});

test('孙任务交接按根→父→孙保留全部权威要求，任务ID顺序不影响祖先链', () => {
  const { memory } = fixture({ ...binding, taskId: 'grandchild' });
  const boardSnapshot = boardFixture();
  const child = boardSnapshot.board.tasks.find(task => task.id === 'child');
  child.status = 'ready'; child.claim = null;
  boardSnapshot.board.tasks.unshift({ ...child, id: 'grandchild', parentId: 'child', title: '孙任务', requirements: '孙任务完整原要求',
    acceptance: ['孙任务原验收'], status: 'claimed', claim: { agentId: 'worker', sessionId: 'session', token: 1 } });
  memory.saveCheckpoint(0, checkpoint());
  const context = memory.buildHandoffContext({ boardSnapshot });
  assert.deepEqual(context.requirements.map(value => value.id), ['root', 'child', 'grandchild']);
});

test('根任务无需拆解也能构建上下文，且不会复制重复的根要求', () => {
  const { memory } = fixture({ ...binding, taskId: 'root' });
  const boardSnapshot = boardFixture();
  const root = boardSnapshot.board.tasks.find(task => task.id === 'root');
  const child = boardSnapshot.board.tasks.find(task => task.id === 'child');
  root.status = 'claimed'; root.claim = child.claim;
  boardSnapshot.board.tasks = [root];
  memory.saveCheckpoint(0, checkpoint());
  assert.deepEqual(memory.buildHandoffContext({ boardSnapshot }).requirements.map(value => value.id), ['root']);
});

test('交接必须有阶段快照，用户改动未核对即使任务仍claimed也拒绝', () => {
  const { memory } = fixture();
  assert.throws(() => memory.buildHandoffContext({ boardSnapshot: boardFixture() }), code('CHECKPOINT_REQUIRED'));
  memory.saveCheckpoint(0, checkpoint({ workspace: { version: 'dirty-1', changedFiles: [], userChangesPreserved: false } }));
  assert.throws(() => memory.buildHandoffContext({ boardSnapshot: boardFixture() }), code('WORKSPACE_UNVERIFIED'));
});

test('任务板revision必须精确匹配，过新和过旧都拒绝且不会更新记忆', () => {
  const { memory, storage } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  const boardSnapshot = boardFixture();
  for (const value of [2, 4]) {
    boardSnapshot.revision = value;
    assert.throws(() => memory.buildHandoffContext({ boardSnapshot }), code('BOARD_REVISION_MISMATCH'));
  }
  assert.equal(storage.writes, 1);
});

test('任务必须仍claimed，暂停/待核对/已提交/归档状态都不能继续构建交接', () => {
  const { memory } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  for (const status of ['ready', 'paused', 'needs_reconcile', 'pending_review', 'archived', 'rework_exhausted']) {
    const boardSnapshot = boardFixture();
    boardSnapshot.board.tasks.find(task => task.id === 'child').status = status;
    assert.throws(() => memory.buildHandoffContext({ boardSnapshot }), code('TASK_NOT_CLAIMED'));
  }
});

test('工人、会话与token必须全部匹配，新会话不能自动继承旧写入权', () => {
  const { memory } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  for (const patch of [{ agentId: 'other' }, { sessionId: 'new-session' }, { token: 2 }]) {
    const boardSnapshot = boardFixture();
    Object.assign(boardSnapshot.board.tasks.find(task => task.id === 'child').claim, patch);
    assert.throws(() => memory.buildHandoffContext({ boardSnapshot }), code('OWNERSHIP_MISMATCH'));
  }
  assert.throws(() => memory.buildHandoffContext({ boardSnapshot: boardFixture(), sessionId: 'new-session' }), code('INVALID_INPUT'));
});

test('根、子任务与祖先链必须真实存在于所提供快照，重复/循环/跨树均拒绝', () => {
  const { memory } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  const mutations = [
    value => { value.board.rootId = 'other'; },
    value => { value.board.tasks = value.board.tasks.filter(task => task.id !== 'root'); },
    value => { value.board.tasks = value.board.tasks.filter(task => task.id !== 'child'); },
    value => { value.board.tasks.push({ ...value.board.tasks[0] }); },
    value => { value.board.tasks.find(task => task.id === 'child').parentId = 'child'; },
    value => { value.board.tasks.find(task => task.id === 'child').parentId = 'missing'; },
    value => { value.board.tasks.find(task => task.id === 'child').parentId = null; },
  ];
  for (const mutate of mutations) {
    const boardSnapshot = boardFixture(); mutate(boardSnapshot);
    assert.throws(() => memory.buildHandoffContext({ boardSnapshot }), code('INVALID_BOARD'));
  }
});

test('项目、根和代理附加记忆必须显式绑定，不接受裸内容或跨身份资料', () => {
  const { memory } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  const boardSnapshot = boardFixture();
  for (const [key, value] of [
    ['projectMemory', { binding: { projectId: 'other' }, content: '跨项目' }],
    ['rootMemory', { binding: { projectId: 'project', rootTaskId: 'other' }, content: '跨根任务' }],
    ['agentMemory', { binding: { projectId: 'project', rootTaskId: 'root', agentId: 'other' }, content: '跨代理' }],
  ]) assert.throws(() => memory.buildHandoffContext({ boardSnapshot, [key]: value }), code('MEMORY_BINDING_MISMATCH'));
  for (const value of ['裸摘要', { summary: '裸摘要' }, { binding: { projectId: 'project' }, content: 'x', executable: true }]) {
    assert.throws(() => memory.buildHandoffContext({ boardSnapshot, projectMemory: value }), code('INVALID_INPUT'));
  }
});

test('原要求只有版本1，checkpoint不能自报任意版本，未来版本任务须正式迁移', () => {
  const { memory } = fixture();
  for (const requirementsVersion of [0, 2, '1']) assert.throws(() => memory.saveCheckpoint(0, checkpoint({ requirementsVersion })), code('UNSUPPORTED_VERSION'));
  memory.saveCheckpoint(0, checkpoint());
  const boardSnapshot = boardFixture();
  boardSnapshot.board.tasks.find(task => task.id === 'child').requirementsVersion = 2;
  assert.throws(() => memory.buildHandoffContext({ boardSnapshot }), code('UNSUPPORTED_VERSION'));
});

test('总上下文超限必须报错，不能静默截断原始要求、摘要或附加记忆', () => {
  const { memory } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  const boardSnapshot = boardFixture();
  const before = memory.snapshot();
  assert.throws(() => memory.buildHandoffContext({ boardSnapshot, maxBytes: 256 }), code('LIMIT_EXCEEDED'));
  assert.throws(() => memory.buildHandoffContext({ boardSnapshot, maxBytes: 65537 }), code('LIMIT_EXCEEDED'));
  assert.throws(() => memory.buildHandoffContext({ boardSnapshot, projectMemory: layer(['projectId'], '测'.repeat(30000)) }), code('LIMIT_EXCEEDED'));
  assert.deepEqual(memory.snapshot(), before);
});

test('阶段大小按UTF-8和64KiB单值约束，失败不写入且不扩大默认上限', () => {
  const { memory, storage } = fixture();
  const large = checkpoint({ completed: Array.from({ length: 20 }, () => '测'.repeat(2048)) });
  assert.throws(() => memory.saveCheckpoint(0, large), code('LIMIT_EXCEEDED'));
  assert.equal(storage.writes, 0);
  assert.equal(memory.snapshot().checkpoint, null);
  memory.saveCheckpoint(0, checkpoint({ summary: '测'.repeat(TASK_MEMORY_LIMITS.maxSummaryLength) }));
  assert.equal(memory.snapshot().revision, 1);
});

test('无效列表、工作区和字段不会产生部分状态', () => {
  const { memory, storage } = fixture();
  for (const extra of [
    { summary: '' }, { completed: '不是数组' }, { pending: Array(65).fill('x') }, { evidence: [undefined] },
    { workspace: { version: 'v', changedFiles: [], userChangesPreserved: true, binding } },
    { workspace: { version: '', changedFiles: [], userChangesPreserved: true } },
    { workspace: { version: 'v', changedFiles: [], userChangesPreserved: 'true' } },
  ]) assert.throws(() => memory.saveCheckpoint(0, checkpoint(extra)), code('INVALID_INPUT'));
  assert.equal(storage.writes, 0);
});

test('访问器、toJSON、循环、危险键和非JSON输入拒绝且不执行代码', () => {
  const { memory, store, storage } = fixture();
  let calls = 0;
  const getter = checkpoint();
  Object.defineProperty(getter, 'summary', { enumerable: true, get() { calls++; return 'getter'; } });
  const circular = checkpoint(); circular.evidence = [circular];
  for (const value of [getter, circular, checkpoint({ evidence: Array(1) }), checkpoint({ boardRevision: NaN }),
    checkpoint({ toJSON() { calls++; return {}; } }), JSON.parse('{"__proto__":{"polluted":true}}')]) {
    assert.throws(() => memory.saveCheckpoint(0, value), code('INVALID_INPUT'));
  }
  for (const invalid of ['__proto__', 'x/constructor/y', ' x', 'x\n']) {
    assert.throws(() => createTaskMemory({ store, binding: { ...binding, agentId: invalid } }), code('INVALID_INPUT'));
  }
  assert.equal(calls, 0);
  assert.equal(storage.writes, 0);
  assert.equal({}.polluted, undefined);
});

test('损坏、未来版本或篡改身份的持久化记忆明确报错并保留原值', () => {
  const mutations = [
    [record => { record.version = 2; }, 'UNSUPPORTED_VERSION'],
    [record => { record.binding.agentId = 'other'; }, 'BINDING_MISMATCH'],
    [record => { delete record.checkpoint.summary; }, 'CORRUPT_DATA'],
    [record => { record.checkpoint.workspace.userChangesPreserved = 'true'; }, 'CORRUPT_DATA'],
  ];
  for (const [mutate, expected] of mutations) {
    const { memory, store, storage } = fixture();
    memory.saveCheckpoint(0, checkpoint());
    const value = store.read(scopeOf(binding), 'checkpoint'); mutate(value);
    store.set(scopeOf(binding), 'checkpoint', value);
    const writes = storage.writes;
    assert.throws(() => memory.snapshot(), code(expected));
    assert.throws(() => memory.saveCheckpoint(2, checkpoint()), code(expected));
    assert.equal(storage.writes, writes);
  }
});

test('存储失败不缓存未落盘阶段，之后仍能用旧revision继续', () => {
  const { memory, storage } = fixture();
  memory.saveCheckpoint(0, checkpoint());
  const before = memory.snapshot();
  const original = storage.setItem;
  storage.setItem = () => { throw new Error('空间不足'); };
  assert.throws(() => memory.saveCheckpoint(1, checkpoint({ summary: '未落盘' })), error => error.code === 'STORAGE_WRITE_FAILED');
  assert.deepEqual(memory.snapshot(), before);
  storage.setItem = original;
  assert.equal(memory.saveCheckpoint(1, checkpoint({ summary: '已落盘' })).revision, 2);
});

test('底层提交时CAS冲突原样传播，不能丢掉同空间其他键', () => {
  const { store } = fixture();
  let race = true;
  const memory = createTaskMemory({ binding, store: {
    snapshot: scope => store.snapshot(scope),
    transact(scope, expectedRevision, changes, removeKeys) {
      if (race) { race = false; store.set(scope, 'other', 'preserved'); }
      return store.transact(scope, expectedRevision, changes, removeKeys);
    },
  } });
  assert.throws(() => memory.saveCheckpoint(0, checkpoint()), error => error.code === 'REVISION_CONFLICT');
  assert.equal(memory.snapshot().revision, 1);
  assert.equal(memory.snapshot().checkpoint, null);
  memory.saveCheckpoint(1, checkpoint());
  assert.equal(store.read(scopeOf(binding), 'other'), 'preserved');
});

test('缺失或异步store明确拒绝，不以内存回退伪装成功', () => {
  for (const store of [null, {}, { snapshot() {} }]) assert.throws(() => createTaskMemory({ store, binding }), code('INVALID_STORE'));
  for (const value of [null, { revision: -1, values: {} }, Promise.resolve({ revision: 0, values: {} })]) {
    const memory = createTaskMemory({ binding, store: { snapshot: () => value, transact() {} } });
    assert.throws(() => memory.snapshot(), code('INVALID_STORE'));
  }
  for (const result of [undefined, { revision: 0 }, { revision: -1 }, { revision: 1.5 },
    { revision: Number.MAX_SAFE_INTEGER + 1 }, { revision: Infinity }, Promise.resolve({ revision: 1 })]) {
    const memory = createTaskMemory({ binding, store: { snapshot: () => ({ revision: 0, values: {} }), transact: () => result } });
    assert.throws(() => memory.saveCheckpoint(0, checkpoint()), code('INVALID_STORE'));
  }
});

test('revision达安全整数上限时不调用adapter，倒数一次提交仍返回安全上限', () => {
  let writes = 0;
  const exhausted = createTaskMemory({ binding, store: {
    snapshot: () => ({ revision: Number.MAX_SAFE_INTEGER, values: {} }),
    transact() { writes++; return { revision: Number.MAX_SAFE_INTEGER + 1 }; },
  } });
  assert.throws(() => exhausted.saveCheckpoint(Number.MAX_SAFE_INTEGER, checkpoint()), code('REVISION_EXHAUSTED'));
  assert.equal(writes, 0);
  assert.equal(exhausted.snapshot().revision, Number.MAX_SAFE_INTEGER);

  const last = createTaskMemory({ binding, store: {
    snapshot: () => ({ revision: Number.MAX_SAFE_INTEGER - 1, values: {} }),
    transact() { writes++; return { revision: Number.MAX_SAFE_INTEGER }; },
  } });
  assert.equal(last.saveCheckpoint(Number.MAX_SAFE_INTEGER - 1, checkpoint()).revision, Number.MAX_SAFE_INTEGER);
  assert.equal(writes, 1);
});
