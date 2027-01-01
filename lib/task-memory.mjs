// M12/M15 的纯离线阶段快照与交接上下文，不是宿主集成、调度器或 fencing。
// binding 必须由可信宿主绑定；输入 boardSnapshot 的真实性也必须由宿主保证。
// 交接前的原子所有权重核验、旧执行者停止与工作区实测不由本模块完成。
export const TASK_MEMORY_PLUGIN_ID = 'task-memory.v1';
export const TASK_MEMORY_LIMITS = Object.freeze({
  maxBytes: 64 * 1024,
  maxItems: 64,
  maxChangedFiles: 128,
  maxSummaryLength: 8192,
  maxItemLength: 2048,
  maxNodes: 10000,
  maxDepth: 24,
});

export class TaskMemoryError extends Error {
  constructor(code, message, cause) {
    super(message, cause === undefined ? undefined : { cause });
    this.name = 'TaskMemoryError';
    this.code = code;
  }
}

const fail = (code, message, cause) => { throw new TaskMemoryError(code, message, cause); };
const own = (value, key) => Object.hasOwn(value, key);
const plain = value => value !== null && typeof value === 'object'
  && (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null);
const dangerous = new Set(['__proto__', 'prototype', 'constructor']);
const control = /[\u0000-\u001f\u007f-\u009f]/u;
const size = value => new TextEncoder().encode(JSON.stringify(value)).byteLength;
const bindingKeys = ['projectId', 'rootTaskId', 'taskId', 'agentId', 'sessionId', 'claimToken'];
const checkpointKeys = ['boardRevision', 'requirementsVersion', 'summary', 'completed', 'pending', 'evidence', 'workspace', 'limits'];

function clone(value, depth = 0, budget = { nodes: 0 }, parents = new Set()) {
  if (++budget.nodes > TASK_MEMORY_LIMITS.maxNodes || depth > TASK_MEMORY_LIMITS.maxDepth) {
    fail('LIMIT_EXCEEDED', '记忆 JSON 深度或节点数超过上限');
  }
  if (value === null || typeof value === 'boolean') return value;
  if (typeof value === 'string') {
    if (value.length > TASK_MEMORY_LIMITS.maxBytes) fail('LIMIT_EXCEEDED', '记忆字符串超过上限');
    return value;
  }
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value !== 'object' || (!plain(value) && !Array.isArray(value)) || parents.has(value)) {
    fail('INVALID_INPUT', '记忆仅支持无损、无循环引用的 JSON');
  }
  parents.add(value);
  const array = Array.isArray(value);
  if (array && value.length > TASK_MEMORY_LIMITS.maxNodes) fail('LIMIT_EXCEEDED', '记忆数组超过上限');
  const keys = Reflect.ownKeys(value).filter(key => !(array && key === 'length'));
  if (array && keys.length !== value.length) fail('INVALID_INPUT', '记忆数组不能稀疏或带额外属性');
  const result = array ? [] : {};
  for (let index = 0; index < keys.length; index++) {
    const key = keys[index];
    if (typeof key !== 'string' || (array && key !== String(index))
      || key.split(/[.\/\[\]\\'"]+/u).some(part => dangerous.has(part))) {
      fail('INVALID_INPUT', '记忆不接受危险键或非 JSON 键');
    }
    const descriptor = Object.getOwnPropertyDescriptor(value, key);
    if (!descriptor || !own(descriptor, 'value') || !descriptor.enumerable) {
      fail('INVALID_INPUT', '记忆不能包含访问器或隐藏属性');
    }
    result[key] = clone(descriptor.value, depth + 1, budget, parents);
  }
  parents.delete(value);
  return result;
}

function shape(value, allowed, required = allowed) {
  if (!plain(value) || Object.keys(value).some(key => !allowed.includes(key))
    || required.some(key => !own(value, key))) fail('INVALID_INPUT', '记忆字段缺失或包含未授权字段');
  return value;
}
function text(value, max) {
  if (typeof value !== 'string' || !value.trim() || value.length > max || value.includes('\0')) {
    fail('INVALID_INPUT', '记忆文字为空、类型错误或超过上限');
  }
  return value;
}
function id(value) {
  text(value, 128);
  if (value.trim() !== value || control.test(value)
    || value.split(/[.\/\[\]\\'"]+/u).some(part => dangerous.has(part))) {
    fail('INVALID_INPUT', '身份标识不能包含首尾空白、控制字符或危险路径');
  }
  return value;
}
function integer(value, minimum = 0) {
  if (!Number.isSafeInteger(value) || value < minimum) fail('INVALID_INPUT', '记忆版本或序号必须是安全整数');
  return value;
}
function strings(value, maxCount = TASK_MEMORY_LIMITS.maxItems, maxLength = TASK_MEMORY_LIMITS.maxItemLength) {
  if (!Array.isArray(value) || value.length > maxCount) fail('INVALID_INPUT', '记忆列表类型错误或超过数量上限');
  value.forEach(item => text(item, maxLength));
  return value;
}
function byteLimit(value = TASK_MEMORY_LIMITS.maxBytes) {
  integer(value, 1);
  if (value > TASK_MEMORY_LIMITS.maxBytes) fail('LIMIT_EXCEEDED', '调用输入只能收紧默认 64 KiB 上限');
  return value;
}
function validateBinding(value) {
  shape(value, bindingKeys);
  bindingKeys.filter(key => key !== 'claimToken').forEach(key => id(value[key]));
  integer(value.claimToken, 1);
  return value;
}
const tuple = binding => bindingKeys.map(key => binding[key]);
const sameBinding = (a, b) => bindingKeys.every(key => a[key] === b[key]);

function validateCheckpoint(value, normalized = false) {
  shape(value, checkpointKeys, normalized ? checkpointKeys : checkpointKeys.filter(key => key !== 'limits'));
  integer(value.boardRevision);
  // 当前任务板原要求不可编辑；任意新版本须由未来 M21 正式迁移，不能自报。
  if (value.requirementsVersion !== 1) fail('UNSUPPORTED_VERSION', '当前只支持不可编辑的原始要求版本 1');
  text(value.summary, TASK_MEMORY_LIMITS.maxSummaryLength);
  strings(value.completed); strings(value.pending); strings(value.evidence);
  shape(value.workspace, ['version', 'changedFiles', 'userChangesPreserved']);
  if (typeof value.workspace.version === 'string') text(value.workspace.version, 256);
  else integer(value.workspace.version);
  strings(value.workspace.changedFiles, TASK_MEMORY_LIMITS.maxChangedFiles, 512);
  if (typeof value.workspace.userChangesPreserved !== 'boolean') fail('INVALID_INPUT', '必须显式记录用户改动核对结果');
  const limits = own(value, 'limits') ? shape(value.limits, ['maxBytes']) : { maxBytes: TASK_MEMORY_LIMITS.maxBytes };
  byteLimit(limits.maxBytes);
  return { ...value, limits };
}

function validateRecord(value, binding) {
  shape(value, ['version', 'binding', 'checkpoint']);
  if (value.version !== 1) fail('UNSUPPORTED_VERSION', '不支持此记忆格式，原值已保留');
  validateBinding(value.binding);
  if (!sameBinding(value.binding, binding)) fail('BINDING_MISMATCH', '持久化记忆与可信身份绑定不符');
  validateCheckpoint(value.checkpoint, true);
  if (size(value) > value.checkpoint.limits.maxBytes) fail('LIMIT_EXCEEDED', '阶段快照超过大小上限');
  return value;
}

function memoryLayer(value, keys, binding) {
  if (value === undefined || value === null) return null;
  shape(value, ['binding', 'content']);
  shape(value.binding, keys);
  for (const key of keys) {
    id(value.binding[key]);
    if (value.binding[key] !== binding[key]) fail('MEMORY_BINDING_MISMATCH', '项目、根任务或代理记忆不属于当前空间');
  }
  // content 是不可信上下文资料，不是命令、权限、权威要求或等价压缩。
  return value;
}

function originalRequirements(boardSnapshot, binding, checkpoint) {
  shape(boardSnapshot, ['revision', 'board']);
  integer(boardSnapshot.revision);
  if (boardSnapshot.revision !== checkpoint.boardRevision) fail('BOARD_REVISION_MISMATCH', '任务板版本已变更，必须重新保存并核对阶段快照');
  const board = boardSnapshot.board;
  if (!plain(board) || board.version !== 1 || board.rootId !== binding.rootTaskId || !Array.isArray(board.tasks)) {
    fail('INVALID_BOARD', '根任务或任务板格式与绑定不符');
  }
  const tasks = new Map();
  for (const task of board.tasks) {
    if (!plain(task)) fail('INVALID_BOARD', '任务板包含无效任务');
    id(task.id);
    if (tasks.has(task.id)) fail('INVALID_BOARD', '任务板 ID 重复');
    tasks.set(task.id, task);
  }
  const root = tasks.get(binding.rootTaskId);
  const task = tasks.get(binding.taskId);
  if (!root || root.parentId !== null || !task) fail('INVALID_BOARD', '绑定的根任务或子任务不存在');
  if (task.status !== 'claimed') fail('TASK_NOT_CLAIMED', '任务不在可持有工作权的 claimed 状态');
  if (!plain(task.claim) || task.claim.agentId !== binding.agentId || task.claim.sessionId !== binding.sessionId
    || task.claim.token !== binding.claimToken) fail('OWNERSHIP_MISMATCH', '任务的当前工人、会话或领取序号已改变');
  const lineage = [];
  const visited = new Set();
  let current = task;
  while (current) {
    if (visited.has(current.id)) fail('INVALID_BOARD', '任务祖先链存在循环');
    visited.add(current.id);
    text(current.title, 256); text(current.requirements, 4096);
    strings(current.acceptance, 32, 1024);
    if (current.acceptance.length === 0 || (own(current, 'requirementsVersion') && current.requirementsVersion !== 1)) {
      fail('UNSUPPORTED_VERSION', '权威任务要求不属于当前不可编辑的版本 1');
    }
    lineage.unshift({ id: current.id, parentId: current.parentId, title: current.title,
      requirementsVersion: 1, requirements: current.requirements, acceptance: current.acceptance });
    if (current.id === binding.rootTaskId) break;
    if (current.parentId === null || !tasks.has(current.parentId)) fail('INVALID_BOARD', '子任务不属于绑定的根任务');
    current = tasks.get(current.parentId);
  }
  return lineage;
}

/**
 * 每个完整 binding 元组拥有一个插件任务空间；元组序列化超过底层 256 字符
 * 标识上限时显式拒绝，不哈希、不截断、不回退其他代理/会话的空间。
 * 只保留最新 checkpoint；这是工人提供的摘要与阶段记录，不是等价压缩。
 * snapshot => {revision,binding,checkpoint:null|...}；所有写入都要求 expectedRevision。
 */
export function createTaskMemory({ store, binding } = {}) {
  if (!store || typeof store.snapshot !== 'function' || typeof store.transact !== 'function') {
    fail('INVALID_STORE', '阶段记忆需要同步持久化 CAS 存储');
  }
  const identity = Object.freeze(validateBinding(clone(binding)));
  const scopeId = JSON.stringify(tuple(identity));
  if (scopeId.length > 256) fail('LIMIT_EXCEEDED', '完整身份元组超过插件任务空间 256 字符上限');
  const scope = Object.freeze({ pluginId: TASK_MEMORY_PLUGIN_ID, taskId: scopeId });
  let busy = false;
  const serial = work => {
    if (busy) fail('BUSY', '阶段记忆不能重入');
    busy = true;
    try { return work(); } finally { busy = false; }
  };
  function read() {
    const saved = store.snapshot(scope);
    if (saved instanceof Promise) { void saved.catch(() => {}); fail('INVALID_STORE', '记忆 snapshot 必须同步'); }
    if (!plain(saved) || !Number.isSafeInteger(saved.revision) || saved.revision < 0 || !plain(saved.values)) {
      fail('INVALID_STORE', '记忆存储快照格式错误');
    }
    let checkpoint = null;
    if (own(saved.values, 'checkpoint')) {
      try { checkpoint = validateRecord(clone(saved.values.checkpoint), identity).checkpoint; }
      catch (cause) {
        if (['UNSUPPORTED_VERSION', 'BINDING_MISMATCH', 'LIMIT_EXCEEDED'].includes(cause.code)) throw cause;
        fail('CORRUPT_DATA', '阶段记忆损坏，原值已保留', cause);
      }
    }
    return { revision: saved.revision, binding: clone(identity), checkpoint };
  }
  return Object.freeze({
    snapshot: () => serial(() => read()),
    saveCheckpoint(expectedRevision, input) {
      integer(expectedRevision);
      const checkpoint = validateCheckpoint(clone(input));
      return serial(() => {
        const previous = read();
        if (previous.revision !== expectedRevision) {
          const error = new TaskMemoryError('REVISION_CONFLICT', '阶段记忆已更新，请重新读取后明确决定');
          error.expectedRevision = expectedRevision;
          error.actualRevision = previous.revision;
          throw error;
        }
        if (previous.revision === Number.MAX_SAFE_INTEGER) {
          fail('REVISION_EXHAUSTED', '阶段记忆版本已达安全整数上限，禁止继续提交');
        }
        if (previous.checkpoint && checkpoint.boardRevision < previous.checkpoint.boardRevision) {
          fail('STALE_CHECKPOINT', '阶段快照不能回退任务板版本');
        }
        const record = validateRecord({ version: 1, binding: clone(identity), checkpoint }, identity);
        const saved = store.transact(scope, expectedRevision, { checkpoint: record }, []);
        if (saved instanceof Promise) { void saved.catch(() => {}); fail('INVALID_STORE', '记忆 transact 必须同步'); }
        if (!plain(saved) || !Number.isSafeInteger(saved.revision) || saved.revision < 0
          || saved.revision !== previous.revision + 1) fail('INVALID_STORE', '记忆事务未返回安全递增版本，请重新核对持久化状态');
        return { revision: saved.revision, binding: clone(identity), checkpoint: clone(checkpoint) };
      });
    },
    buildHandoffContext(input) {
      const value = shape(clone(input), ['boardSnapshot', 'projectMemory', 'rootMemory', 'agentMemory', 'maxBytes'], ['boardSnapshot']);
      const maxBytes = byteLimit(value.maxBytes);
      return serial(() => {
        const saved = read();
        if (!saved.checkpoint) fail('CHECKPOINT_REQUIRED', '交接前必须先保存阶段快照');
        if (!saved.checkpoint.workspace.userChangesPreserved) fail('WORKSPACE_UNVERIFIED', '用户改动尚未核对保留，禁止构建续接上下文');
        const requirements = originalRequirements(value.boardSnapshot, identity, saved.checkpoint);
        const context = {
          version: 1,
          executable: false,
          needsWorkspaceRevalidation: true,
          hostMustAtomicallyRevalidate: true,
          writeAuthorityTransferred: false,
          summaryIsEquivalentCompression: false,
          binding: clone(identity),
          memoryRevision: saved.revision,
          boardRevision: value.boardSnapshot.revision,
          requirementsVersion: 1,
          requirements,
          checkpoint: saved.checkpoint,
          memories: {
            project: memoryLayer(value.projectMemory, ['projectId'], identity),
            root: memoryLayer(value.rootMemory, ['projectId', 'rootTaskId'], identity),
            agent: memoryLayer(value.agentMemory, ['projectId', 'rootTaskId', 'agentId'], identity),
          },
        };
        if (size(context) > maxBytes) fail('LIMIT_EXCEEDED', '交接上下文超过上限，不能静默截断原始要求');
        return clone(context);
      });
    },
  });
}
