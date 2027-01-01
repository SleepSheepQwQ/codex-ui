import assert from 'node:assert/strict';
import { test } from 'node:test';
import { BUDGET_METRICS, validateExecutionIdentity, evaluateBudgets, evaluateAuthorization,
  evaluateSupervision, selectRoleProvider, planScheduling, advanceHandoff } from '../lib/execution-policy.mjs';

const identity = (id = 'task', rootTaskId = 'root') => ({ rootTaskId, taskId: id, agentId: `agent-${id}`, sessionId: `session-${id}` });
const level = () => Object.fromEntries([['warning', false], ...BUDGET_METRICS.map(metric => [metric,
  { limit: 100, used: 0, source: 'measured', unit: metric === 'cost' ? 'CNY' : metric }])]);
const budgets = () => ({ global: level(), root: level(), task: level() });
const supervision = () => ({ repeatedFailures: 0, maxRepeatedFailures: 2, stagnantChecks: 0, maxStagnantChecks: 3 });
const provider = () => ({ role: 'worker', allowlist: [{ role: 'worker', providerId: 'p', clientId: 'c' }],
  selection: { providerId: 'p', clientId: 'c' } });
const grant = (id = 'task', root = 'root') => ({ ...identity(id, root), generation: 2, revoked: false, approvedBy: 'user',
  actions: ['schedule:read', 'schedule:write'], scopes: [{ workspaceId: 'workspace', path: 'src' }] });
const request = () => ({ ...identity(), currentGeneration: 2, action: 'schedule:write',
  scope: { workspaceId: 'workspace', path: 'src/lib' } });
const task = (id = 'task', root = 'root') => ({ identity: identity(id, root), binding: identity(id, root), status: 'ready',
  priority: 0, dependencies: [], access: { mode: 'write', workspaceId: 'workspace', paths: [`src/${id}`] },
  budgets: budgets(), authorization: { grant: grant(id, root), currentGeneration: 2 },
  supervision: supervision(), provider: provider() });
const schedule = (tasks = [task()]) => ({ tasks, running: [], concurrency: { global: 3, root: 2 },
  controls: { stopRequested: false, pendingApprovals: 0, oldExecutorsReconciled: true } });
const handoff = () => ({ taskId: 'task', phase: 'prepare', continuationFailures: 0,
  oldExecutor: { agentId: 'agent', sessionId: 'old', epoch: 4 },
  newExecutor: { agentId: 'agent', sessionId: 'new', epoch: 5 } });
const handoffEvents = state => [
  { type: 'workspace_checked', taskId: 'task', checked: true, userChangesPreserved: true, workspaceVersion: 'revision-1' },
  { type: 'old_executor_stopped', taskId: 'task', stopConfirmed: true, backendIdleConfirmed: true,
    executor: state.oldExecutor, evidenceId: 'stop-1' },
  { type: 'ownership_transferred', taskId: 'task', workspaceVersion: 'revision-1', uniqueWriterConfirmed: true,
    fencingEnforced: true, from: state.oldExecutor, to: state.newExecutor },
  { type: 'accepted', taskId: 'task', workspaceVersion: 'revision-1', accepted: true, executor: state.newExecutor },
];

test('身份需要四个独立命名字段及匹配绑定，不从会话推断任务', () => {
  assert.equal(validateExecutionIdentity(identity(), identity()).allowed, true);
  for (const field of ['rootTaskId', 'taskId', 'agentId', 'sessionId']) {
    const bad = identity(); delete bad[field];
    assert.equal(validateExecutionIdentity(bad, identity()).allowed, false);
    assert.equal(validateExecutionIdentity(identity(), { ...identity(), [field]: 'other' }).allowed, false);
  }
  assert.equal(validateExecutionIdentity(null, null).allowed, false);
  const sameText = { rootTaskId: 'x', taskId: 'x', agentId: 'x', sessionId: 'x' };
  assert.equal(validateExecutionIdentity(sameText, sameText).allowed, true);
});

test('三级预算全部明确才允许旧会话请求，实际零与未知分开', () => {
  const good = evaluateBudgets(budgets());
  assert.equal(good.allowed, true);
  assert.equal(good.oldSessionMayRequest, true);
  assert.equal(good.observations.length, 12);
  for (const levelName of ['global', 'root', 'task']) {
    const missing = budgets(); delete missing[levelName];
    assert.equal(evaluateBudgets(missing).allowed, false);
    for (const metric of BUDGET_METRICS) {
      const unknown = budgets(); unknown[levelName][metric].source = 'unknown';
      const result = evaluateBudgets(unknown);
      assert.equal(result.allowed, false);
      assert.equal(result.oldSessionMayRequest, false);
      assert.equal(result.observations.find(item => item.level === levelName && item.metric === metric).used, null);
    }
  }
});

test('70% 精确边界和预警准备交接，任一级任一指标达限不再请求旧会话', () => {
  for (const levelName of ['global', 'root', 'task']) for (const metric of BUDGET_METRICS) {
    const source = budgets(); source[levelName][metric].used = 69;
    assert.equal(evaluateBudgets(source).prepareHandoff, false);
    source[levelName][metric].used = 70;
    assert.equal(evaluateBudgets(source).prepareHandoff, true);
    assert.equal(evaluateBudgets(source).allowed, true);
    source[levelName][metric].used = 100;
    assert.equal(evaluateBudgets(source).oldSessionMayRequest, false);
    source[levelName][metric].used = 101;
    assert.equal(evaluateBudgets(source).allowed, false);
  }
  const warning = budgets(); warning.root.warning = true;
  assert.equal(evaluateBudgets(warning).prepareHandoff, true);
});

test('未知、非法额度、错误计量单位和币种混用均不补零', () => {
  for (const used of [undefined, null, NaN, Infinity, -1, '0', 0.5]) {
    const source = budgets(); source.task.requests.used = used;
    assert.equal(evaluateBudgets(source).allowed, false);
  }
  for (const limit of [undefined, null, 0, -1, Infinity, NaN, '100', 0.5]) {
    const source = budgets(); source.global.requests.limit = limit;
    assert.equal(evaluateBudgets(source).allowed, false);
  }
  const badUnit = budgets(); badUnit.root.inputTokens.unit = 'characters';
  assert.equal(evaluateBudgets(badUnit).allowed, false);
  const mixed = budgets(); mixed.task.cost.unit = 'USD';
  assert.equal(evaluateBudgets(mixed).allowed, false);
  const noWarning = budgets(); delete noWarning.root.warning;
  assert.equal(evaluateBudgets(noWarning).allowed, false);
});

test('预算估算保留来源而不伪装实测，费用可为小数', () => {
  const source = budgets(); source.task.cost = { limit: 0.2, used: 0.14, source: 'estimated', unit: 'CNY' };
  const result = evaluateBudgets(source);
  assert.equal(result.allowed, true);
  assert.equal(result.prepareHandoff, true);
  assert.equal(result.observations.at(-1).source, 'estimated');
});

test('授权严格绑定身份、用户批准、撤权代次、动作和规范化范围', () => {
  assert.equal(evaluateAuthorization(grant(), request()).allowed, true);
  for (const patch of [{ approvedBy: 'agent' }, { approvedBy: undefined }, { revoked: true },
    { revoked: undefined }, { generation: 1 }, { generation: 3 }, { taskId: 'other' },
    { agentId: 'other' }, { sessionId: 'other' }, { rootTaskId: 'other' }, { actions: [] }, { scopes: [] }]) {
    assert.equal(evaluateAuthorization({ ...grant(), ...patch }, request()).allowed, false);
  }
  for (const currentGeneration of [undefined, -1, 1, 3, '2']) {
    assert.equal(evaluateAuthorization(grant(), { ...request(), currentGeneration }).allowed, false);
  }
  for (const scopePath of ['src-other', 'src/../private', '/src', 'src//lib', 'src/./lib', 'src\\lib']) {
    assert.equal(evaluateAuthorization(grant(), { ...request(), scope: { workspaceId: 'workspace', path: scopePath } }).allowed, false);
  }
  assert.equal(evaluateAuthorization(grant(), { ...request(), scope: { workspaceId: 'different', path: 'src' } }).allowed, false);
  assert.equal(evaluateAuthorization(null, null).allowed, false);
});

test('重复失败和停滞分别计数，到上限即停且没有无限默认', () => {
  assert.equal(evaluateSupervision(supervision()).allowed, true);
  for (const patch of [{ repeatedFailures: 2 }, { stagnantChecks: 3 }, { maxRepeatedFailures: Infinity },
    { maxStagnantChecks: 0 }, { repeatedFailures: undefined }, { stagnantChecks: -1 }]) {
    assert.equal(evaluateSupervision({ ...supervision(), ...patch }).allowed, false);
  }
});

test('角色映射只接受显式 allowlist 的供应商和客户端组合，不产生审批', () => {
  const good = provider();
  const selected = selectRoleProvider(good.role, good.allowlist, good.selection);
  assert.equal(selected.allowed, true);
  assert.equal(selected.grantsApproval, false);
  for (const [role, allowlist, selection] of [
    ['planner', good.allowlist, good.selection], ['worker', [], good.selection],
    ['worker', good.allowlist, { providerId: 'p', clientId: 'other' }],
    ['worker', good.allowlist, undefined], ['worker', undefined, good.selection],
  ]) assert.equal(selectRoleProvider(role, allowlist, selection).allowed, false);
});

test('调度只输出候选且要求原子重核验，按优先级和有限并发保留拟议槽', () => {
  const low = task('low'), high = task('high'), middle = task('middle');
  high.priority = 20; middle.priority = 10;
  const result = planScheduling(schedule([low, high, middle]));
  assert.deepEqual(result.candidateIds, ['high', 'middle']);
  assert.ok(result.blocked[0].reasons.includes('concurrency_limit'));
  assert.equal(result.executable, false);
  assert.equal(result.requiresAtomicRevalidation, true);
  const twoRoots = schedule([task('one'), task('two', 'another')]); twoRoots.concurrency = { global: 1, root: 2 };
  assert.equal(planScheduling(twoRoots).candidateIds.length, 1);
});

test('停止开关、审批未决、失联旧执行者与未知快照全部阻断', () => {
  for (const controls of [undefined, {}, { stopRequested: true, pendingApprovals: 0, oldExecutorsReconciled: true },
    { stopRequested: false, pendingApprovals: 1, oldExecutorsReconciled: true },
    { stopRequested: false, pendingApprovals: 0, oldExecutorsReconciled: false }]) {
    assert.deepEqual(planScheduling({ ...schedule(), controls }).candidateIds, []);
  }
  for (const patch of [{ running: undefined }, { tasks: null }, { concurrency: undefined },
    { concurrency: { global: Infinity, root: 1 } }, { concurrency: { global: 1, root: 0 } }]) {
    assert.deepEqual(planScheduling({ ...schedule(), ...patch }).candidateIds, []);
  }
});

test('候选组合强制经过身份、预算、监督、供应商、授权与范围检查', () => {
  for (const corrupt of [
    t => { t.binding.sessionId = 'stale'; }, t => { t.budgets.task.requests.used = 100; },
    t => { t.authorization.currentGeneration = 3; }, t => { t.supervision.repeatedFailures = 2; },
    t => { t.provider.selection.clientId = 'unapproved'; }, t => { t.access.paths = ['private']; },
    t => { t.priority = undefined; }, t => { t.access.paths = ['src/../private']; },
  ]) {
    const source = task(); corrupt(source);
    const result = planScheduling(schedule([source]));
    assert.deepEqual(result.candidateIds, []);
    assert.ok(result.blocked.length === 1 || result.reasons.includes('invalid_input'));
  }
  const near = task(); near.budgets.root.requests.used = 70;
  assert.deepEqual(planScheduling(schedule([near])).prepareHandoffIds, ['task']);
});

test('依赖必须已完成，未知、重复身份或依赖环不派发', () => {
  const parent = task('parent'), child = task('child'); child.dependencies = ['parent'];
  assert.deepEqual(planScheduling(schedule([child, parent])).candidateIds, ['parent']);
  parent.status = 'completed';
  assert.deepEqual(planScheduling(schedule([child, parent])).candidateIds, ['child']);
  child.dependencies = ['missing'];
  assert.ok(planScheduling(schedule([child])).reasons.includes('dependency_missing'));
  child.dependencies = ['parent']; parent.dependencies = ['child'];
  assert.ok(planScheduling(schedule([child, parent])).reasons.includes('dependency_cycle'));
  assert.ok(planScheduling(schedule([task(), task()])).reasons.includes('dependency_graph_invalid'));
});

test('范围锁按路径边界/工作区判冲突，只读共享，同批候选也参与锁', () => {
  const a = task('a'), b = task('b');
  a.access.paths = ['src/shared']; b.access.paths = ['src/shared/nested'];
  assert.equal(planScheduling(schedule([a, b])).candidateIds.length, 1);
  a.access.mode = 'read'; b.access.mode = 'read';
  assert.equal(planScheduling(schedule([a, b])).candidateIds.length, 2);
  b.access.mode = 'write'; b.access.paths = ['src/shared-other'];
  assert.equal(planScheduling(schedule([a, b])).candidateIds.length, 2);
  b.access.paths = ['src/shared']; b.access.workspaceId = 'isolated';
  b.authorization.grant.scopes[0].workspaceId = 'isolated';
  assert.equal(planScheduling(schedule([a, b])).candidateIds.length, 2);
});

test('活动执行者必须核清，持有的锁和并发槽不会因候选状态消失', () => {
  const active = task('active'), next = task('next');
  active.status = 'running'; active.access.paths = ['src'];
  const source = schedule([active, next]); source.running = [{ ...active, executorReconciled: true }];
  assert.ok(planScheduling(source).blocked[0].reasons.includes('scope_locked'));
  source.running[0].executorReconciled = false;
  assert.ok(planScheduling(source).reasons.includes('active_executor_unverified'));
  source.running[0].executorReconciled = true; source.running[0].binding.agentId = 'stale';
  assert.deepEqual(planScheduling(source).candidateIds, []);
});

test('已知运行任务和权威活动记录必须双向对应，不能漏锁或漏并发槽', () => {
  const active = task('active'), next = task('next');
  active.status = 'running'; active.access.paths = ['src'];
  const missing = schedule([active, next]);
  assert.ok(planScheduling(missing).reasons.includes('active_task_snapshot_mismatch'));
  assert.deepEqual(planScheduling(missing).candidateIds, []);
  const authority = { ...structuredClone(active), executorReconciled: true };
  const orphan = { ...schedule([next]), running: [authority] };
  assert.deepEqual(planScheduling(orphan).candidateIds, []);
  const matched = { ...schedule([active, next]), running: [authority] };
  assert.ok(planScheduling(matched).blocked[0].reasons.includes('scope_locked'));
  next.access.paths = ['src-other']; next.authorization.grant.scopes[0].path = 'src-other';
  matched.concurrency.global = 1;
  assert.ok(planScheduling(matched).blocked[0].reasons.includes('concurrency_limit'));
  for (const status of ['ready', 'pending', 'completed', 'paused', 'stopped']) {
    active.status = status;
    assert.ok(planScheduling(matched).reasons.includes('active_task_snapshot_mismatch'));
  }
});

test('活动图和权威快照的身份、绑定和完整范围必须一致', () => {
  for (const corrupt of [
    record => { record.identity.rootTaskId = 'other'; record.binding.rootTaskId = 'other'; },
    record => { record.identity.agentId = 'other'; record.binding.agentId = 'other'; },
    record => { record.identity.sessionId = 'other'; record.binding.sessionId = 'other'; },
    record => { record.binding.sessionId = 'other'; },
    record => { record.access.paths = ['src/narrow']; },
    record => { record.access.paths = ['src', 'private']; },
    record => { record.access.workspaceId = 'other'; },
    record => { record.access.mode = 'read'; },
  ]) {
    const active = task('active'); active.status = 'running'; active.access.paths = ['src'];
    const record = { ...structuredClone(active), executorReconciled: true }; corrupt(record);
    const planned = planScheduling({ ...schedule([active, task('next')]), running: [record] });
    assert.deepEqual(planned.candidateIds, []);
    assert.ok(planned.reasons.includes('active_task_snapshot_mismatch'));
  }
});

test('所有输入数组拒绝稀疏项，不以 every/some 跳洞绕过校验', () => {
  const source = task(); source.access.paths = Array(1);
  assert.deepEqual(planScheduling(schedule([source])).candidateIds, []);
  for (const corrupt of [
    input => { input.tasks = [task(), ,]; },
    input => { input.running = Array(1); },
    input => { input.tasks[0].dependencies = Array(1); },
    input => { input.tasks[0].authorization.grant.scopes = [{ workspaceId: 'workspace', path: 'src' }, ,]; },
    input => { input.tasks[0].authorization.grant.actions = ['schedule:write', ,]; },
    input => { input.tasks[0].provider.allowlist = [{ role: 'worker', providerId: 'p', clientId: 'c' }, ,]; },
  ]) {
    const input = schedule(); corrupt(input);
    assert.deepEqual(planScheduling(input).candidateIds, []);
  }
  const invalidAction = grant(); invalidAction.actions = ['schedule:write', 1];
  assert.equal(evaluateAuthorization(invalidAction, request()).allowed, false);
});

test('数组索引 getter 不被执行，拒绝 accessor 项而非把它当成已核实数据', () => {
  let calls = 0;
  const accessorArray = () => Object.defineProperty([], '0', {
    configurable: true, get() { calls++; throw new Error('must not execute'); } });
  for (const corrupt of [
    input => { input.tasks = accessorArray(); }, input => { input.running = accessorArray(); },
    input => { input.tasks[0].dependencies = accessorArray(); },
    input => { input.tasks[0].access.paths = accessorArray(); },
    input => { input.tasks[0].authorization.grant.scopes = accessorArray(); },
    input => { input.tasks[0].authorization.grant.actions = accessorArray(); },
    input => { input.tasks[0].provider.allowlist = accessorArray(); },
  ]) {
    const input = schedule(); corrupt(input);
    assert.deepEqual(planScheduling(input).candidateIds, []);
  }
  assert.equal(calls, 0);
});

test('所有导出入口拒绝继承快照和 accessor，不执行 getter 或向调用方抛错', () => {
  let calls = 0;
  const withGetter = value => Object.defineProperty(value, 'unexpected', {
    enumerable: true, get() { calls++; throw new Error('must not execute'); } });
  const checks = [
    make => validateExecutionIdentity(make(identity()), identity()).allowed,
    make => evaluateBudgets(make(budgets())).allowed,
    make => evaluateAuthorization(make(grant()), request()).allowed,
    make => evaluateSupervision(make(supervision())).allowed,
    make => selectRoleProvider('worker', [make(provider().allowlist[0])], provider().selection).allowed,
    make => planScheduling(make(schedule())).candidateIds.length > 0,
    make => advanceHandoff(make(handoff()), handoffEvents(handoff())[0]).allowed,
  ];
  for (const check of checks) {
    assert.equal(check(value => Object.create(value)), false);
    assert.equal(check(withGetter), false);
    assert.equal(check(() => new Proxy({}, { getPrototypeOf() { throw new Error('untrusted'); } })), false);
  }
  assert.equal(calls, 0);
  for (const field of ['approvedBy', 'generation', 'actions', 'scopes', 'taskId', 'agentId', 'sessionId', 'rootTaskId']) {
    const source = grant();
    Object.defineProperty(source, field, { enumerable: true, get() { calls++; throw new Error('must not execute'); } });
    assert.equal(evaluateAuthorization(source, request()).allowed, false);
  }
  assert.equal(calls, 0);
});

test('非 JSON 数据、循环、非有限数值和显式 undefined 不被默认补齐', () => {
  for (const invalid of [undefined, NaN, Infinity, 1n, Symbol('unknown'), () => {}, new Date(), Object.create(null)]) {
    assert.equal(evaluateAuthorization(invalid, request()).allowed, false);
    assert.deepEqual(planScheduling(invalid).candidateIds, []);
  }
  const cyclic = schedule(); cyclic.loop = cyclic;
  assert.deepEqual(planScheduling(cyclic).candidateIds, []);
  const unknown = schedule(); unknown.tasks[0].budgets.task.cost.used = undefined;
  assert.ok(planScheduling(unknown).reasons.includes('invalid_input'));
});

test('完整交接严格依序核验，只有接管确认后允许归档旧会话', () => {
  let state = handoff(); const events = handoffEvents(state);
  for (let index = 0; index < events.length; index++) {
    const result = advanceHandoff(state, events[index]);
    assert.equal(result.allowed, true);
    assert.equal(result.executable, false);
    assert.equal(result.archiveOldSession, index === 3);
    assert.equal(result.state.phase, events[index].type);
    state = result.state;
  }
  assert.equal(advanceHandoff(state, events[3]).allowed, false);
});

test('交接不允许跳阶段、改任务、相同会话或倒退 epoch', () => {
  const state = handoff(), events = handoffEvents(state);
  assert.equal(advanceHandoff(state, events[2]).allowed, false);
  assert.equal(advanceHandoff(state, { ...events[0], taskId: 'other' }).allowed, false);
  for (const patch of [{ epoch: 4 }, { epoch: 3 }, { sessionId: 'old' }]) {
    assert.equal(advanceHandoff({ ...state, newExecutor: { ...state.newExecutor, ...patch } }, events[0]).allowed, false);
  }
  assert.equal(advanceHandoff(null, events[0]).allowed, false);
});

test('核验保留用户改动，lease 过期不等于执行者/后端已停', () => {
  let state = handoff(); const events = handoffEvents(state);
  assert.equal(advanceHandoff(state, { ...events[0], userChangesPreserved: false }).allowed, false);
  state = advanceHandoff(state, events[0]).state;
  assert.equal(advanceHandoff(state, { type: 'old_executor_stopped', taskId: 'task', leaseExpired: true }).allowed, false);
  assert.equal(advanceHandoff(state, { ...events[1], backendIdleConfirmed: false, leaseExpired: true }).allowed, false);
  assert.equal(advanceHandoff(state, { ...events[1], executor: state.newExecutor }).allowed, false);
  state = advanceHandoff(state, events[1]).state;
  for (const patch of [{ fencingEnforced: false }, { uniqueWriterConfirmed: false }, { workspaceVersion: 'changed' }]) {
    assert.equal(advanceHandoff(state, { ...events[2], ...patch }).allowed, false);
  }
});

test('单次续接失败进入不可重试停止态，不归档旧会话', () => {
  let state = handoff(); const events = handoffEvents(state);
  for (const event of events.slice(0, 3)) state = advanceHandoff(state, event).state;
  const failed = advanceHandoff(state, { type: 'continuation_failed', taskId: 'task' });
  assert.equal(failed.state.phase, 'stopped');
  assert.equal(failed.state.continuationFailures, 1);
  assert.equal(failed.archiveOldSession, false);
  assert.equal(advanceHandoff(failed.state, events[3]).allowed, false);
  assert.equal(advanceHandoff({ ...state, continuationFailures: 1 }, events[3]).state.phase, 'stopped');
  const rejected = advanceHandoff(state, { ...events[3], accepted: false });
  assert.equal(rejected.state.phase, 'stopped');
  assert.equal(advanceHandoff(rejected.state, events[3]).archiveOldSession, false);
});

test('持久化快照缺少前置证据不能直接宣称转权或接管完成', () => {
  const initial = handoff(), events = handoffEvents(initial);
  for (const phase of ['workspace_checked', 'old_executor_stopped', 'ownership_transferred', 'accepted']) {
    assert.equal(advanceHandoff({ ...initial, phase }, events[3]).allowed, false);
  }
  assert.equal(advanceHandoff(initial, { type: 'continuation_failed', taskId: 'other' }).state.phase, 'prepare');
});

test('五次连续离线交接含一次快照中断，恢复后仍先核清旧执行者', () => {
  let oldExecutor = handoff().oldExecutor;
  for (let cycle = 0; cycle < 5; cycle++) {
    let state = { ...handoff(), oldExecutor, newExecutor: {
      agentId: 'agent', sessionId: `continuation-${cycle}`, epoch: oldExecutor.epoch + 1 } };
    const events = handoffEvents(state);
    state = advanceHandoff(state, events[0]).state;
    if (cycle === 2) {
      state = JSON.parse(JSON.stringify(state));
      const uncertain = advanceHandoff(state, { type: 'old_executor_stopped', taskId: 'task', leaseExpired: true });
      assert.equal(uncertain.allowed, false);
      assert.equal(uncertain.state.phase, 'workspace_checked');
      assert.equal(uncertain.archiveOldSession, false);
    }
    for (const event of events.slice(1)) {
      const next = advanceHandoff(state, event);
      assert.equal(next.allowed, true);
      state = next.state;
    }
    assert.equal(state.phase, 'accepted');
    oldExecutor = state.newExecutor;
  }
});

test('决策不修改输入，返回对象修改不污染后续调用', () => {
  const input = schedule(); const before = JSON.stringify(input);
  const planned = planScheduling(input); planned.candidateIds.push('injected');
  assert.equal(JSON.stringify(input), before);
  assert.deepEqual(planScheduling(input).candidateIds, ['task']);
  const state = handoff(), event = handoffEvents(state)[0], previous = JSON.stringify({ state, event });
  const advanced = advanceHandoff(state, event); advanced.state.oldExecutor.epoch = 999;
  assert.equal(JSON.stringify({ state, event }), previous);
});
