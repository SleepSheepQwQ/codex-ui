import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { setImmediate as nextTurn } from 'node:timers/promises';

// Wiring tests only: this small DOM does not implement layout, native form
// validation, focus, or browser event propagation. The real HTML supplies the
// form names/IDs, and the real page/client modules handle every tested action.
class Element {
  constructor(tagName) {
    this.tagName = tagName.toUpperCase();
    this.children = [];
    this.parentNode = null;
    this.attributes = new Map();
    this._text = '';
    this.value = '';
    this.checked = false;
    this.disabled = false;
    this.hidden = false;
    this.className = '';
  }
  setAttribute(name, value) {
    this.attributes.set(name, String(value));
    if (['id', 'name', 'type', 'value', 'class'].includes(name)) {
      this[name === 'class' ? 'className' : name] = String(value);
    }
    if (['hidden', 'disabled', 'checked'].includes(name)) this[name] = true;
  }
  get textContent() { return this._text + this.children.map(child => child.textContent).join(''); }
  set textContent(value) { this.replaceChildren(); this._text = String(value); }
  set innerHTML(_) { throw new Error('任务页面不能将动态内容写入 innerHTML'); }
  insertAdjacentHTML() { throw new Error('任务页面不能将动态内容作为 HTML 插入'); }
  append(...children) {
    for (const child of children) {
      child.remove();
      child.parentNode = this;
      this.children.push(child);
    }
  }
  remove() {
    if (this.parentNode) {
      this.parentNode.children = this.parentNode.children.filter(child => child !== this);
      this.parentNode = null;
    }
  }
  replaceChildren(...children) {
    for (const child of this.children) child.parentNode = null;
    this.children = [];
    this._text = '';
    this.append(...children);
  }
  querySelectorAll(selector) {
    const result = [];
    const matches = node => selector.startsWith('#') ? node.id === selector.slice(1)
      : selector.startsWith('[') ? node.attributes.has(selector.slice(1, -1))
        : node.tagName === selector.toUpperCase();
    const walk = node => {
      for (const child of node.children) {
        if (matches(child)) result.push(child);
        walk(child);
      }
    };
    walk(this);
    return result;
  }
  querySelector(selector) { return this.querySelectorAll(selector)[0] ?? null; }
  get elements() {
    return { namedItem: name => {
      const walk = node => {
        for (const child of node.children) {
          if (child.name === name) return child;
          const nested = walk(child);
          if (nested) return nested;
        }
        return null;
      };
      return walk(this);
    } };
  }
}

function documentFromHtml(html) {
  const root = new Element('document');
  const stack = [root];
  const voidTags = new Set(['input', 'meta', 'link', 'br', 'hr', 'img']);
  for (const token of html.matchAll(/<!--[\s\S]*?-->|<![^>]*>|<\/?[a-z][^>]*>|[^<]+/giu)) {
    const text = token[0];
    if (text.startsWith('<!')) continue;
    if (text.startsWith('</')) { stack.pop(); continue; }
    if (text.startsWith('<')) {
      const [, tag, attributes] = text.match(/^<([a-z][\w-]*)([\s\S]*?)>$/iu);
      const node = new Element(tag);
      for (const attr of attributes.matchAll(/([^\s=/>]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/gu)) {
        node.setAttribute(attr[1], attr[2] ?? attr[3] ?? attr[4] ?? '');
      }
      stack.at(-1).append(node);
      if (!voidTags.has(tag.toLowerCase())) stack.push(node);
    } else {
      const node = new Element('#text'); node.textContent = text;
      stack.at(-1).append(node);
    }
  }
  return {
    body: root.querySelector('body'),
    createElement: tag => new Element(tag),
    createTextNode: text => { const node = new Element('#text'); node.textContent = text; return node; },
    getElementById: id => root.querySelector(`#${id}`),
    querySelectorAll: selector => root.querySelectorAll(selector),
  };
}

const makeTask = (overrides = {}) => ({
  id: 'root', title: '根任务', requirements: '保留原始要求', status: 'ready',
  progress: 0, depth: 0, parentId: null, dependencies: [],
  acceptance: ['运行测试', '独立验收'], acceptanceChecks: [false, false],
  claim: null, reports: [], evidence: [], review: null,
  ...overrides,
});
const snapshot = (revision = 0, tasks = []) => ({ revision, board: { tasks, audit: [] } });
const response = body => ({ ok: true, json: async () => structuredClone(body) });
let importSequence = 0;

async function harness(t, initial) {
  const html = await readFile(new URL('../public/tasks.html', import.meta.url), 'utf8');
  const document = documentFromHtml(html);
  const requests = [];
  const replies = [initial];
  const originals = new Map(['document', 'window', 'fetch'].map(name => [name, Object.getOwnPropertyDescriptor(globalThis, name)]));
  t.after(() => {
    for (const [name, descriptor] of originals) {
      if (descriptor) Object.defineProperty(globalThis, name, descriptor);
      else delete globalThis[name];
    }
  });
  globalThis.document = document;
  globalThis.window = { confirm: () => true };
  globalThis.fetch = async (url, options) => {
    requests.push({ url, ...options });
    assert.ok(replies.length, `意外请求：${url}`);
    const reply = replies.shift();
    if (reply instanceof Error) throw reply;
    return typeof reply === 'function' ? reply() : response(reply);
  };
  await import(new URL(`../public/tasks-page.js?test=${++importSequence}`, import.meta.url));
  const flush = async () => { await nextTurn(); await nextTurn(); };
  await flush();
  const byId = id => {
    const node = document.getElementById(id);
    assert.ok(node, `HTML 缺少 #${id}`);
    return node;
  };
  const set = (id, values) => {
    for (const [name, value] of Object.entries(values)) {
      const input = byId(id).elements.namedItem(name);
      assert.ok(input, `HTML 缺少 ${id}.${name}`);
      input.value = String(value);
    }
  };
  const button = (id, value) => byId(id).querySelectorAll('button').find(node => node.value === value);
  const click = async node => {
    assert.equal(node.disabled, false, '不能点击禁用按钮');
    node.onclick(); await flush();
  };
  const submit = async (id, action) => {
    const form = byId(id);
    const submitter = action ? button(id, action) : form.querySelector('button');
    assert.ok(submitter, `缺少 ${id} 的 ${action ?? '默认'} 提交按钮`);
    assert.equal(submitter.disabled, false, '不能提交禁用按钮');
    let prevented = false;
    form.onsubmit({ currentTarget: form, submitter, preventDefault() { prevented = true; } });
    assert.equal(prevented, true);
    await flush();
  };
  return { document, requests, replies, flush, byId, set, button, click, submit,
    command: () => JSON.parse(requests.at(-1).body),
    mutations: () => document.querySelectorAll('[data-mutation]'),
  };
}

test('加载只 GET 读取，不自动派发；归档任务只进入归档栏', async t => {
  let resolveInitial;
  const h = await harness(t, () => new Promise(resolve => { resolveInitial = resolve; }));
  assert.equal(h.requests.length, 1);
  assert.equal(h.requests[0].url, '/api/tasks');
  assert.equal(h.requests[0].method ?? 'GET', 'GET');
  assert.equal(h.requests[0].credentials, 'same-origin');
  assert.equal(h.requests[0].cache, 'no-store');
  assert.ok(h.mutations().every(button => button.disabled));
  resolveInitial(response(snapshot(4, [makeTask(), makeTask({ id: 'done', title: '归档项', status: 'archived' })])));
  await h.flush();
  assert.equal(h.requests.length, 1);
  assert.equal(h.byId('selected').hidden, true);
  assert.equal(h.byId('active').querySelectorAll('button').length, 1);
  assert.match(h.byId('active').textContent, /根任务/u);
  assert.doesNotMatch(h.byId('active').textContent, /归档项/u);
  assert.match(h.byId('archived').textContent, /归档项/u);
  assert.equal(h.byId('export').disabled, false);
});

test('发布从真实表单构建 payload，并带最后读取的 expectedRevision', async t => {
  const h = await harness(t, snapshot(12));
  h.set('publish', { id: ' child ', title: ' 子任务 ', requirements: ' 原要求 ',
    acceptance: ' 测试通过 \n\n 复核通过 ', dependencies: 'dep-a\r\n dep-b ',
    priority: '-3', parentId: ' root ', allowThirdLevelReason: ' 必须拆解 ' });
  h.replies.push(snapshot(13, [makeTask({ id: 'child' })]));
  await h.submit('publish');
  assert.equal(h.requests.length, 2);
  assert.equal(h.requests[1].url, '/api/tasks/command');
  assert.equal(h.requests[1].method, 'POST');
  assert.equal(h.requests[1].headers['content-type'], 'application/json');
  assert.deepEqual(h.command(), { command: 'publish', expectedRevision: 12, args: [{
    id: 'child', title: '子任务', requirements: '原要求', acceptance: ['测试通过', '复核通过'],
    dependencies: ['dep-a', 'dep-b'], priority: -3, parentId: 'root', allowThirdLevelReason: '必须拆解',
  }] });
  assert.match(h.byId('status').textContent, /版本 13/u);
});

test('选中任务后领取、汇报、提交及独立验收使用更新的版本和领取令牌', async t => {
  const root = makeTask();
  const h = await harness(t, snapshot(20, [root]));
  await h.click(h.byId('active').querySelector('button'));
  assert.equal(h.byId('selected').hidden, false);
  assert.equal(h.button('worker', 'claim').disabled, false);
  assert.equal(h.button('worker', 'report').disabled, true);
  assert.equal(h.button('review', 'accept').disabled, true);
  h.set('worker', { agentId: 'worker-a', sessionId: 'session-a' });
  const claimed = makeTask({ status: 'claimed', claim: { agentId: 'worker-a', sessionId: 'session-a', token: 7 } });
  h.replies.push(snapshot(21, [claimed]));
  await h.submit('worker', 'claim');
  assert.deepEqual(h.command(), { command: 'claim', expectedRevision: 20,
    args: ['root', { agentId: 'worker-a', sessionId: 'session-a' }] });
  assert.equal(h.button('worker', 'claim').disabled, true);
  assert.equal(h.button('worker', 'report').disabled, false);
  h.set('worker', { progress: '75.5', note: ' 完成主要实现 ', evidence: ' 测试日志 \n\n 复核记录 ' });
  const checks = h.byId('checks').querySelectorAll('input');
  checks[0].checked = true;
  checks[1].checked = true;
  h.replies.push(snapshot(22, [{ ...claimed, progress: 75.5, acceptanceChecks: [true, true] }]));
  await h.submit('worker', 'report');
  assert.deepEqual(h.command(), { command: 'report', expectedRevision: 21, args: ['root', {
    agentId: 'worker-a', claimToken: 7, progress: 75.5, note: '完成主要实现',
    evidence: ['测试日志', '复核记录'], acceptanceChecks: [true, true],
  }] });
  const pending = { ...claimed, status: 'pending_review', progress: 100, acceptanceChecks: [true, true] };
  h.replies.push(snapshot(23, [pending]));
  await h.submit('worker', 'submit');
  assert.deepEqual(h.command(), { command: 'submit', expectedRevision: 22,
    args: ['root', { agentId: 'worker-a', claimToken: 7 }] });
  assert.equal(h.button('worker', 'report').disabled, true);
  assert.equal(h.button('review', 'accept').disabled, false);
  assert.match(h.byId('active').textContent, /待验收/u);
  h.set('review', { reviewerId: 'reviewer-b', note: ' 独立测试通过 ' });
  h.replies.push(snapshot(24, [{ ...pending, status: 'archived' }]));
  await h.submit('review', 'accept');
  assert.deepEqual(h.command(), { command: 'review', expectedRevision: 23,
    args: ['root', { accepted: true, note: '独立测试通过', reviewerId: 'reviewer-b' }] });
  assert.equal(h.byId('active').querySelectorAll('button').length, 0);
  assert.equal(h.byId('archived').querySelectorAll('button').length, 1);
  assert.equal(h.button('review', 'accept').disabled, true);
});

test('驳回验收发出 accepted=false，不伪装为归档', async t => {
  const pending = makeTask({ status: 'pending_review', progress: 100 });
  const h = await harness(t, snapshot(2, [pending]));
  await h.click(h.byId('active').querySelector('button'));
  h.set('review', { reviewerId: 'independent', note: ' 缺少证据 ' });
  h.replies.push(snapshot(3, [makeTask()]));
  await h.submit('review', 'reject');
  assert.deepEqual(h.command(), { command: 'review', expectedRevision: 2,
    args: ['root', { accepted: false, note: '缺少证据', reviewerId: 'independent' }] });
  assert.equal(h.byId('archived').querySelectorAll('button').length, 0);
});

test('失败后所有写按钮保持禁用，刷新失败仍禁用，成功刷新后才用新版本写入', async t => {
  const h = await harness(t, snapshot(3, [makeTask()]));
  await h.click(h.byId('active').querySelector('button'));
  h.set('worker', { agentId: 'worker', sessionId: 'session' });
  h.replies.push(() => ({ ok: false, json: async () => ({ error: { code: 'REVISION_CONFLICT', message: '版本冲突' } }) }));
  await h.submit('worker', 'claim');
  assert.ok(h.mutations().every(button => button.disabled));
  assert.equal(h.byId('refresh').disabled, false);
  assert.match(h.byId('status').textContent, /版本冲突.*刷新核对/u);
  assert.equal(h.requests.length, 2, '失败不能自动重试或自动刷新');
  h.replies.push(new Error('网络中断'));
  await h.click(h.byId('refresh'));
  assert.ok(h.mutations().every(button => button.disabled));
  h.replies.push(snapshot(9, [makeTask()]));
  await h.click(h.byId('refresh'));
  assert.equal(h.button('worker', 'claim').disabled, false);
  h.replies.push(snapshot(10, [makeTask({ status: 'claimed', claim: { token: 2, agentId: 'worker', sessionId: 'session' } })]));
  await h.submit('worker', 'claim');
  assert.equal(h.command().expectedRevision, 9);
  assert.equal(h.requests.length, 5);
});

test('任务文字通过 textContent/textNode 显示，不把要求、证据或标题解释成 HTML', async t => {
  const hostile = '<img src=x onerror="alert(1)"><script>bad()</script>';
  const item = makeTask({ id: 'unsafe', title: hostile, requirements: hostile,
    acceptance: [hostile], acceptanceChecks: [false], evidence: [hostile],
    reports: [{ note: hostile }] });
  const data = snapshot(1, [item]);
  data.board.audit.push({ taskId: 'unsafe', note: hostile });
  const h = await harness(t, data);
  assert.ok(h.byId('active').textContent.includes(hostile));
  await h.click(h.byId('active').querySelector('button'));
  assert.ok(h.byId('task-title').textContent.includes(hostile));
  assert.ok(h.byId('task-detail').textContent.includes(hostile));
  assert.ok(h.byId('checks').textContent.includes(hostile));
  assert.ok(h.byId('history').textContent.includes('<script>bad()</script>'));
  assert.equal(h.byId('selected').querySelectorAll('img').length, 0);
  assert.equal(h.byId('selected').querySelectorAll('script').length, 0);
  assert.equal(h.byId('checks').querySelectorAll('input').length, 1);
});

test('显式刷新保留尚未发布的所有草稿字段，且只发出 GET', async t => {
  const h = await harness(t, snapshot(0));
  const draft = { id: 'draft', title: '未发布', requirements: ' 不应被 trim 后回写 ',
    acceptance: 'a\nb', dependencies: 'x\ny', priority: '2', parentId: 'root',
    allowThirdLevelReason: '保留原始输入' };
  h.set('publish', draft);
  h.replies.push(snapshot(1, [makeTask()]));
  await h.click(h.byId('refresh'));
  for (const [name, value] of Object.entries(draft)) {
    assert.equal(h.byId('publish').elements.namedItem(name).value, value, `草稿 ${name} 应保留`);
  }
  assert.equal(h.requests.length, 2);
  assert.ok(h.requests.every(request => request.url === '/api/tasks' && !request.body));
});
