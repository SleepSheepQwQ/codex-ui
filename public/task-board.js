// 纯离线任务板。store 必须提供同步、持久化的 snapshot/transact CAS；本模块
// 不增强底层的并发范围（网页插件存储仍不支持跨标签/跨实例原子领取）。
// 此对象是可信宿主接口，不应原样交给工人：宿主必须绑定 agentId/sessionId，
// 并把 publish/review/pause/resume/reconcile 限于规划者、独立验收者或用户。
export const TASK_BOARD_LIMITS = Object.freeze({
  maxBytes: 60 * 1024,
  maxTasks: 48,
  maxAudit: 128,
  maxReportsPerTask: 16,
  maxEvidencePerTask: 16,
  maxReviewRejections: 3,
  maxDepth: 3,
});

export class TaskBoardError extends Error {
  constructor(code, message, cause) {
    super(message, cause === undefined ? undefined : { cause });
    this.name = 'TaskBoardError';
    this.code = code;
  }
}

const own = (value, key) => Object.hasOwn(value, key);
const plain = value => value !== null && typeof value === 'object'
  && (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null);
const fail = (code, message, cause) => { throw new TaskBoardError(code, message, cause); };
const forbidden = new Set(['__proto__', 'prototype', 'constructor']);
const controls = /[\u0000-\u001f\u007f-\u009f]/u;
const statuses = new Set(['ready', 'claimed', 'pending_review', 'archived', 'paused', 'needs_reconcile', 'rework_exhausted']);
const actions = new Set(['publish', 'claim', 'report', 'submit', 'review', 'pause', 'resume', 'reconcile']);
const utf8Bytes = value => new TextEncoder().encode(JSON.stringify(value)).byteLength;

// 不调用 getter/toJSON，不接受有损 JSON、原型污染键、Symbol 或隐藏属性。
function json(value, depth = 0, budget = { nodes: 0 }, parents = new Set()) {
  if (++budget.nodes > 8500 || depth > 20) fail('LIMIT_EXCEEDED', 'JSON 深度或节点数超过上限');
  if (value === null || typeof value === 'boolean') return value;
  if (typeof value === 'string') {
    if (value.length > TASK_BOARD_LIMITS.maxBytes) fail('LIMIT_EXCEEDED', '字符串超过任务板上限');
    return value;
  }
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value !== 'object' || (!Array.isArray(value) && !plain(value)) || parents.has(value)) {
    fail('INVALID_INPUT', '仅支持无损、无循环引用的 JSON');
  }
  parents.add(value);
  const array = Array.isArray(value);
  if (array && value.length > 8500) fail('LIMIT_EXCEEDED', '数组超过上限');
  const keys = Reflect.ownKeys(value).filter(key => !(array && key === 'length'));
  if (array && keys.length !== value.length) fail('INVALID_INPUT', '数组不能稀疏或带额外属性');
  const result = array ? [] : {};
  for (let i = 0; i < keys.length; i++) {
    const key = keys[i];
    if (typeof key !== 'string' || (array && key !== String(i))
      || key.split(/[.\/\[\]\\'"]+/u).some(part => forbidden.has(part))) {
      fail('INVALID_INPUT', '不支持危险键或非 JSON 键');
    }
    const descriptor = Object.getOwnPropertyDescriptor(value, key);
    if (!descriptor || !own(descriptor, 'value') || !descriptor.enumerable) {
      fail('INVALID_INPUT', '不能包含访问器或隐藏属性');
    }
    result[key] = json(descriptor.value, depth + 1, budget, parents);
  }
  parents.delete(value);
  return result;
}

function shape(value, allowed, required = allowed) {
  if (!plain(value) || Object.keys(value).some(key => !allowed.includes(key))
    || required.some(key => !own(value, key))) fail('INVALID_INPUT', '字段缺失或包含未授权字段');
  return value;
}
function text(value, max = 1024, empty = false) {
  if (typeof value !== 'string' || value.length > max || (!empty && !value.trim()) || value.includes('\0')) {
    fail('INVALID_INPUT', '文字为空、类型错误或超过上限');
  }
  return value;
}
function id(value) {
  text(value, 128);
  if (value.trim() !== value || controls.test(value)
    || value.split(/[.\/\[\]\\'"]+/u).some(part => forbidden.has(part))) {
    fail('INVALID_INPUT', '身份必须是无控制字符和危险路径的标识');
  }
  return value;
}
function integer(value, min = 0, max = Number.MAX_SAFE_INTEGER) {
  if (!Number.isSafeInteger(value) || value < min || value > max) fail('INVALID_INPUT', '整数不在允许范围内');
  return value;
}
function strings(values, maxCount, validate = value => text(value)) {
  if (!Array.isArray(values) || values.length > maxCount) fail('INVALID_INPUT', '数组类型错误或超过数量上限');
  values.forEach(validate);
  return values;
}
function checks(value, count) {
  if (!Array.isArray(value) || value.length !== count || value.some(item => typeof item !== 'boolean')) {
    fail('INVALID_INPUT', '验收检查必须与原始清单逐项对应');
  }
}
const taskKeys = ['id', 'title', 'requirements', 'acceptance', 'parentId', 'depth', 'dependencies', 'priority',
  'allowThirdLevelReason', 'status', 'claim', 'contributors', 'progress', 'acceptanceChecks', 'reports',
  'evidence', 'reviewRejections', 'review', 'createdSequence', 'updatedSequence', 'reconcileReason'];
const emptyBoard = () => ({ version: 1, rootId: null, tokenSequence: 0, eventSequence: 0, tasks: [], audit: [] });
const find = (board, taskId) => board.tasks.find(task => task.id === taskId);
function contributedToTree(board, taskId, agentId) {
  const tree = new Set([taskId]);
  let previousSize;
  do {
    previousSize = tree.size;
    for (const task of board.tasks) if (tree.has(task.parentId)) tree.add(task.id);
  } while (tree.size !== previousSize);
  return board.tasks.some(task => tree.has(task.id) && task.contributors.includes(agentId));
}

function graph(board) {
  const roots = board.tasks.filter(task => task.parentId === null);
  if ((board.tasks.length === 0 && board.rootId !== null) || (board.tasks.length > 0
    && (roots.length !== 1 || roots[0].id !== board.rootId))) fail('INVALID_GRAPH', '任务板必须有且仅有一个根任务');
  const visiting = new Set();
  const visited = new Set();
  function visit(task) {
    if (visiting.has(task.id)) fail('DEPENDENCY_CYCLE', '子任务与依赖构成循环');
    if (visited.has(task.id)) return;
    visiting.add(task.id);
    // 父任务完成依赖子任务完成，因此把子任务边也纳入环检查。
    const children = board.tasks.filter(child => child.parentId === task.id);
    for (const next of [...children, ...task.dependencies.map(dep => find(board, dep))]) visit(next);
    visiting.delete(task.id);
    visited.add(task.id);
  }
  for (const task of board.tasks) {
    if (task.parentId !== null) {
      const parent = find(board, task.parentId);
      if (!parent || task.depth !== parent.depth + 1) fail('INVALID_GRAPH', '父任务不存在或深度错误');
    } else if (task.depth !== 0) fail('INVALID_GRAPH', '根任务深度必须为零');
    if (task.depth > 2 && !task.allowThirdLevelReason?.trim()) fail('INVALID_GRAPH', '第三次拆解必须说明理由');
    if (new Set(task.dependencies).size !== task.dependencies.length
      || task.dependencies.some(dep => dep === task.id || !find(board, dep))) {
      fail('INVALID_GRAPH', '依赖重复、指向自身或不存在');
    }
  }
  board.tasks.forEach(visit);
}

function validateBoard(board) {
  shape(board, ['version', 'rootId', 'tokenSequence', 'eventSequence', 'tasks', 'audit']);
  if (board.version !== 1) fail('UNSUPPORTED_VERSION', '不支持此任务板版本，原值已保留');
  if (board.rootId !== null) id(board.rootId);
  integer(board.tokenSequence); integer(board.eventSequence);
  if (!Array.isArray(board.tasks) || board.tasks.length > TASK_BOARD_LIMITS.maxTasks
    || !Array.isArray(board.audit) || board.audit.length > TASK_BOARD_LIMITS.maxAudit) {
    fail('LIMIT_EXCEEDED', '任务或审计数量超过上限');
  }
  const ids = new Set();
  const tokens = new Set();
  for (const task of board.tasks) {
    shape(task, taskKeys);
    id(task.id);
    if (ids.has(task.id)) fail('INVALID_GRAPH', '任务 ID 重复');
    ids.add(task.id);
    text(task.title, 256); text(task.requirements, 4096);
    strings(task.acceptance, 32);
    if (!task.acceptance.length) fail('INVALID_INPUT', '验收清单不能为空');
    if (task.parentId !== null) id(task.parentId);
    integer(task.depth, 0, TASK_BOARD_LIMITS.maxDepth);
    strings(task.dependencies, TASK_BOARD_LIMITS.maxTasks, id);
    integer(task.priority, -1000, 1000);
    if (task.allowThirdLevelReason !== null) text(task.allowThirdLevelReason);
    if (!statuses.has(task.status)) fail('INVALID_INPUT', '未知任务状态');
    strings(task.contributors, TASK_BOARD_LIMITS.maxAudit, id);
    if (new Set(task.contributors).size !== task.contributors.length) fail('INVALID_INPUT', '贡献者不能重复');
    if (task.claim !== null) {
      shape(task.claim, ['agentId', 'sessionId', 'token']);
      id(task.claim.agentId); id(task.claim.sessionId); integer(task.claim.token, 1, board.tokenSequence);
      if (tokens.has(task.claim.token) || !task.contributors.includes(task.claim.agentId)) fail('INVALID_INPUT', '领取身份或序号损坏');
      tokens.add(task.claim.token);
    }
    if ((task.status === 'claimed' || task.status === 'pending_review') !== (task.claim !== null)) {
      fail('INVALID_INPUT', '领取状态与写入权不一致');
    }
    if (typeof task.progress !== 'number' || !Number.isFinite(task.progress) || task.progress < 0 || task.progress > 100) {
      fail('INVALID_INPUT', '进度应为零到一百');
    }
    checks(task.acceptanceChecks, task.acceptance.length);
    strings(task.evidence, TASK_BOARD_LIMITS.maxEvidencePerTask, value => text(value, 2048));
    if (!Array.isArray(task.reports) || task.reports.length > TASK_BOARD_LIMITS.maxReportsPerTask) fail('LIMIT_EXCEEDED', '任务汇报超过上限');
    for (const report of task.reports) {
      shape(report, ['sequence', 'agentId', 'progress', 'note', 'evidence', 'acceptanceChecks']);
      integer(report.sequence, 1, board.eventSequence); id(report.agentId);
      if (!task.contributors.includes(report.agentId)) fail('INVALID_INPUT', '汇报人未参与任务');
      if (typeof report.progress !== 'number' || report.progress < 0 || report.progress > 100) fail('INVALID_INPUT', '汇报进度损坏');
      text(report.note, 1024, true);
      strings(report.evidence, TASK_BOARD_LIMITS.maxEvidencePerTask, value => text(value, 2048));
      checks(report.acceptanceChecks, task.acceptance.length);
    }
    integer(task.reviewRejections, 0, TASK_BOARD_LIMITS.maxReviewRejections);
    if (task.review !== null) {
      shape(task.review, ['accepted', 'note', 'reviewerId']);
      if (typeof task.review.accepted !== 'boolean') fail('INVALID_INPUT', '验收结果类型错误');
      text(task.review.note); id(task.review.reviewerId);
      if (task.contributors.includes(task.review.reviewerId)) fail('SELF_REVIEW', '参与工人不能自行验收');
    }
    if (task.status === 'archived' && task.review?.accepted !== true) fail('INVALID_INPUT', '归档必须已有独立验收');
    if (task.status === 'rework_exhausted' && task.reviewRejections !== TASK_BOARD_LIMITS.maxReviewRejections) fail('INVALID_INPUT', '返工次数损坏');
    integer(task.createdSequence, 1, board.eventSequence); integer(task.updatedSequence, task.createdSequence, board.eventSequence);
    if (task.reconcileReason !== null) text(task.reconcileReason);
  }
  if (board.audit.length !== board.eventSequence) fail('INVALID_INPUT', '审计序列不连续');
  board.audit.forEach((entry, index) => {
    shape(entry, ['sequence', 'action', 'taskId', 'actorId', 'note']);
    if (entry.sequence !== index + 1 || !actions.has(entry.action) || !ids.has(entry.taskId)) fail('INVALID_INPUT', '审计记录损坏');
    if (entry.actorId !== null) id(entry.actorId);
    text(entry.note, 1024, true);
  });
  graph(board);
  for (const task of board.tasks.filter(item => item.status === 'archived')) {
    if (contributedToTree(board, task.id, task.review.reviewerId)) fail('SELF_REVIEW', '子树贡献者不能验收自己的集成成果');
    if (board.tasks.some(child => child.parentId === task.id && child.status !== 'archived')
      || task.dependencies.some(dep => find(board, dep).status !== 'archived')) fail('INVALID_GRAPH', '归档任务存在未完成的子任务或依赖');
  }
  if (utf8Bytes(board) > TASK_BOARD_LIMITS.maxBytes) fail('LIMIT_EXCEEDED', '任务板超过 60 KiB 上限，请导出后使用新任务空间');
  return board;
}

/**
 * snapshot 和所有变更返回 {revision, board}；tasks 按 priority 降序、创建序号升序。
 * expectedRevision 必填，冲突不重试，存储失败不以内存状态报告成功。
 * 每个空间只有一个根任务；ID 不复用，归档保留，审计/汇报满额显式停止。
 * claimToken 是持久化单调序号（不是密钥/身份认证）。恢复不代表旧执行者已停止。
 */
export function createTaskBoard({ store, pluginId = 'task-board', taskId = null } = {}) {
  if (!store || typeof store.snapshot !== 'function' || typeof store.transact !== 'function') {
    fail('INVALID_STORE', '需要同步持久化 CAS 存储');
  }
  id(pluginId);
  if (taskId !== null) id(taskId);
  const scope = Object.freeze({ pluginId, taskId });
  let busy = false;
  const serial = work => {
    if (busy) fail('BUSY', '任务板不能重入');
    busy = true;
    try { return work(); } finally { busy = false; }
  };
  function read() {
    const value = store.snapshot(scope);
    if (value instanceof Promise) { void value.catch(() => {}); fail('INVALID_STORE', 'snapshot 必须同步'); }
    if (!plain(value) || !Number.isSafeInteger(value.revision) || value.revision < 0 || !plain(value.values)) {
      fail('INVALID_STORE', '存储快照格式错误');
    }
    let board;
    try { board = own(value.values, 'board') ? validateBoard(json(value.values.board)) : emptyBoard(); }
    catch (cause) {
      if (cause.code === 'UNSUPPORTED_VERSION' || cause.code === 'LIMIT_EXCEEDED') throw cause;
      fail('CORRUPT_DATA', '任务板损坏，原值已保留', cause);
    }
    return { revision: value.revision, board };
  }
  function result(revision, board) {
    const copy = json(board);
    copy.tasks.sort((a, b) => b.priority - a.priority || a.createdSequence - b.createdSequence);
    return { revision, board: copy };
  }
  function change(expectedRevision, action, taskIdValue, actorId, note, mutate) {
    return serial(() => {
      integer(expectedRevision);
      id(taskIdValue);
      const current = read();
      if (current.revision !== expectedRevision) {
        const error = new TaskBoardError('REVISION_CONFLICT', '任务板已变更，请重新读取后明确决定');
        error.expectedRevision = expectedRevision;
        error.actualRevision = current.revision;
        throw error;
      }
      const board = current.board;
      if (board.audit.length >= TASK_BOARD_LIMITS.maxAudit || board.eventSequence === Number.MAX_SAFE_INTEGER) {
        fail('LIMIT_EXCEEDED', '审计已满，请导出后使用新任务空间');
      }
      const sequence = board.eventSequence + 1;
      const task = mutate(board, sequence);
      task.updatedSequence = sequence;
      board.eventSequence = sequence;
      board.audit.push({ sequence, action, taskId: taskIdValue, actorId, note });
      validateBoard(board);
      const saved = store.transact(scope, expectedRevision, { board }, []);
      if (saved instanceof Promise) { void saved.catch(() => {}); fail('INVALID_STORE', 'transact 必须同步'); }
      if (!plain(saved) || saved.revision !== expectedRevision + 1) fail('INVALID_STORE', '事务未返回递增版本，请重新核对持久化状态');
      return result(saved.revision, board);
    });
  }
  function target(board, taskIdValue) {
    const task = find(board, taskIdValue);
    if (!task) fail('NOT_FOUND', '任务不存在');
    return task;
  }
  function worker(board, taskIdValue, actor) {
    const task = target(board, taskIdValue);
    if (task.status !== 'claimed' || task.claim?.agentId !== actor.agentId || task.claim?.token !== actor.claimToken) {
      fail('NOT_OWNER', '工人没有该任务的当前写入权');
    }
    return task;
  }
  function workerInput(value, extra = []) {
    const actor = shape(json(value), ['agentId', 'claimToken', ...extra], ['agentId', 'claimToken']);
    id(actor.agentId); integer(actor.claimToken, 1);
    return actor;
  }
  return Object.freeze({
    snapshot: () => serial(() => { const current = read(); return result(current.revision, current.board); }),
    publish(input, expectedRevision) {
      const value = shape(json(input), ['id', 'title', 'requirements', 'acceptance', 'parentId', 'dependencies', 'priority', 'allowThirdLevelReason'],
        ['id', 'title', 'requirements', 'acceptance']);
      id(value.id); text(value.title, 256); text(value.requirements, 4096);
      strings(value.acceptance, 32);
      if (!value.acceptance.length) fail('INVALID_INPUT', '验收清单不能为空');
      const parentId = value.parentId ?? null;
      if (parentId !== null) id(parentId);
      const dependencies = value.dependencies ?? [];
      strings(dependencies, TASK_BOARD_LIMITS.maxTasks, id);
      const priority = value.priority ?? 0;
      integer(priority, -1000, 1000);
      const reason = value.allowThirdLevelReason ?? null;
      if (reason !== null) text(reason);
      return change(expectedRevision, 'publish', value.id, null, '', (board, sequence) => {
        if (board.tasks.length >= TASK_BOARD_LIMITS.maxTasks) fail('LIMIT_EXCEEDED', '任务数量已满');
        if (find(board, value.id)) fail('DUPLICATE_ID', '任务 ID 不可复用');
        const parent = parentId === null ? null : target(board, parentId);
        if ((!parent && board.rootId !== null) || (parent && parent.status !== 'ready')) {
          fail('INVALID_STATE', '只能在未领取的任务下拆解，且每板只有一个根任务');
        }
        const depth = parent ? parent.depth + 1 : 0;
        if (depth > TASK_BOARD_LIMITS.maxDepth || (depth > 2 && !reason)) fail('DEPTH_LIMIT', '默认至多拆解两次，第三次需理由且禁止第四次');
        const task = { id: value.id, title: value.title, requirements: value.requirements, acceptance: value.acceptance,
          parentId, depth, dependencies, priority, allowThirdLevelReason: reason, status: 'ready', claim: null,
          contributors: [], progress: 0, acceptanceChecks: value.acceptance.map(() => false), reports: [], evidence: [],
          reviewRejections: 0, review: null, createdSequence: sequence, updatedSequence: sequence, reconcileReason: null };
        board.tasks.push(task);
        if (parent === null) board.rootId = task.id;
        return task;
      });
    },
    claim(taskIdValue, input, expectedRevision) {
      const value = shape(json(input), ['agentId', 'sessionId']);
      id(value.agentId); id(value.sessionId);
      return change(expectedRevision, 'claim', taskIdValue, value.agentId, '', board => {
        const task = target(board, taskIdValue);
        if (task.status !== 'ready') fail('INVALID_STATE', '任务当前不可领取');
        if (task.dependencies.some(dep => find(board, dep).status !== 'archived')) fail('DEPENDENCIES_PENDING', '依赖尚未独立验收');
        if (board.tokenSequence === Number.MAX_SAFE_INTEGER) fail('LIMIT_EXCEEDED', '领取序号已达上限');
        task.status = 'claimed';
        task.claim = { agentId: value.agentId, sessionId: value.sessionId, token: ++board.tokenSequence };
        if (!task.contributors.includes(value.agentId)) task.contributors.push(value.agentId);
        task.reconcileReason = null;
        return task;
      });
    },
    report(taskIdValue, input, expectedRevision) {
      const value = workerInput(input, ['progress', 'note', 'evidence', 'acceptanceChecks']);
      if (!['progress', 'note', 'evidence', 'acceptanceChecks'].some(key => own(value, key))) fail('INVALID_INPUT', '汇报不能为空');
      if (own(value, 'progress') && (typeof value.progress !== 'number' || !Number.isFinite(value.progress) || value.progress < 0 || value.progress > 100)) fail('INVALID_INPUT', '进度应为零到一百');
      if (own(value, 'note')) text(value.note, 1024);
      if (own(value, 'evidence')) strings(value.evidence, TASK_BOARD_LIMITS.maxEvidencePerTask, item => text(item, 2048));
      return change(expectedRevision, 'report', taskIdValue, value.agentId, value.note ?? '', (board, sequence) => {
        const task = worker(board, taskIdValue, value);
        if (task.reports.length >= TASK_BOARD_LIMITS.maxReportsPerTask || task.evidence.length + (value.evidence?.length ?? 0) > TASK_BOARD_LIMITS.maxEvidencePerTask) fail('LIMIT_EXCEEDED', '汇报或证据数量已满');
        if (own(value, 'acceptanceChecks')) { checks(value.acceptanceChecks, task.acceptance.length); task.acceptanceChecks = value.acceptanceChecks; }
        if (own(value, 'progress')) task.progress = value.progress;
        task.evidence.push(...(value.evidence ?? []));
        task.reports.push({ sequence, agentId: value.agentId, progress: task.progress, note: value.note ?? '',
          evidence: value.evidence ?? [], acceptanceChecks: [...task.acceptanceChecks] });
        return task;
      });
    },
    submit(taskIdValue, input, expectedRevision) {
      const value = workerInput(input);
      return change(expectedRevision, 'submit', taskIdValue, value.agentId, '', board => {
        const task = worker(board, taskIdValue, value);
        task.status = 'pending_review';
        return task;
      });
    },
    review(taskIdValue, input, expectedRevision) {
      const value = shape(json(input), ['accepted', 'note', 'reviewerId']);
      if (typeof value.accepted !== 'boolean') fail('INVALID_INPUT', '验收结果必须为布尔值');
      text(value.note); id(value.reviewerId);
      return change(expectedRevision, 'review', taskIdValue, value.reviewerId, value.note, board => {
        const task = target(board, taskIdValue);
        if (task.status !== 'pending_review') fail('INVALID_STATE', '任务尚未提交验收');
        if (contributedToTree(board, task.id, value.reviewerId)) fail('SELF_REVIEW', '参与过任务或子树的工人不能自行验收');
        if (value.accepted && (task.dependencies.some(dep => find(board, dep).status !== 'archived')
          || board.tasks.some(child => child.parentId === task.id && child.status !== 'archived'))) fail('DEPENDENCIES_PENDING', '子任务和依赖未全部归档，不能通过集成验收');
        task.review = value;
        task.claim = null;
        if (value.accepted) task.status = 'archived';
        else task.status = ++task.reviewRejections >= TASK_BOARD_LIMITS.maxReviewRejections ? 'rework_exhausted' : 'ready';
        return task;
      });
    },
    pause(taskIdValue, expectedRevision) {
      return change(expectedRevision, 'pause', taskIdValue, null, '', board => {
        const task = target(board, taskIdValue);
        if (['archived', 'paused', 'rework_exhausted'].includes(task.status)) fail('INVALID_STATE', '任务不能暂停');
        task.status = 'paused'; task.claim = null; task.reconcileReason = 'paused';
        return task;
      });
    },
    resume(taskIdValue, expectedRevision) {
      return change(expectedRevision, 'resume', taskIdValue, null, '', board => {
        const task = target(board, taskIdValue);
        if (task.status !== 'paused') fail('INVALID_STATE', '只有暂停任务可恢复');
        task.status = 'needs_reconcile'; task.reconcileReason = 'verify_previous_executor_stopped';
        return task;
      });
    },
    reconcile(taskIdValue, input, expectedRevision) {
      const value = shape(json(input), ['confirmedStopped', 'note']);
      if (value.confirmedStopped !== true) fail('RECONCILE_REQUIRED', '必须先核对旧执行者已停止');
      text(value.note);
      return change(expectedRevision, 'reconcile', taskIdValue, null, value.note, board => {
        const task = target(board, taskIdValue);
        if (task.status !== 'needs_reconcile') fail('INVALID_STATE', '任务不在待核对状态');
        task.status = 'ready'; task.reconcileReason = null;
        return task;
      });
    },
  });
}
