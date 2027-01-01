// 离线策略，不访问 IO/时钟，不请求模型，不授予权限，不产生可直接执行的命令。
// 所有证据均须由宿主从权威存储取得；候选被原子领取前必须重新核验并保留预算。
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const text = value => typeof value === 'string' && value.trim().length > 0;
const count = value => Number.isSafeInteger(value) && value >= 0;
// 只接收 JSON 式快照；先检查描述符，不能为了判断权限而执行输入 getter。
// 不信任自定义原型/访问器/循环/非有限数值，异常（含代理对象陷阱）也只返回拒绝。
function dataInput(value) {
  const ancestors = new Set();
  function check(item) {
    if (item === null || typeof item === 'string' || typeof item === 'boolean') return true;
    if (typeof item === 'number') return Number.isFinite(item);
    if (typeof item !== 'object' || ancestors.has(item)) return false;
    const array = Array.isArray(item), prototype = Object.getPrototypeOf(item);
    if (prototype !== (array ? Array.prototype : Object.prototype)) return false;
    ancestors.add(item);
    const keys = Reflect.ownKeys(item);
    if (array && keys.length !== item.length + 1) return false;
    for (const key of keys) {
      if (array && key === 'length') continue;
      const descriptor = Object.getOwnPropertyDescriptor(item, key);
      if (typeof key !== 'string' || !descriptor || !descriptor.enumerable ||
          !Object.hasOwn(descriptor, 'value') || !check(descriptor.value)) return false;
      if (array && (!/^(0|[1-9]\d*)$/.test(key) || Number(key) >= item.length)) return false;
    }
    ancestors.delete(item);
    return true;
  }
  try { return check(value); } catch { return false; }
}
const ownFields = (value, fields) => object(value) && fields.every(field => Object.hasOwn(value, field));
// every/some 会跳过数组空洞；输入数组必须逐项为自有数据属性，不执行索引 getter。
const denseArray = (value, validate) => {
  if (!Array.isArray(value)) return false;
  for (let index = 0; index < value.length; index++) {
    const item = Object.getOwnPropertyDescriptor(value, String(index));
    if (!item || !Object.hasOwn(item, 'value') || !validate(item.value)) return false;
  }
  return true;
};
const result = reasons => ({ allowed: reasons.length === 0, reasons });
const IDS = ['rootTaskId', 'taskId', 'agentId', 'sessionId'];
const LEVELS = ['global', 'root', 'task'];
export const BUDGET_METRICS = Object.freeze(['requests', 'assistantTurns', 'inputTokens', 'cost']);

// 身份使用独立字段/命名空间，字符串相等不表示同一种身份；禁止用会话 ID 代替任务 ID。
export function validateExecutionIdentity(identity, binding) {
  if (!dataInput(identity) || !dataInput(binding)) return result(['invalid_input']);
  const reasons = [];
  for (const key of IDS) {
    if (!ownFields(identity, [key]) || !ownFields(binding, [key]) ||
        !text(identity[key]) || !text(binding[key])) reasons.push(`identity_missing:${key}`);
    else if (identity[key] !== binding[key]) reasons.push(`identity_mismatch:${key}`);
  }
  return result(reasons);
}

/** 每级必须包含四项 { limit, used, source, unit } 及 warning:boolean。
 * requests：每次已派发请求（包括失败），不是成功数；assistantTurns：助手回合，不是工具数；
 * inputTokens：供应商输入 token，不用字符数冒充；cost：同币种费用。
 * source=measured/estimated 保留来源，unknown/缺失不能补零。估算不是线上实测。
 */
export function evaluateBudgets(budgets) {
  if (!dataInput(budgets)) return { ...result(['invalid_input']), prepareHandoff: false,
    oldSessionMayRequest: false, observations: [] };
  const reasons = [], observations = [];
  let prepareHandoff = false;
  for (const level of LEVELS) {
    const budget = budgets?.[level];
    if (!object(budget)) { reasons.push(`budget_missing:${level}`); continue; }
    if (typeof budget.warning !== 'boolean') reasons.push(`budget_warning_unknown:${level}`);
    if (budget.warning === true) prepareHandoff = true;
    for (const metric of BUDGET_METRICS) {
      const entry = budget[metric];
      if (!object(entry) || !['measured', 'estimated'].includes(entry.source) || entry.used == null) {
        reasons.push(`budget_unknown:${level}:${metric}`);
        observations.push({ level, metric, used: null, ratio: null, source: 'unknown' });
        continue;
      }
      const integral = metric !== 'cost';
      const valid = Number.isFinite(entry.limit) && entry.limit > 0 &&
        Number.isFinite(entry.used) && entry.used >= 0 &&
        (!integral || (count(entry.limit) && count(entry.used))) && text(entry.unit) &&
        (metric === 'cost' || entry.unit === metric);
      if (!valid) { reasons.push(`budget_invalid:${level}:${metric}`); continue; }
      const ratio = entry.used / entry.limit;
      observations.push({ level, metric, used: entry.used, limit: entry.limit, ratio,
        source: entry.source, unit: entry.unit });
      if (ratio >= 0.7) prepareHandoff = true;
      if (ratio >= 1) reasons.push(`budget_exhausted:${level}:${metric}`);
    }
  }
  const currencies = observations.filter(item => item.metric === 'cost' && item.unit).map(item => item.unit);
  if (new Set(currencies).size > 1) reasons.push('budget_cost_unit_mismatch');
  return { ...result(reasons), prepareHandoff, oldSessionMayRequest: reasons.length === 0, observations };
}

const path = value => text(value) && !value.startsWith('/') && !value.includes('\\') &&
  value.split('/').every(part => part !== '' && part !== '.' && part !== '..');
const contains = (parent, child) => parent === child || child.startsWith(`${parent}/`);
const validScope = scope => object(scope) && text(scope.workspaceId) && path(scope.path);

/** grant: { ...四身份, generation, revoked:false, approvedBy:'user', actions, scopes }。
 * request: { ...四身份, currentGeneration, action, scope:{workspaceId,path} }。
 * 不处理审批，不接受代理代批；撤权代次必须与权威 currentGeneration 精确相等。
 */
export function evaluateAuthorization(grant, request) {
  if (!dataInput(grant) || !dataInput(request)) return result(['invalid_input']);
  const reasons = [...validateExecutionIdentity(grant, request).reasons];
  if (!ownFields(grant, ['approvedBy', 'generation', 'revoked', 'actions', 'scopes']) ||
      !ownFields(request, ['currentGeneration', 'action', 'scope'])) reasons.push('authorization_fields_missing');
  if (grant?.approvedBy !== 'user' || grant?.revoked !== false) reasons.push('user_authorization_required');
  if (!count(grant?.generation) || !count(request?.currentGeneration) ||
      grant.generation !== request.currentGeneration) reasons.push('authorization_generation_mismatch');
  if (!text(request?.action) || !denseArray(grant?.actions, text) ||
      !grant.actions.includes(request.action)) reasons.push('action_not_authorized');
  if (!validScope(request?.scope) || !denseArray(grant?.scopes, validScope) ||
      !grant.scopes.some(scope => scope.workspaceId === request.scope.workspaceId &&
        contains(scope.path, request.scope.path))) reasons.push('scope_not_authorized');
  return result(reasons);
}

// 不设无限重试默认值；达到任一有限上限就停，未知计数也停。
export function evaluateSupervision(snapshot) {
  if (!dataInput(snapshot)) return result(['invalid_input']);
  const reasons = [];
  for (const [used, limit] of [['repeatedFailures', 'maxRepeatedFailures'], ['stagnantChecks', 'maxStagnantChecks']]) {
    if (!count(snapshot?.[used]) || !count(snapshot?.[limit]) || snapshot[limit] === 0) {
      reasons.push(`supervision_unknown:${used}`);
    } else if (snapshot[used] >= snapshot[limit]) reasons.push(`supervision_limit:${used}`);
  }
  return result(reasons);
}

// allowlist 是宿主提供的显式用户配置；这里不枚举供应商、不读取配置、不替用户选择默认值。
export function selectRoleProvider(role, allowlist, selection) {
  if (!dataInput(role) || !dataInput(allowlist) || !dataInput(selection)) return {
    ...result(['invalid_input']), selection: null, grantsApproval: false };
  const validEntry = entry => object(entry) && text(entry.role) && text(entry.providerId) && text(entry.clientId);
  const allowed = text(role) && denseArray(allowlist, validEntry) &&
    text(selection?.providerId) && text(selection?.clientId) && allowlist.some(entry =>
      entry.role === role && entry.providerId === selection.providerId && entry.clientId === selection.clientId);
  return { ...result(allowed ? [] : ['provider_not_allowlisted']),
    selection: allowed ? { role, providerId: selection.providerId, clientId: selection.clientId } : null,
    grantsApproval: false };
}

function validAccess(access) {
  return object(access) && ['read', 'write'].includes(access.mode) && text(access.workspaceId) &&
    denseArray(access.paths, path) && access.paths.length > 0 && new Set(access.paths).size === access.paths.length;
}
const sameAccess = (left, right) => validAccess(left) && validAccess(right) &&
  left.mode === right.mode && left.workspaceId === right.workspaceId &&
  left.paths.length === right.paths.length && left.paths.every(scopePath => right.paths.includes(scopePath));
function conflicts(left, right) {
  return left.workspaceId === right.workspaceId && (left.mode === 'write' || right.mode === 'write') &&
    left.paths.some(a => right.paths.some(b => contains(a, b) || contains(b, a)));
}
function controlsReasons(controls) {
  const reasons = [];
  if (controls?.stopRequested !== false) reasons.push('stop_requested_or_unknown');
  if (controls?.pendingApprovals !== 0) reasons.push('approval_pending_or_unknown');
  if (controls?.oldExecutorsReconciled !== true) reasons.push('old_executor_unreconciled');
  return reasons;
}

/** 仅生成候选，不领取、扣费或改变任务。tasks 是完整依赖图（含 completed 记录）。
 * 每个 ready 任务：identity,binding,priority,dependencies,access,budgets,authorization,
 * supervision,provider。tasks 中 running 与权威 running 记录必须双向一一对应，
 * 身份/绑定/完整范围均一致；暂停/失联的锁不可省略。
 * concurrency: { global, root } 是有限正整数；同批候选也占用拟议槽与范围锁。
 */
export function planScheduling(input) {
  if (!dataInput(input)) return { candidateIds: [], blocked: [], reasons: ['invalid_input'],
    prepareHandoffIds: [], executable: false, requiresAtomicRevalidation: true };
  const reasons = controlsReasons(input?.controls);
  const tasks = input?.tasks, running = input?.running, concurrency = input?.concurrency;
  if (!denseArray(tasks, object) || !denseArray(running, object)) reasons.push('schedule_snapshot_unknown');
  if (!count(concurrency?.global) || !concurrency.global || !count(concurrency?.root) || !concurrency.root) {
    reasons.push('concurrency_unknown');
  }
  const blocked = [], candidateIds = [], prepareHandoffIds = [];
  const response = () => ({ candidateIds, blocked, reasons, prepareHandoffIds, executable: false,
    requiresAtomicRevalidation: true });
  if (reasons.length) return response();
  const byId = new Map();
  for (const task of tasks) {
    const id = task?.identity?.taskId;
    if (!text(id) || byId.has(id) || !['ready', 'pending', 'running', 'completed', 'failed', 'paused', 'stopped'].includes(task.status) ||
        !denseArray(task.dependencies, text)) reasons.push('dependency_graph_invalid');
    else byId.set(id, task);
  }
  const visiting = new Set(), visited = new Set();
  function visit(id) {
    if (visiting.has(id)) { reasons.push('dependency_cycle'); return; }
    if (visited.has(id)) return;
    visiting.add(id);
    for (const dependency of byId.get(id).dependencies) {
      if (!byId.has(dependency)) reasons.push('dependency_missing');
      else visit(dependency);
    }
    visiting.delete(id); visited.add(id);
  }
  for (const id of byId.keys()) visit(id);
  const activeIds = new Set();
  for (const active of running) {
    if (!validateExecutionIdentity(active?.identity, active?.binding).allowed || !validAccess(active?.access) ||
        active?.executorReconciled !== true || activeIds.has(active?.identity?.taskId)) reasons.push('active_executor_unverified');
    const task = byId.get(active?.identity?.taskId);
    if (!task || task.status !== 'running' ||
        !validateExecutionIdentity(task.identity, task.binding).allowed ||
        !validateExecutionIdentity(task.identity, active.identity).allowed ||
        !validateExecutionIdentity(task.binding, active.binding).allowed || !sameAccess(task.access, active.access)) {
      reasons.push('active_task_snapshot_mismatch');
    }
    activeIds.add(active?.identity?.taskId);
  }
  for (const task of byId.values()) {
    if (task.status === 'running' && !activeIds.has(task.identity.taskId)) reasons.push('active_task_snapshot_mismatch');
  }
  if (reasons.length) return response();
  const reservations = [...running];
  const ready = tasks.filter(task => task.status === 'ready');
  ready.sort((a, b) => (Number.isFinite(b.priority) ? b.priority : 0) - (Number.isFinite(a.priority) ? a.priority : 0) ||
    a.identity.taskId.localeCompare(b.identity.taskId));
  for (const task of ready) {
    const taskId = task.identity.taskId;
    const denied = [...validateExecutionIdentity(task.identity, task.binding).reasons];
    if (!Number.isSafeInteger(task.priority)) denied.push('priority_unknown');
    if (activeIds.has(taskId)) denied.push('task_already_active');
    if (task.dependencies.some(id => byId.get(id).status !== 'completed')) denied.push('dependency_not_completed');
    const budget = evaluateBudgets(task.budgets);
    denied.push(...budget.reasons);
    if (budget.prepareHandoff) prepareHandoffIds.push(taskId);
    denied.push(...evaluateSupervision(task.supervision).reasons);
    denied.push(...selectRoleProvider(task.provider?.role, task.provider?.allowlist, task.provider?.selection).reasons);
    if (!validAccess(task.access)) denied.push('access_unknown');
    else {
      for (const scopePath of task.access.paths) {
        denied.push(...evaluateAuthorization(task.authorization?.grant, { ...task.identity,
          currentGeneration: task.authorization?.currentGeneration, action: `schedule:${task.access.mode}`,
          scope: { workspaceId: task.access.workspaceId, path: scopePath } }).reasons);
      }
      if (reservations.some(active => conflicts(task.access, active.access))) denied.push('scope_locked');
    }
    if (reservations.length >= concurrency.global || reservations.filter(active =>
      active.identity.rootTaskId === task.identity.rootTaskId).length >= concurrency.root) denied.push('concurrency_limit');
    if (denied.length) blocked.push({ taskId, reasons: [...new Set(denied)] });
    else { candidateIds.push(taskId); reservations.push(task); }
  }
  return response();
}

const HANDOFF_PHASES = ['prepare', 'workspace_checked', 'old_executor_stopped', 'ownership_transferred', 'accepted'];
const validExecutor = executor => object(executor) && text(executor.agentId) && text(executor.sessionId) && count(executor.epoch);
const sameExecutor = (a, b) => validExecutor(a) && validExecutor(b) &&
  a.agentId === b.agentId && a.sessionId === b.sessionId && a.epoch === b.epoch;

/** state 由宿主持久化，必须包含 taskId, oldExecutor,newExecutor,phase,continuationFailures:0。
 * 初始 prepare 也不自动请求新会话；每次事件只前进一步。accepted 才允许归档旧会话。
 * workspaceVersion 必须贯穿核验/转权/接管；停止证据不可用 leaseExpired 替代。
 */
export function advanceHandoff(state, event) {
  if (!dataInput(state) || !dataInput(event)) return { ...result(['invalid_input']), state: null,
    executable: false, archiveOldSession: false };
  const reasons = [];
  const phaseIndex = HANDOFF_PHASES.indexOf(state?.phase);
  const valid = object(state) && text(state.taskId) && validExecutor(state.oldExecutor) &&
    validExecutor(state.newExecutor) && state.newExecutor.epoch > state.oldExecutor.epoch &&
    state.newExecutor.sessionId !== state.oldExecutor.sessionId && count(state.continuationFailures) &&
    (phaseIndex >= 0 || state.phase === 'stopped') &&
    (phaseIndex < 1 || text(state.workspaceVersion)) &&
    (phaseIndex < 2 || text(state.stopEvidenceId)) &&
    (phaseIndex < 3 || state.ownershipTransferConfirmed === true) &&
    (phaseIndex < 4 || state.acceptanceConfirmed === true);
  const snapshot = valid ? { ...state, oldExecutor: { ...state.oldExecutor }, newExecutor: { ...state.newExecutor } } : null;
  const finish = (allowed = false) => ({ allowed, reasons, state: snapshot, executable: false,
    archiveOldSession: allowed && snapshot?.phase === 'accepted' });
  if (!valid) { reasons.push('handoff_invalid'); return finish(); }
  if (state.phase === 'stopped' || state.continuationFailures > 0) {
    snapshot.phase = 'stopped'; reasons.push('continuation_stopped'); return finish();
  }
  if (!object(event) || event.taskId !== state.taskId) { reasons.push('handoff_event_mismatch'); return finish(); }
  if (state.phase === 'accepted') { reasons.push('handoff_terminal'); return finish(); }
  if (event.type === 'continuation_failed' ||
      (state.phase === 'ownership_transferred' && event.type === 'accepted' && event.accepted === false)) {
    snapshot.phase = 'stopped'; snapshot.continuationFailures = 1;
    reasons.push('continuation_failed_no_retry'); return finish();
  }
  const expected = HANDOFF_PHASES[HANDOFF_PHASES.indexOf(state.phase) + 1];
  if (!expected || event.type !== expected) { reasons.push('handoff_phase_order'); return finish(); }
  if (expected === 'workspace_checked') {
    if (event.checked !== true || event.userChangesPreserved !== true || !text(event.workspaceVersion)) reasons.push('workspace_unverified');
    else snapshot.workspaceVersion = event.workspaceVersion;
  } else if (expected === 'old_executor_stopped') {
    if (event.stopConfirmed !== true || event.backendIdleConfirmed !== true ||
        !sameExecutor(event.executor, state.oldExecutor) || !text(event.evidenceId)) reasons.push('old_executor_stop_unverified');
    else snapshot.stopEvidenceId = event.evidenceId;
  } else if (expected === 'ownership_transferred') {
    if (!text(state.workspaceVersion) || !text(state.stopEvidenceId) || event.workspaceVersion !== state.workspaceVersion ||
        event.uniqueWriterConfirmed !== true || event.fencingEnforced !== true ||
        !sameExecutor(event.from, state.oldExecutor) || !sameExecutor(event.to, state.newExecutor)) reasons.push('ownership_transfer_unverified');
    else snapshot.ownershipTransferConfirmed = true;
  } else if (expected === 'accepted') {
    if (event.workspaceVersion !== state.workspaceVersion || event.accepted !== true ||
        !sameExecutor(event.executor, state.newExecutor)) reasons.push('handoff_acceptance_unverified');
    else snapshot.acceptanceConfirmed = true;
  }
  if (!reasons.length) snapshot.phase = expected;
  return finish(reasons.length === 0);
}
