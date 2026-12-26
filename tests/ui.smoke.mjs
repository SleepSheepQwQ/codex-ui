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
  appendChild(c) { c.parentNode = this; this.children.push(c); return c; }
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
    setItem: (k, v) => store.set(k, String(v)),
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
globalThis.WebSocket = class { constructor() { this.readyState = 0; } send() {} close() {} };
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

console.log(`\n${fail === 0 ? 'ALL PASS' : fail + ' FAILED'}`);
process.exit(fail ? 1 : 0);
