// Headless smoke test of the settings UI: builds a minimal DOM, imports the real
// app.js module graph, opens the settings page, edits a script, runs it.
// Uses only what the modules actually touch, so a missing wiring shows up as a throw.

class ClassList {
  constructor(node) { this.node = node; this.set = new Set(); }
  add(...c) { c.forEach((x) => this.set.add(x)); this.sync(); }
  remove(...c) { c.forEach((x) => this.set.delete(x)); this.sync(); }
  toggle(c, on) { if (on === undefined) on = !this.set.has(c); on ? this.set.add(c) : this.set.delete(c); this.sync(); }
  contains(c) { return this.set.has(c); }
  sync() { this.node._class = [...this.set].join(' '); }
}

class Node {
  constructor(tag) {
    this.tagName = String(tag).toUpperCase();
    this.children = [];
    this.parentNode = null;
    this._class = '';
    this.classList = new ClassList(this);
    this.style = {};
    this.dataset = {};
    this._text = '';
    this._html = '';
    this.hidden = false;
    this.disabled = false;
    this.value = '';
    this.checked = false;
    this.selected = false;
    this.rows = 0;
    this.spellcheck = true;
    this.type = '';
    this.title = '';
    this.scrollTop = 0;
    this.scrollHeight = 0;
    this.listeners = new Map();
    this.id = '';
  }
  get className() { return this._class; }
  set className(v) { this._class = v; this.classList.set = new Set(String(v).split(/\s+/).filter(Boolean)); }
  get textContent() { return this._text; }
  set textContent(v) { this._text = String(v); this.children = []; }
  get innerHTML() { return this._html; }
  set innerHTML(v) { this._html = String(v); if (v === '') this.children = []; }
  appendChild(c) { c.remove(); c.parentNode = this; this.children.push(c); return c; }
  append(...cs) { cs.forEach((c) => this.appendChild(c)); }
  remove() { if (this.parentNode) this.parentNode.children = this.parentNode.children.filter((c) => c !== this); }
  addEventListener(t, fn) { if (!this.listeners.has(t)) this.listeners.set(t, []); this.listeners.get(t).push(fn); }
  dispatch(t, ev) { (this.listeners.get(t) || []).forEach((fn) => fn(ev)); }
  querySelector(sel) { return queryAll(this, sel)[0] || null; }
  querySelectorAll(sel) { return queryAll(this, sel); }
  setAttribute(k, v) { this[k] = v; }
  focus() {}
  select() {}
  scrollIntoView() {}
  get firstChild() { return this.children[0] || null; }
}

function matches(node, sel) {
  if (sel.startsWith('#')) return node.id === sel.slice(1);
  if (sel.startsWith('.')) return node.classList.contains(sel.slice(1));
  const m = sel.match(/^([a-z]+)?(?:#([\w-]+))?(?:\.([\w-]+))?$/i);
  if (m) {
    if (m[1] && node.tagName !== m[1].toUpperCase()) return false;
    if (m[2] && node.id !== m[2]) return false;
    if (m[3] && !node.classList.contains(m[3])) return false;
    return true;
  }
  // descendant like "#stream .empty"
  const parts = sel.split(/\s+/);
  if (parts.length === 2) {
    if (!matches(node, parts[1])) return false;
    for (let p = node.parentNode; p; p = p.parentNode) if (matches(p, parts[0])) return true;
    return false;
  }
  return false;
}

function queryAll(root, sel) {
  const out = [];
  const walk = (n) => { for (const c of n.children) { if (matches(c, sel)) out.push(c); walk(c); } };
  walk(root);
  return out;
}

const document = {
  createElement: (t) => new Node(t),
  body: new Node('body'),
  _byId: new Map(),
  getElementById(id) { return this._byId.get(id) || queryAll(this.body, '#' + id)[0] || null; },
  querySelector(sel) { return queryAll(this.body, sel)[0] || null; },
  querySelectorAll(sel) { return queryAll(this.body, sel); },
  addEventListener() {},
};

// Pre-build the static markup app.js expects (mirrors public/index.html ids).
const app = new Node('div'); app.id = 'app';
document.body.appendChild(app);
document._byId.set('app', app);
for (const id of ['dot', 'status', 'modelLabel', 'effortLabel', 'modelBtn', 'effortBtn', 'menuBtn',
  'menu', 'picker', 'pickerTitle', 'pickerList', 'stream', 'jump', 'input', 'send', 'hint', 'toast']) {
  const n = new Node(id === 'input' ? 'textarea' : 'div');
  n.id = id;
  app.appendChild(n);
  document._byId.set(id, n);
}

const store = new Map();
const windowObj = {
  listeners: new Map(),
  addEventListener(t, fn) { if (!this.listeners.has(t)) this.listeners.set(t, []); this.listeners.get(t).push(fn); },
  dispatchEvent(ev) { (this.listeners.get(ev.type) || []).forEach((fn) => fn(ev)); return true; },
  localStorage: {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => { store.set(k, String(v)); },
    removeItem: (k) => store.delete(k),
  },
  location: { protocol: 'http:', host: '127.0.0.1:8787', reload() {} },
  matchMedia: () => ({ matches: false, addEventListener() {} }),
  setTimeout, clearTimeout, setInterval, clearInterval,
  CustomEvent: class { constructor(type, init) { this.type = type; this.detail = init?.detail; } },
};

globalThis.document = document;
globalThis.window = windowObj;
globalThis.localStorage = windowObj.localStorage;
globalThis.location = windowObj.location;
globalThis.CustomEvent = windowObj.CustomEvent;
let socket;
globalThis.WebSocket = class { constructor() { socket = this; this.readyState = 0; } send() {} close() {} };
globalThis.requestAnimationFrame = (fn) => setTimeout(fn, 0);
Object.defineProperty(globalThis, 'navigator', { value: { userAgent: 'node' }, configurable: true });
globalThis.fetch = async () => ({ ok: true, json: async () => ({}), text: async () => '' });

const base = new URL('../public/', import.meta.url).href;
await import(base + 'app.js');
const { openSettings } = await import(base + 'settings.js');

let fail = 0;
const check = (name, cond, extra = '') => {
  if (cond) console.log('ok  ', name, extra);
  else { fail++; console.log('FAIL', name, extra); }
};

check('codexScripts exposed', !!windowObj.codexScripts);
const scripts = windowObj.codexScripts.list();
check('default scripts loaded', scripts.length === 4, scripts.map((s) => s.id).join(','));
check('all default scripts parse', scripts.every((s) => windowObj.codexScripts.check(s.code).ok));

openSettings();
const panel = document.getElementById('settings');
check('settings panel created', !!panel);
check('number grid rendered', queryAll(panel, '.num').length >= 9, `${queryAll(panel, '.num').length} cells`);
check('script rows rendered', queryAll(panel, '.script-row').length === 4);
check('api reference present', queryAll(panel, '.api-ref').length === 1);

// click the first script -> editor appears
const firstRow = queryAll(panel, '.script-main')[0];
firstRow.onclick();
const ta = queryAll(panel, 'textarea')[0];
check('editor opened with code', !!ta && ta.value.includes('ctx.window'), ta ? ta.value.slice(0, 30) : 'none');
const status = queryAll(panel, '.code-status')[0];
check('syntax status ok', status && status.textContent === '语法通过', status?.textContent);

// type invalid code -> status flips, and it is persisted
ta.value = 'var a = ;';
ta.oninput();
check('bad syntax reported', status.classList.contains('bad'), status.textContent);
check('edit persisted', windowObj.codexScripts.list()[0].code === 'var a = ;');

// restore valid code and run it through the real host (no usage yet -> graceful null)
ta.value = 'return 6 * 7;';
ta.oninput();
const runBtn = queryAll(panel, '.mini').find((b) => b.textContent === '运行一次');
await runBtn.onclick();
check('run returns value', status.textContent.includes('42'), status.textContent);

// toggle enable on a script
const toggle = queryAll(panel, 'input')[0];
const before = windowObj.codexScripts.list()[0].enabled;
toggle.checked = !before;
toggle.onchange();
check('enable toggle persisted', windowObj.codexScripts.list()[0].enabled === !before);

// delete a script
const delBtns = queryAll(panel, '.danger');
const delBtn = delBtns[delBtns.length - 1];
delBtn.onclick();
check('delete removes script', windowObj.codexScripts.list().length === 3);

// reset restores built-ins
const resetBtn = queryAll(panel, '.mini').find((b) => b.textContent === '恢复内置');
resetBtn.onclick();
check('reset restores 4 scripts', windowObj.codexScripts.list().length === 4);

// Exercise actual routing, not just the standalone event journal.
const ui = windowObj.codexScripts;
const scriptResults = [];
windowObj.addEventListener('script-ran', event => scriptResults.push(event.detail.result));
let eventSequence = 0;
const notify = (method, params, replay = false, eventId = `smoke:${++eventSequence}`) =>
  socket.onmessage({ data: JSON.stringify({ type: 'note', method, params, replay, eventId }) });
const ctx = ui.host.globals.ctx;
ui.save([{ id: 'counter', name: 'counter', trigger: 'turn/completed', enabled: true,
  code: 'api.set("count", (api.get("count") || 0) + 1);' }]);
ui.adoptThread('A');
notify('turn/completed', { threadId: 'A', turn: { id: 'old' } }, true);
notify('turn/started', { threadId: 'A', turn: { id: 'a' } });
notify('thread/started', { thread: { id: 'B' } });
notify('thread/tokenUsage/updated', { threadId: 'B', tokenUsage: { last: { inputTokens: 77 } } });
notify('turn/completed', { threadId: 'B', turn: { id: 'b', items: [{ type: 'agentMessage', text: 'B' }] } });
check('background notes do not change selection or status', ctx.threadId === 'A' && ctx.turnId === 'a');
check('background text and usage isolated', ctx.lastAgentText === null && ctx.used === 0);
const completed = { threadId: 'A', turn: { id: 'a' } };
notify('turn/completed', completed);
notify('turn/completed', completed);
await new Promise(resolve => setImmediate(resolve));
check('only one live foreground trigger',
  (await ui.host.run('return api.get("count");', 'counter', null, { pluginId: 'counter' })).value === 1);
check('foreground trigger really completed successfully', scriptResults.length === 1 && scriptResults[0].ok);
ui.adoptThread('B');
check('switching selects background data', ctx.lastAgentText === 'B' && ctx.used === 77 && ctx.turns === 1);

ui.save([]);
ui.save([{ name: '缺少标识', code: 'api.set("bad", 1);' }]);
check('missing script identity cannot use ad-hoc storage', !(await ui.run(ui.list()[0])).ok);
ui.save([{ id: 'duplicate', code: 'api.set("bad", 1);' }, { id: 'duplicate', code: 'return 1;' }]);
check('duplicate script identities cannot run', !(await ui.run(ui.list()[0])).ok);
ui.save([]);
const selectedStream = () => queryAll(document.getElementById('stream'), '.session-stream').find(n => !n.hidden);
ui.adoptThread('render-A');
notify('item/completed', { threadId: 'render-A', turnId: 'ra', item: { id: 'shared', type: 'agentMessage', text: 'visible-A' } });
notify('item/completed', { threadId: 'render-B', turnId: 'rb', item: { id: 'shared', type: 'agentMessage', text: 'background-B' } });
const text = () => queryAll(selectedStream(), '.body').map(n => n.innerHTML).join('');
check('background render does not paint selection', text().includes('visible-A') && !text().includes('background-B'));
ui.adoptThread('render-B');
check('switch restores background transcript and isolates item IDs', text().includes('background-B') && !text().includes('visible-A'));
ui.adoptThread('render-A');
check('switch back retains existing transcript', text().includes('visible-A'));

const approval = { type: 'request', id: 888, backendId: 'backend:1', method: 'item/commandExecution/requestApproval',
  params: { threadId: 'render-B', turnId: 'rb', command: 'B-command' } };
socket.onmessage({ data: JSON.stringify(approval) });
socket.onmessage({ data: JSON.stringify(approval) });
check('background approval never appears in selected conversation', queryAll(selectedStream(), '.approval').length === 0);
ui.adoptThread('render-B');
const approvals = queryAll(selectedStream(), '.approval');
check('background approval restored once with explicit source', approvals.length === 1 && queryAll(approvals[0], '.source')[0].textContent.includes('render-B'));

ui.adoptThread('replay-R');
notify('turn/started', { threadId: 'replay-R', turn: { id: 'rr' } });
const delta = { threadId: 'replay-R', turnId: 'rr', itemId: 'ir', delta: 'hello' };
notify('item/agentMessage/delta', delta, false, 'bridge-one:100');
ui.host.disconnect();
notify('item/agentMessage/delta', delta, true, 'bridge-one:100');
check('reconnect replay does not duplicate an already rendered delta', text() === '<p>hello</p>');
notify('item/agentMessage/delta', delta, false, 'bridge-one:101');
check('identical live deltas with different IDs are retained', text() === '<p>hellohello</p>');

ui.adoptThread('origin');
const original = [ctx.model, ctx.effort, ctx.cwd];
socket.send = raw => {
  const p = JSON.parse(raw);
  queueMicrotask(() => socket.onmessage({ data: JSON.stringify({ type: 'result', id: p.id, result: { thread: { id: 'worker' } } }) }));
};
check('background worker creation succeeds', (await ui.host.run('await api.newThread({background:true,model:"worker-model",effort:"high",cwd:"/worker-directory"});')).ok);
ui.adoptThread('worker');
check('worker config restored', ctx.model === 'worker-model' && ctx.cwd === '/worker-directory');
ui.adoptThread('origin');
check('null model effort and cwd do not inherit worker configuration', JSON.stringify([ctx.model, ctx.effort, ctx.cwd]) === JSON.stringify(original));

for (let i = 0; i < 24; i++) ui.adoptThread(`cache-${i}`);
check('session rendering cache is bounded', queryAll(document.getElementById('stream'), '.session-stream').length <= 16);

console.log(`\n${fail === 0 ? 'ALL PASS' : fail + ' FAILED'}`);
process.exit(fail ? 1 : 0);
