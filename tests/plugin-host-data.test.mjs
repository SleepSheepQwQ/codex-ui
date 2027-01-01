import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createHost, scriptDataBinding } from '../public/host.js';
import { PLUGIN_DATA_STORAGE_KEY } from '../public/plugin-data.js';

function fixture() {
  const values = new Map();
  const storage = {
    getItem: key => values.get(key) ?? null,
    setItem: (key, value) => { values.set(key, value); },
  };
  const bridge = {
    state: { threadId: 'A' },
    call() { throw new Error('离线存储测试不能调用后端'); },
  };
  return { values, storage, bridge, host: createHost(bridge, { storage }) };
}

async function run(host, code, binding = { pluginId: 'one' }, label = '同名插件') {
  const result = await host.run(code, label, null, binding);
  assert.equal(result.ok, true, result.error);
  return result.value;
}

test('宿主按稳定插件ID隔离；同名不共享，改名不丢数据', async () => {
  const { host } = fixture();
  await run(host, 'api.set("progress", 3);');
  assert.equal(await run(host, 'return api.get("progress");', { pluginId: 'two' }), null);
  assert.equal(await run(host, 'return api.get("progress");', { pluginId: 'one' }, '改名'), 3);
});

test('注册脚本缺失或重复标识时拒绝绑定，不静默共用临时空间', () => {
  for (const scripts of [[{ code: '' }], [{ id: 'same' }, { id: 'same' }], [{ id: ' ' }]]) {
    assert.throws(() => scriptDataBinding(scripts[0], scripts), /标识缺失或重复/);
  }
  assert.deepEqual(scriptDataBinding({ id: 'one' }, [{ id: 'one' }]), { pluginId: 'one' });
});

test('任务空间和默认空间互不回退；切换聊天焦点不切换任务数据', async () => {
  const { host, bridge } = fixture();
  const first = { pluginId: 'one', taskId: 'task-1' };
  const second = { pluginId: 'one', taskId: 'task-2' };
  await run(host, 'api.set("progress", 7);', first);
  bridge.state.threadId = 'B';
  assert.equal(await run(host, 'return api.get("progress");', first), 7);
  assert.equal(await run(host, 'return api.get("progress");', second), null);
  assert.equal(await run(host, 'return api.get("progress");'), null);
  assert.equal((await host.run('return api.get("progress");')).value, null);
});

test('换宿主后重载数据；对象和数组不保留调用者别名', async () => {
  const { host, bridge, storage } = fixture();
  assert.deepEqual(await run(host, `
    var value = {nested: {text: "true"}, rows: [1, 2]};
    api.set("value", value);
    value.nested.text = "changed";
    value.rows.push(3);
    var copy = api.get("value");
    copy.nested.text = "other";
    copy.rows.push(4);
    return [api.get("value").nested.text, api.get("value").rows.length];
  `), ['true', 2]);
  const next = createHost(bridge, { storage });
  assert.equal(await run(next, 'return api.get("value").nested.text;'), 'true');
});

test('脚本事务一次提交多键与删键；旧版本冲突不覆盖已提交值', async () => {
  const { host } = fixture();
  assert.deepEqual(await run(host, `
    api.set("obsolete", "old");
    var before = api.snapshot();
    var after = api.transact(before.revision, {status: "claimed", owner: "worker"}, ["obsolete"]);
    return [after.revision, after.values.status, after.values.owner, api.get("obsolete")];
  `), [2, 'claimed', 'worker', null]);
  const conflict = await host.run('api.transact(1, {owner: "late"});', 'one', null, { pluginId: 'one' });
  assert.equal(conflict.ok, false);
  assert.equal(await run(host, 'return api.get("owner");'), 'worker');
});

test('两个执行者竞争同版本事务只能提交一次', async () => {
  const { host } = fixture();
  const code = 'var before = api.snapshot(); await api.sleep(0); return api.transact(before.revision, {owner: "worker"}).revision;';
  const results = await Promise.all([1, 2].map(() => host.run(code, 'one', null, { pluginId: 'one' })));
  assert.equal(results.filter(result => result.ok).length, 1);
  assert.equal(await run(host, 'return api.snapshot().revision;'), 1);
});

test('损坏或拒绝访问的存储不阻止普通脚本，且数据操作失败不降级', async () => {
  const { host, values } = fixture();
  values.set(PLUGIN_DATA_STORAGE_KEY, '{bad');
  assert.equal(await run(host, 'return 7;'), 7);
  assert.equal((await host.run('api.set("progress", 1);')).ok, false);
  assert.equal(values.get(PLUGIN_DATA_STORAGE_KEY), '{bad');
  const unavailable = createHost({ state: {} }, { storage: {
    getItem() { throw new Error('denied'); }, setItem() { throw new Error('denied'); },
  } });
  assert.equal(await run(unavailable, 'return 8;'), 8);
  assert.equal((await unavailable.run('return api.get("progress");')).ok, false);
});

test('断线后的旧执行作用域不能提交持久化数据', async () => {
  const { host } = fixture();
  const pending = host.run('await api.sleep(0); api.set("progress", 1);', 'one', null, { pluginId: 'one' });
  host.disconnect();
  assert.equal((await pending).ok, false);
  assert.equal(await run(host, 'return api.get("progress");'), null);
});
