// codex-ui settings page: script engine editor + live numbers + run log.
// Everything here talks to window.codexScripts (created in app.js).

const $ = (s) => document.querySelector(s);
const el = (tag, cls, text) => {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
};

const TRIGGERS = [
  { key: 'manual', name: '手动运行' },
  { key: 'turn/completed', name: '每轮结束' },
  { key: 'thread/tokenUsage/updated', name: '用量变化' },
  { key: 'error', name: '出现错误' },
  { key: 'turn/started', name: '每轮开始' },
  { key: 'thread/started', name: '新会话建立' },
  { key: 'item/completed', name: '每个条目完成' },
];

let panel = null;
let editing = null;   // script id being edited
let logBox = null;
let numBox = null;
let listBox = null;
let editorBox = null;
let numTimer = null;

export function openSettings() {
  if (panel) { panel.hidden = false; refresh(); return; }
  build();
  refresh();
}

function build() {
  panel = el('div', 'settings');
  panel.id = 'settings';

  const head = el('div', 'set-head');
  head.appendChild(el('div', 'set-title', '设置 · 脚本引擎'));
  const close = el('button', 'icon', '×');
  close.type = 'button';
  close.onclick = () => { panel.hidden = true; stopNumPoll(); };
  head.appendChild(close);
  panel.appendChild(head);

  const body = el('div', 'set-body');

  // --- live numbers -------------------------------------------------------
  const numSec = el('section', 'set-sec');
  numSec.appendChild(el('h3', null, '当前数值（脚本里用 ctx.* 读）'));
  numBox = el('div', 'num-grid');
  numSec.appendChild(numBox);
  body.appendChild(numSec);

  // --- script list --------------------------------------------------------
  const listSec = el('section', 'set-sec');
  const lh = el('div', 'sec-head');
  lh.appendChild(el('h3', null, '脚本'));
  const add = el('button', 'mini', '新建');
  add.type = 'button';
  add.onclick = () => {
    const api = window.codexScripts;
    const list = api.list().slice();
    const base = 's' + Date.now().toString(36);
    let id = base;
    for (let suffix = 1; list.some(script => script.id === id); suffix++) id = `${base}-${suffix}`;
    list.push({
      id, name: '新脚本', trigger: 'manual', enabled: false,
      code: '// ctx.window / ctx.used / ctx.free 是数字\napi.log("剩余 " + ctx.free);\nreturn ctx.free;',
    });
    api.save(list);
    editing = id;
    refresh();
  };
  lh.appendChild(add);
  const reset = el('button', 'mini', '恢复内置');
  reset.type = 'button';
  reset.onclick = () => {
    window.codexScripts.reset();
    editing = null;
    refresh();
  };
  lh.appendChild(reset);
  listSec.appendChild(lh);
  listBox = el('div', 'script-list');
  listSec.appendChild(listBox);
  body.appendChild(listSec);

  // --- editor -------------------------------------------------------------
  editorBox = el('section', 'set-sec editor');
  body.appendChild(editorBox);

  // --- run log ------------------------------------------------------------
  const logSec = el('section', 'set-sec');
  const logHead = el('div', 'sec-head');
  logHead.appendChild(el('h3', null, '运行日志'));
  const clear = el('button', 'mini', '清空显示');
  clear.type = 'button';
  clear.onclick = () => { logBox.textContent = ''; };
  logHead.appendChild(clear);
  logSec.appendChild(logHead);
  logBox = el('pre', 'run-log');
  logSec.appendChild(logBox);
  body.appendChild(logSec);

  // --- api reference ------------------------------------------------------
  const refSec = el('section', 'set-sec');
  refSec.appendChild(el('h3', null, '可用接口'));
  const ref = el('pre', 'api-ref');
  ref.textContent = [
    'ctx.window        上下文总量（modelContextWindow）',
    'ctx.used          本轮输入 token（含缓存）',
    'ctx.free          剩余 = window - used',
    'ctx.usedPercent   已用百分比',
    'ctx.usedTotal     本会话累计 token',
    'ctx.output        累计输出 token',
    'ctx.cached        本轮缓存命中 token',
    'ctx.turns         本会话已完成轮数',
    'ctx.threadId / ctx.turnId / ctx.model / ctx.effort / ctx.cwd / ctx.busy',
    'ctx.lastError     最近一次错误对象（message / additionalDetails）',
    'ctx.lastAgentText 最近一条模型回复正文',
    'ctx.event         触发本次脚本的原始事件 { method, params }',
    '',
    'api.log(msg)                  写运行日志',
    'api.toast(msg)                页面提示',
    'await api.sleep(ms)           等待（上限 60s）',
    'await api.send(text, opts)    在当前/指定会话发一轮',
    'await api.wait(method, ms)    等本次脚本目标会话、回合的事件',
    'await api.newThread(opts)     新建会话；background:true 不切页',
    'await api.archive(id?)        归档会话',
    'await api.remove(id)          删除会话',
    'await api.list(opts)          列会话（id/name/preview/cwd）',
    'await api.read(id?)           读会话元信息',
    'await api.interrupt(id?)      中断目标会话的当前回合',
    'await api.call(method, args)  直调白名单方法（thread/* turn/* model/list …）',
    'api.get(k) / api.set(k, v)    当前插件/任务的持久化私有数据',
    'api.snapshot()              读取 {revision, values} 快照',
    'api.transact(rev, 值, 删键)  按版本原子更新；冲突时停止而不覆盖',
    '存储仅限单页面单实例，不支持跨标签页争领；重试前先核对版本。',
    'api.round(n, d) / min / max / abs / floor / json / now / stop',
    '',
    '语法：var/let、if/else、while、for、function、箭头函数、',
    '      数组/对象、await、return、break、continue、三元、+= -= *= /=',
    '沙箱：没有 eval / fetch / window / document，读不到原型链，',
    '      循环上限 2 万次，步数上限 50 万步。',
  ].join('\n');
  refSec.appendChild(ref);
  body.appendChild(refSec);

  panel.appendChild(body);
  document.getElementById('app').appendChild(panel);

  window.addEventListener('script-log', (e) => {
    if (!logBox) return;
    logBox.textContent += e.detail + '\n';
    logBox.scrollTop = logBox.scrollHeight;
  });
  window.addEventListener('script-ran', (e) => {
    const { script, result } = e.detail;
    if (!logBox) return;
    const tail = result.ok
      ? `${script.name} → ${JSON.stringify(result.value)}`
      : `${script.name} 失败：${result.error}`;
    logBox.textContent += tail + '\n';
    logBox.scrollTop = logBox.scrollHeight;
    renderList();
  });
}

function refresh() {
  renderNumbers();
  renderList();
  renderEditor();
  startNumPoll();
  if (logBox && !logBox.textContent) {
    logBox.textContent = window.codexScripts.host.logs.join('\n') + '\n';
  }
}

function startNumPoll() {
  stopNumPoll();
  numTimer = setInterval(renderNumbers, 1500);
}
function stopNumPoll() { if (numTimer) { clearInterval(numTimer); numTimer = null; } }

function renderNumbers() {
  if (!numBox) return;
  const s = window.codexScripts.host.globals.ctx;
  const rows = [
    ['window', s.window], ['used', s.used], ['free', s.free],
    ['usedPercent', s.usedPercent == null ? null : s.usedPercent + '%'],
    ['usedTotal', s.usedTotal], ['output', s.output], ['cached', s.cached],
    ['turns', s.turns], ['busy', s.busy], ['model', s.model], ['effort', s.effort],
  ];
  numBox.innerHTML = '';
  for (const [k, v] of rows) {
    const cell = el('div', 'num');
    cell.appendChild(el('span', 'k', k));
    cell.appendChild(el('span', 'v', v == null ? '—' : String(v)));
    numBox.appendChild(cell);
  }
}

function renderList() {
  if (!listBox) return;
  const api = window.codexScripts;
  const list = api.list();
  listBox.innerHTML = '';
  for (const s of list) {
    const row = el('div', 'script-row' + (editing === s.id ? ' active' : ''));
    const toggle = el('input');
    toggle.type = 'checkbox';
    toggle.checked = !!s.enabled;
    toggle.title = '启用';
    toggle.onchange = () => {
      const next = api.list().map((x) => (x.id === s.id ? { ...x, enabled: toggle.checked } : x));
      api.save(next);
      renderList();
    };
    row.appendChild(toggle);

    const main = el('button', 'script-main');
    main.type = 'button';
    main.appendChild(el('span', 'name', s.name));
    const trig = TRIGGERS.find((t) => t.key === s.trigger);
    main.appendChild(el('span', 'trig', trig ? trig.name : s.trigger));
    const chk = api.check(s.code);
    if (!chk.ok) main.appendChild(el('span', 'bad', '语法错误'));
    main.onclick = () => { editing = s.id; renderList(); renderEditor(); };
    row.appendChild(main);

    const run = el('button', 'mini', '运行');
    run.type = 'button';
    run.onclick = async () => {
      run.disabled = true;
      const r = await api.run(s);
      run.disabled = false;
      renderNumbers();
    };
    row.appendChild(run);

    const del = el('button', 'mini danger', '删');
    del.type = 'button';
    del.onclick = () => {
      api.save(api.list().filter((x) => x.id !== s.id));
      if (editing === s.id) editing = null;
      refresh();
    };
    row.appendChild(del);
    listBox.appendChild(row);
  }
}

function renderEditor() {
  if (!editorBox) return;
  const api = window.codexScripts;
  const s = api.list().find((x) => x.id === editing);
  editorBox.innerHTML = '';
  if (!s) {
    editorBox.appendChild(el('div', 'hint', '选一个脚本进行编辑，或点「新建」。'));
    return;
  }
  const head = el('div', 'sec-head');
  const name = el('input', 'name-input');
  name.value = s.name;
  name.oninput = () => patchScript(s.id, { name: name.value });
  head.appendChild(name);

  const sel = el('select', 'trig-select');
  for (const t of TRIGGERS) {
    const o = el('option', null, t.name);
    o.value = t.key;
    if (t.key === s.trigger) o.selected = true;
    sel.appendChild(o);
  }
  sel.onchange = () => patchScript(s.id, { trigger: sel.value });
  head.appendChild(sel);
  editorBox.appendChild(head);

  const ta = el('textarea', 'code');
  ta.value = s.code;
  ta.spellcheck = false;
  ta.rows = 14;
  const status = el('div', 'code-status');
  const sync = () => {
    const chk = api.check(ta.value);
    status.textContent = chk.ok ? '语法通过' : chk.error;
    status.className = 'code-status ' + (chk.ok ? 'ok' : 'bad');
  };
  ta.oninput = () => { patchScript(s.id, { code: ta.value }); sync(); };
  sync();
  editorBox.appendChild(ta);
  editorBox.appendChild(status);

  const bar = el('div', 'editor-bar');
  const run = el('button', 'mini', '运行一次');
  run.type = 'button';
  run.onclick = async () => {
    run.disabled = true;
    const r = await api.run(s, ta.value);
    run.disabled = false;
    status.textContent = r.ok ? `返回 ${JSON.stringify(r.value)}` : `失败：${r.error}`;
    status.className = 'code-status ' + (r.ok ? 'ok' : 'bad');
    renderNumbers();
  };
  bar.appendChild(run);
  const stop = el('button', 'mini', '停止脚本');
  stop.type = 'button';
  stop.onclick = () => { api.host.globals.api.__host.stop(); };
  bar.appendChild(stop);
  editorBox.appendChild(bar);
}

function patchScript(id, fields) {
  const api = window.codexScripts;
  api.save(api.list().map((x) => (x.id === id ? { ...x, ...fields } : x)));
}
