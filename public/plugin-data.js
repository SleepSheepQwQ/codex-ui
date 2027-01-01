// 插件数据协议 v1。Storage 适配器必须同步 getItem/setItem，并保证单次 setItem
// 失败时不改变旧值（浏览器 Storage 的约定），成功返回 undefined；不能用异步
// 或部分写入适配器。调用者应将返回 false 的旧接口包装为抛异常接口。
// 每次操作重新读取整个文档，所有空间一次写入；没有先行修改的内存缓存。
// 仅保证同一实例内同步串行/CAS。localStorage 不提供跨标签、跨实例可靠 CAS；
// 若需要多执行者写入，必须替换为提供真实事务的宿主协议，而非依赖 storage 事件。

export const PLUGIN_DATA_STORAGE_KEY = 'codexui.plugin-data.v1';
export const PLUGIN_DATA_LIMITS = Object.freeze({
  maxIdLength: 256,
  maxKeyLength: 256,
  maxKeys: 256,
  maxScopes: 256,
  maxValueBytes: 64 * 1024,
  maxScopeBytes: 256 * 1024,
  maxTotalBytes: 1024 * 1024,
  maxDepth: 32,
  maxNodes: 10000,
});

export class PluginDataError extends Error {
  constructor(code, message, cause) {
    super(message, cause === undefined ? undefined : { cause });
    this.name = 'PluginDataError';
    this.code = code;
  }
}

const fail = (code, message, cause) => { throw new PluginDataError(code, message, cause); };
const plain = value => value !== null && typeof value === 'object'
  && (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null);
const bytes = value => new TextEncoder().encode(value).byteLength;
const own = (value, key) => Object.hasOwn(value, key);
const dangerous = new Set(['__proto__', 'prototype', 'constructor']);
const control = /[\u0000-\u001f\u007f-\u009f]/u;

/**
 * scope 身份必须由可信宿主绑定，不能把本对象直接交给脚本任意选择 pluginId。
 * read 缺失键返回 null；snapshot 初始 revision=0。成功 transact/set 均 revision+1，
 * 包括空事务、同值写入和删除不存在键；冲突抛 REVISION_CONFLICT，附带
 * expectedRevision/actualRevision，绝不自动重试。
 * changes 是平面键值映射，removeKeys 独立删除；同键既写又删/重复删除会被拒绝。
 * 容量以 UTF-8 JSON 计：单值、values 整体、整个版本化文档分别限额。
 * JSON 深度/节点数按单个空间的整个 values 树计算。空间不会隐式删除或逐出。
 */
export function createPluginData(storage, options = {}) {
  if (!storage || typeof storage.getItem !== 'function' || typeof storage.setItem !== 'function') {
    fail('INVALID_STORAGE', '插件数据需要可用的同步 Storage，不能降级为内存存储');
  }
  const limits = { ...PLUGIN_DATA_LIMITS, ...options.limits };
  for (const [key, value] of Object.entries(limits)) {
    if (!own(PLUGIN_DATA_LIMITS, key) || !Number.isSafeInteger(value) || value < 1) {
      fail('INVALID_OPTIONS', '插件数据限额必须是已知的正整数配置');
    }
  }
  const storageKey = options.storageKey ?? PLUGIN_DATA_STORAGE_KEY;
  if (typeof storageKey !== 'string' || !storageKey) fail('INVALID_OPTIONS', '存储键不能为空');
  let busy = false;

  function serial(work) {
    if (busy) fail('BUSY', '同一插件存储实例不能重入');
    busy = true;
    try { return work(); } finally { busy = false; }
  }

  function text(value, max, code) {
    if (typeof value !== 'string' || !value || value.trim() !== value || control.test(value)) {
      fail(code, '标识和键必须是无首尾空白、无控制字符的非空字符串');
    }
    if (value.length > max) fail('LIMIT_EXCEEDED', '标识或键超过长度上限');
    return value;
  }

  function key(value) {
    text(value, limits.maxKeyLength, 'INVALID_KEY');
    if (value.split(/[.\/[\]\\'"]+/u).some(part => dangerous.has(part))) {
      fail('INVALID_KEY', '禁止原型污染键或路径');
    }
    return value;
  }

  // 不执行 getter/toJSON，不默默丢失 undefined、非有限数或稀疏数组。
  function cloneJson(value, depth = 0, budget = { nodes: 0 }, ancestors = new Set()) {
    if (++budget.nodes > limits.maxNodes || depth > limits.maxDepth) {
      fail('LIMIT_EXCEEDED', 'JSON 深度或节点数超过上限');
    }
    if (typeof value === 'string' && value.length > limits.maxValueBytes) {
      fail('LIMIT_EXCEEDED', '字符串已经超过单值大小上限');
    }
    if (value === null || typeof value === 'string' || typeof value === 'boolean') return value;
    if (typeof value === 'number' && Number.isFinite(value)) return value;
    if (typeof value !== 'object' || (!Array.isArray(value) && !plain(value))) {
      fail('INVALID_VALUE', '仅支持无损 JSON 数据');
    }
    if (ancestors.has(value)) fail('INVALID_VALUE', 'JSON 数据不能循环引用');
    ancestors.add(value);
    const array = Array.isArray(value);
    if (array && value.length > limits.maxNodes) fail('LIMIT_EXCEEDED', '数组节点数超过上限');
    const names = Reflect.ownKeys(value).filter(name => !(array && name === 'length'));
    if (array && names.length !== value.length) fail('INVALID_VALUE', '数组不能稀疏或携带额外属性');
    const result = array ? [] : {};
    for (let index = 0; index < names.length; index++) {
      const name = names[index];
      if (typeof name !== 'string') fail('INVALID_VALUE', 'JSON 数据不支持 Symbol 键');
      if (array) {
        if (name !== String(index)) fail('INVALID_VALUE', '数组必须连续索引');
      } else {
        key(name);
      }
      const descriptor = Object.getOwnPropertyDescriptor(value, name);
      if (!descriptor || !own(descriptor, 'value') || !descriptor.enumerable) {
        fail('INVALID_VALUE', 'JSON 数据不能包含访问器或隐藏属性');
      }
      result[name] = cloneJson(descriptor.value, depth + 1, budget, ancestors);
    }
    ancestors.delete(value);
    return result;
  }

  function scopeOf(scope) {
    if (!plain(scope)) fail('INVALID_SCOPE', '缺少插件数据空间');
    const plugin = Object.getOwnPropertyDescriptor(scope, 'pluginId');
    const task = Object.getOwnPropertyDescriptor(scope, 'taskId');
    if (!plugin || !own(plugin, 'value') || (task && !own(task, 'value'))) {
      fail('INVALID_SCOPE', '数据空间身份必须由宿主显式提供');
    }
    const pluginId = text(plugin.value, limits.maxIdLength, 'INVALID_SCOPE');
    const taskId = task?.value == null ? null : text(task.value, limits.maxIdLength, 'INVALID_SCOPE');
    return { pluginId, taskId };
  }

  const identity = scope => JSON.stringify([scope.pluginId, scope.taskId]);
  const same = (a, b) => a.pluginId === b.pluginId && a.taskId === b.taskId;

  function valuesOf(values) {
    if (!plain(values)) fail('INVALID_VALUE', '事务变更和空间数据必须是 JSON 对象');
    const result = cloneJson(values);
    if (Object.keys(result).length > limits.maxKeys) fail('LIMIT_EXCEEDED', '空间键数量超过上限');
    for (const value of Object.values(result)) {
      if (bytes(JSON.stringify(value)) > limits.maxValueBytes) fail('LIMIT_EXCEEDED', '单值超过大小上限');
    }
    if (bytes(JSON.stringify(result)) > limits.maxScopeBytes) fail('LIMIT_EXCEEDED', '空间数据超过大小上限');
    return result;
  }

  function load() {
    let raw;
    try { raw = storage.getItem(storageKey); } catch (cause) {
      fail('STORAGE_READ_FAILED', '读取插件持久化数据失败', cause);
    }
    if (raw === null) return { version: 1, scopes: [] };
    if (typeof raw !== 'string') fail('STORAGE_READ_FAILED', 'Storage.getItem 必须同步返回字符串或 null');
    if (raw.length > limits.maxTotalBytes || bytes(raw) > limits.maxTotalBytes) {
      fail('LIMIT_EXCEEDED', '插件数据总量超过上限');
    }
    let document;
    try { document = JSON.parse(raw); } catch (cause) {
      fail('CORRUPT_DATA', '插件数据损坏，已保留原值', cause);
    }
    if (!plain(document) || !Number.isSafeInteger(document.version)) fail('CORRUPT_DATA', '插件数据格式损坏');
    if (document.version !== 1) fail('UNSUPPORTED_VERSION', '不支持此插件数据版本，已保留原值');
    try {
      if (Object.keys(document).sort().join(',') !== 'scopes,version' || !Array.isArray(document.scopes)) {
        fail('CORRUPT_DATA', '插件数据文档结构损坏');
      }
      if (document.scopes.length > limits.maxScopes) fail('LIMIT_EXCEEDED', '插件数据空间数量超过上限');
      const identities = new Set();
      const scopes = document.scopes.map(space => {
        if (!plain(space) || Object.keys(space).sort().join(',') !== 'pluginId,revision,taskId,values') {
          fail('CORRUPT_DATA', '插件数据空间结构损坏');
        }
        const scope = scopeOf(space);
        const id = identity(scope);
        if (identities.has(id) || !Number.isSafeInteger(space.revision) || space.revision < 0) {
          fail('CORRUPT_DATA', '插件数据空间重复或 revision 损坏');
        }
        identities.add(id);
        return { ...scope, revision: space.revision, values: valuesOf(space.values) };
      });
      return { version: 1, scopes };
    } catch (cause) {
      if (cause.code === 'CORRUPT_DATA' || cause.code === 'LIMIT_EXCEEDED') throw cause;
      fail('CORRUPT_DATA', '插件数据内容损坏，已保留原值', cause);
    }
  }

  const currentOf = (document, scope) => document.scopes.find(space => same(space, scope))
    ?? { ...scope, revision: 0, values: {} };
  const resultOf = space => ({ revision: space.revision, values: space.values });

  function commit(document, scope, expectedRevision, changes, removeKeys) {
    if (!Number.isSafeInteger(expectedRevision) || expectedRevision < 0) {
      fail('INVALID_REVISION', 'expectedRevision 必须是非负安全整数');
    }
    const previous = currentOf(document, scope);
    if (expectedRevision !== previous.revision) {
      const error = new PluginDataError('REVISION_CONFLICT', '插件数据已变更，请重新读取后明确决定');
      error.expectedRevision = expectedRevision;
      error.actualRevision = previous.revision;
      throw error;
    }
    if (previous.revision === Number.MAX_SAFE_INTEGER) fail('LIMIT_EXCEEDED', 'revision 已达上限');
    const changed = valuesOf(changes);
    if (!Array.isArray(removeKeys) || removeKeys.length > limits.maxKeys) {
      fail('INVALID_TRANSACTION', 'removeKeys 必须是有界键数组');
    }
    const removed = new Set();
    for (const name of removeKeys) {
      key(name);
      if (removed.has(name) || own(changed, name)) fail('INVALID_TRANSACTION', '同键不能重复删除或同时写入和删除');
      removed.add(name);
    }
    const merged = { ...previous.values, ...changed };
    for (const name of removed) delete merged[name];
    const next = { ...scope, revision: previous.revision + 1, values: valuesOf(merged) };
    const index = document.scopes.findIndex(space => same(space, scope));
    if (index < 0) {
      if (document.scopes.length >= limits.maxScopes) fail('LIMIT_EXCEEDED', '插件数据空间数量超过上限');
      document.scopes.push(next);
    } else {
      document.scopes[index] = next;
    }
    const raw = JSON.stringify(document);
    if (bytes(raw) > limits.maxTotalBytes) fail('LIMIT_EXCEEDED', '插件数据总量超过上限');
    try {
      const written = storage.setItem(storageKey, raw);
      if (written !== undefined) {
        // 错误使用 async 适配器时仍要报告失败，且不产生未处理的 Promise 拒绝。
        if (written instanceof Promise) void written.catch(() => {});
        throw new TypeError('Storage.setItem 必须同步成功并返回 undefined');
      }
    } catch (cause) {
      fail('STORAGE_WRITE_FAILED', '保存插件数据失败，未发布新状态', cause);
    }
    return resultOf(next);
  }

  return Object.freeze({
    concurrency: 'single-instance-sync',
    read: (scope, name) => serial(() => {
      const target = scopeOf(scope);
      key(name);
      const values = currentOf(load(), target).values;
      return own(values, name) ? values[name] : null;
    }),
    snapshot: scope => serial(() => {
      const target = scopeOf(scope);
      return resultOf(currentOf(load(), target));
    }),
    transact: (scope, expectedRevision, changes = {}, removeKeys = []) => serial(() => {
      const target = scopeOf(scope);
      return commit(load(), target, expectedRevision, changes, removeKeys);
    }),
    set: (scope, name, value) => serial(() => {
      const target = scopeOf(scope);
      key(name);
      const document = load();
      return commit(document, target, currentOf(document, target).revision, { [name]: value }, []);
    }),
  });
}
