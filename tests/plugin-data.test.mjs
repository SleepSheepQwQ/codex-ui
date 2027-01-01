import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  createPluginData, PluginDataError, PLUGIN_DATA_LIMITS, PLUGIN_DATA_STORAGE_KEY,
} from '../public/plugin-data.js';

// 全部离线内存夹具，不读取浏览器数据，不连接桥或模型。
function fixture(options) {
  const data = new Map();
  const storage = {
    writes: 0,
    getItem: name => data.get(name) ?? null,
    setItem(name, value) { data.set(name, value); this.writes++; },
  };
  return { data, storage, store: createPluginData(storage, options) };
}
const scope = { pluginId: 'worker', taskId: 'root/task-1' };
const code = expected => error => error instanceof PluginDataError && error.code === expected;

test('plugin/task tuples and the private default namespace cannot collide', () => {
  const { store } = fixture();
  const scopes = [
    { pluginId: 'a:b', taskId: 'c' }, { pluginId: 'a', taskId: 'b:c' },
    { pluginId: 'a', taskId: 'null' }, { pluginId: 'a' },
    { pluginId: 'b' }, { pluginId: 'a', taskId: '[null]' },
  ];
  scopes.forEach((target, index) => store.set(target, 'value', index));
  scopes.forEach((target, index) => assert.deepEqual(store.snapshot(target), { revision: 1, values: { value: index } }));
  assert.deepEqual(store.snapshot({ pluginId: 'a', taskId: null }), store.snapshot({ pluginId: 'a' }));
  assert.deepEqual(store.snapshot(scope), { revision: 0, values: {} });
  assert.equal(store.read(scope, 'missing'), null);
});

test('one durable write commits a multi-key CAS and a recreated instance restores it', () => {
  const { storage, store } = fixture();
  assert.deepEqual(store.transact(scope, 0, { a: 1, b: [true, null] }), { revision: 1, values: { a: 1, b: [true, null] } });
  assert.equal(storage.writes, 1);
  assert.deepEqual(store.transact(scope, 1, { c: 'done' }, ['a']), { revision: 2, values: { b: [true, null], c: 'done' } });
  assert.equal(storage.writes, 2);
  const restored = createPluginData(storage);
  assert.deepEqual(restored.snapshot(scope), store.snapshot(scope));
  assert.equal(restored.concurrency, 'single-instance-sync');
});

test('stale transactions never overwrite or partly apply changes', () => {
  const { store, storage } = fixture();
  const first = store.snapshot(scope);
  const second = store.snapshot(scope);
  store.transact(scope, first.revision, { owner: 'first', keep: true });
  assert.throws(() => store.transact(scope, second.revision, { owner: 'second', other: 2 }, ['keep']), error =>
    code('REVISION_CONFLICT')(error) && error.expectedRevision === 0 && error.actualRevision === 1);
  assert.deepEqual(store.snapshot(scope), { revision: 1, values: { owner: 'first', keep: true } });
  assert.equal(storage.writes, 1);
});

test('same-instance contenders get one successful claimant without implicit retry', async () => {
  const { store, storage } = fixture();
  const results = await Promise.allSettled(['one', 'two'].map(owner => Promise.resolve().then(() => store.transact(scope, 0, { owner }))));
  assert.equal(results.filter(result => result.status === 'fulfilled').length, 1);
  assert.equal(results.find(result => result.status === 'rejected').reason.code, 'REVISION_CONFLICT');
  assert.equal(storage.writes, 1);
});

test('empty commits, same-value sets and removing absent keys each advance revision', () => {
  const { store } = fixture();
  assert.equal(store.transact(scope, 0).revision, 1);
  assert.equal(store.transact(scope, 1, {}, ['absent']).revision, 2);
  assert.equal(store.set(scope, 'a', 1).revision, 3);
  assert.equal(store.set(scope, 'a', 1).revision, 4);
});

test('input, read, snapshot and transaction results never share mutable JSON state', () => {
  const { store } = fixture();
  const value = { nested: [{ count: 1 }] };
  const result = store.set(scope, 'a', value);
  value.nested[0].count = 2;
  result.values.a.nested[0].count = 3;
  store.read(scope, 'a').nested[0].count = 4;
  store.snapshot(scope).values.a.nested[0].count = 5;
  assert.deepEqual(store.read(scope, 'a'), { nested: [{ count: 1 }] });
});

test('throwing writes preserve durable state and release the per-instance lock', () => {
  const { store, storage, data } = fixture();
  store.set(scope, 'keep', 1);
  const before = data.get(PLUGIN_DATA_STORAGE_KEY);
  const quota = new Error('quota');
  const write = storage.setItem;
  storage.setItem = () => { throw quota; };
  assert.throws(() => store.transact(scope, 1, { next: 2 }, ['keep']), error => code('STORAGE_WRITE_FAILED')(error) && error.cause === quota);
  assert.equal(data.get(PLUGIN_DATA_STORAGE_KEY), before);
  assert.deepEqual(store.snapshot(scope), { revision: 1, values: { keep: 1 } });
  storage.setItem = write;
  assert.equal(store.set(scope, 'recovered', true).revision, 2);
});

test('unavailable, rejecting or asynchronous adapters never report successful fallback', () => {
  for (const storage of [null, {}, { getItem() {} }]) {
    assert.throws(() => createPluginData(storage), code('INVALID_STORAGE'));
  }
  const { store, storage } = fixture();
  storage.getItem = () => { throw new Error('blocked'); };
  assert.throws(() => store.snapshot(scope), code('STORAGE_READ_FAILED'));
  storage.getItem = () => undefined;
  assert.throws(() => store.set(scope, 'a', 1), code('STORAGE_READ_FAILED'));
  storage.getItem = () => Promise.resolve(null);
  assert.throws(() => store.snapshot(scope), code('STORAGE_READ_FAILED'));
  storage.getItem = () => null;
  storage.setItem = () => false;
  assert.throws(() => store.set(scope, 'a', 1), code('STORAGE_WRITE_FAILED'));
  storage.setItem = () => Promise.resolve();
  assert.throws(() => store.set(scope, 'a', 1), code('STORAGE_WRITE_FAILED'));
  storage.setItem = () => Promise.reject(new Error('async adapter rejected'));
  assert.throws(() => store.set(scope, 'a', 1), code('STORAGE_WRITE_FAILED'));
});

test('corrupt and unsupported durable documents are explicit errors and never overwritten', () => {
  const fixtures = [
    ['{', 'CORRUPT_DATA'], ['', 'CORRUPT_DATA'], ['null', 'CORRUPT_DATA'],
    [JSON.stringify({ version: 2, scopes: [] }), 'UNSUPPORTED_VERSION'],
    [JSON.stringify({ version: 1, scopes: {} }), 'CORRUPT_DATA'],
    [JSON.stringify({ version: 1, scopes: [{ ...scope, revision: -1, values: {} }] }), 'CORRUPT_DATA'],
    [JSON.stringify({ version: 1, scopes: [{ ...scope, revision: 1, values: { 'a.__proto__.x': 1 } }] }), 'CORRUPT_DATA'],
    [JSON.stringify({ version: 1, scopes: Array(2).fill({ ...scope, revision: 1, values: {} }) }), 'CORRUPT_DATA'],
  ];
  for (const [raw, expected] of fixtures) {
    const { data, store, storage } = fixture();
    data.set(PLUGIN_DATA_STORAGE_KEY, raw);
    assert.throws(() => store.snapshot(scope), code(expected));
    assert.throws(() => store.set(scope, 'safe', 1), code(expected));
    assert.equal(data.get(PLUGIN_DATA_STORAGE_KEY), raw);
    assert.equal(storage.writes, 0);
  }
});

test('dangerous flat paths and recursively nested keys cannot pollute prototypes', () => {
  const { store, storage } = fixture();
  for (const name of ['__proto__', 'constructor', 'prototype', 'x.__proto__.y', 'a/constructor/x', 'a\\prototype\\x', 'a["__proto__"]', "a['constructor']"]) {
    assert.throws(() => store.set(scope, name, 1), code('INVALID_KEY'));
    assert.throws(() => store.read(scope, name), code('INVALID_KEY'));
    assert.throws(() => store.transact(scope, 0, {}, [name]), code('INVALID_KEY'));
    const nested = JSON.parse(`{"safe":{"${name.replaceAll('\\', '\\\\').replaceAll('"', '\\"')}":true}}`);
    assert.throws(() => store.set(scope, 'a', nested), code('INVALID_KEY'));
  }
  assert.equal({}.polluted, undefined);
  assert.equal(storage.writes, 0);
  assert.equal(store.set(scope, 'ordinary.path', { constructorName: 'safe' }).revision, 1);
});

test('scope identity and key validation never coerce or accept inherited identity', () => {
  const { store, storage } = fixture();
  for (const target of [null, {}, { pluginId: 1 }, { pluginId: '' }, { pluginId: ' a' }, { pluginId: 'a\n' }, { pluginId: 'a', taskId: '' }, { pluginId: 'a', taskId: 1 }, Object.create({ pluginId: 'a' })]) {
    assert.throws(() => store.snapshot(target), code('INVALID_SCOPE'));
  }
  for (const name of ['', ' a', 'a ', 'a\0', 1, null]) {
    assert.throws(() => store.set(scope, name, 1), code('INVALID_KEY'));
  }
  assert.throws(() => store.snapshot({ pluginId: 'a'.repeat(257) }), code('LIMIT_EXCEEDED'));
  assert.throws(() => store.set(scope, 'a'.repeat(257), 1), code('LIMIT_EXCEEDED'));
  assert.equal(storage.writes, 0);
});

test('non-JSON values, cycles, getters and toJSON hooks are rejected without execution', () => {
  const { store, storage } = fixture();
  let executed = 0;
  const accessor = Object.defineProperty({}, 'value', { enumerable: true, get() { executed++; return 1; } });
  const hook = { toJSON() { executed++; return 'changed'; } };
  const cyclic = {}; cyclic.self = cyclic;
  const array = [1]; array.extra = 2;
  const symbolKey = { [Symbol('a')]: 1 };
  const hidden = Object.defineProperty({}, 'hidden', { value: 1 });
  for (const value of [undefined, NaN, Infinity, 1n, Symbol('a'), () => 1, new Date(), new Map(), Array(2), array, cyclic, accessor, hook, symbolKey, hidden]) {
    assert.throws(() => store.set(scope, 'a', value), code('INVALID_VALUE'));
  }
  assert.equal(executed, 0);
  assert.equal(storage.writes, 0);
  const shared = { n: 1 };
  assert.deepEqual(store.set(scope, 'a', [shared, shared]).values.a, [{ n: 1 }, { n: 1 }]);
});

test('invalid revisions and ambiguous deletions fail without writes', () => {
  const { store, storage } = fixture();
  for (const revision of [-1, 0.5, NaN, Infinity, '0', Number.MAX_SAFE_INTEGER + 1]) {
    assert.throws(() => store.transact(scope, revision), code('INVALID_REVISION'));
  }
  assert.throws(() => store.transact(scope, 0, { a: 1 }, ['a']), code('INVALID_TRANSACTION'));
  assert.throws(() => store.transact(scope, 0, {}, ['a', 'a']), code('INVALID_TRANSACTION'));
  assert.throws(() => store.transact(scope, 0, {}, 'a'), code('INVALID_TRANSACTION'));
  assert.throws(() => store.transact(scope, 0, null), code('INVALID_VALUE'));
  assert.equal(storage.writes, 0);
});

test('value bytes, whole-scope bytes and key count have independent UTF-8 limits', () => {
  const valueLimit = fixture({ limits: { maxValueBytes: 7 } });
  valueLimit.store.set(scope, 'a', '中'); // JSON引号2字节 + 中3字节。
  assert.throws(() => valueLimit.store.set(scope, 'a', '中文'), code('LIMIT_EXCEEDED'));
  assert.equal(valueLimit.store.read(scope, 'a'), '中');
  const scopeLimit = fixture({ limits: { maxScopeBytes: 15 } });
  scopeLimit.store.set(scope, 'a', 1);
  assert.throws(() => scopeLimit.store.set(scope, 'second', 2), code('LIMIT_EXCEEDED'));
  const keyLimit = fixture({ limits: { maxKeys: 1 } });
  keyLimit.store.set(scope, 'a', 1);
  assert.throws(() => keyLimit.store.set(scope, 'b', 2), code('LIMIT_EXCEEDED'));
  assert.deepEqual(keyLimit.store.transact(scope, 1, { b: 2 }, ['a']), { revision: 2, values: { b: 2 } });
});

test('global bytes and namespace count cannot silently evict previous task data', () => {
  const globalLimit = fixture({ limits: { maxTotalBytes: 145 } });
  globalLimit.store.set(scope, 'a', 1);
  assert.throws(() => globalLimit.store.set({ pluginId: 'other' }, 'b', 2), code('LIMIT_EXCEEDED'));
  assert.deepEqual(globalLimit.store.snapshot(scope), { revision: 1, values: { a: 1 } });
  const scopeLimit = fixture({ limits: { maxScopes: 1 } });
  scopeLimit.store.set(scope, 'a', 1);
  assert.throws(() => scopeLimit.store.transact({ pluginId: 'other' }, 0), code('LIMIT_EXCEEDED'));
  assert.equal(scopeLimit.store.snapshot(scope).revision, 1);
});

test('depth and node limits apply to the entire resulting scope tree', () => {
  const deep = fixture({ limits: { maxDepth: 2 } });
  deep.store.set(scope, 'a', { b: 1 });
  assert.throws(() => deep.store.set(scope, 'a', { b: { c: 1 } }), code('LIMIT_EXCEEDED'));
  const nodes = fixture({ limits: { maxNodes: 4 } });
  nodes.store.set(scope, 'a', [1, 2]); // 根、数组、两个数，共4节点。
  assert.throws(() => nodes.store.set(scope, 'b', 3), code('LIMIT_EXCEEDED'));
  assert.equal(nodes.store.snapshot(scope).revision, 1);
});

test('revision exhaustion rejects rather than overflowing or resetting', () => {
  const { data, store, storage } = fixture();
  data.set(PLUGIN_DATA_STORAGE_KEY, JSON.stringify({ version: 1, scopes: [{ ...scope, revision: Number.MAX_SAFE_INTEGER, values: { a: 1 } }] }));
  assert.throws(() => store.transact(scope, Number.MAX_SAFE_INTEGER, { a: 2 }), code('LIMIT_EXCEEDED'));
  assert.equal(store.snapshot(scope).revision, Number.MAX_SAFE_INTEGER);
  assert.equal(storage.writes, 0);
});

test('a reentrant adapter cannot interleave writes inside one store instance', () => {
  const { store, storage } = fixture();
  const write = storage.setItem;
  storage.setItem = function (name, value) {
    assert.throws(() => store.set(scope, 'intruder', true), code('BUSY'));
    write.call(this, name, value);
  };
  assert.deepEqual(store.set(scope, 'owner', true), { revision: 1, values: { owner: true } });
});

test('unrelated Storage keys stay untouched and sequential recreated stores read durable state', () => {
  const { store, storage, data } = fixture();
  data.set('codexui.scripts.v1', 'legacy scripts');
  data.set('other', 'not plugin data');
  store.set(scope, 'first', 1);
  const second = createPluginData(storage);
  second.transact(scope, 1, { next: 2 });
  // 仅证明顺序操作重新读取持久化值，不声称跨标签原子性。
  assert.equal(store.snapshot(scope).revision, 2);
  assert.equal(data.get('codexui.scripts.v1'), 'legacy scripts');
  assert.equal(data.get('other'), 'not plugin data');
});

test('configuration limits are explicit positive integers', () => {
  const { storage } = fixture();
  assert.equal(PLUGIN_DATA_LIMITS.maxKeys, 256);
  assert.equal(Object.isFrozen(PLUGIN_DATA_LIMITS), true);
  for (const limits of [{ maxKeys: 0 }, { unknown: 1 }, { maxDepth: 1.5 }]) {
    assert.throws(() => createPluginData(storage, { limits }), code('INVALID_OPTIONS'));
  }
});
