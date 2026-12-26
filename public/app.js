// codex-ui frontend: talks to the bridge over /ws, renders the raw
// app-server event stream (reasoning, tool calls, approvals, deltas).

import { createHost, loadScripts, saveScripts, resetScripts, checkScript } from './host.js';
import { openSettings } from './settings.js';

const $ = (sel) => document.querySelector(sel);
const el = (tag, cls, text) => {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
};

const state = {
  ws: null,
  connected: false,
  threadId: null,
  turnId: null,
  models: [],
  model: null,
  effort: null,
  turns: new Map(),   // turnId -> { root, lastNode }
  items: new Map(),   // itemId -> { node, kind, textEl, text }
  approvals: new Map(),
  seq: 1,
  pending: new Map(),
  stick: true,
  usage: null,
  turnCount: 0,
  lastError: null,
  lastAgentText: null,
  lastEvent: null,
  cwd: null,
};

/* --------------------------------------------------------- script engine */

const noteHooks = [];
const host = createHost({
  state,
  call: (method, params) => call(method, params, 120000),
  toast: (m) => toast(m),
  onLog: (line) => { window.dispatchEvent(new CustomEvent('script-log', { detail: line })); },
  onNote: (fn) => { noteHooks.push(fn); },
  switchThread: (id) => adoptThread(id),
});
let scripts = loadScripts();

function adoptThread(id) {
  state.threadId = id;
  state.turnId = null;
  state.turns.clear();
  state.items.clear();
  state.usage = null;
  state.turnCount = 0;
  state.lastAgentText = null;
  $('#stream').innerHTML = '';
  renderEmpty();
}

function fireScripts(method, params) {
  state.lastEvent = { method, params };
  for (const fn of noteHooks.slice()) { try { fn(method, params); } catch {} }
  for (const s of scripts) {
    if (!s.enabled || s.trigger !== method) continue;
    host.run(s.code, s.name).then((r) => {
      if (!r.ok) toast(`${s.name}：${r.error}`);
      window.dispatchEvent(new CustomEvent('script-ran', { detail: { script: s, result: r } }));
    });
  }
}

window.codexScripts = {
  host,
  list: () => scripts,
  save: (next) => { scripts = next; saveScripts(scripts); },
  reset: () => { scripts = resetScripts(); return scripts; },
  check: checkScript,
  adoptThread,
};

/* ------------------------------------------------------------ transport */

function connect() {
  const proto = location.protocol === 'https:' ? 'wss' : 'ws';
  const ws = new WebSocket(`${proto}://${location.host}/ws`);
  state.ws = ws;

  ws.onopen = () => {
    state.connected = true;
    setStatus('已连接', 'live');
  };

  ws.onclose = () => {
    state.connected = false;
    setStatus('连接断开，重连中…', 'dead');
    setTimeout(connect, 1200);
  };

  ws.onerror = () => {};

  ws.onmessage = (ev) => {
    let msg;
    try { msg = JSON.parse(ev.data); } catch { return; }
    route(msg);
  };
}

function call(method, params, timeoutMs) {
  const id = state.seq++;
  return new Promise((resolve, reject) => {
    state.pending.set(id, { resolve, reject });
    state.ws.send(JSON.stringify({ type: 'call', id, method, params: params || {}, timeoutMs }));
    setTimeout(() => {
      if (state.pending.has(id)) {
        state.pending.delete(id);
        reject(new Error(`${method} timeout`));
      }
    }, (timeoutMs || 60000) + 2000);
  });
}

function route(msg) {
  if (msg.type === 'result') {
    const p = state.pending.get(msg.id);
    if (p) { state.pending.delete(msg.id); p.resolve(msg.result); }
    return;
  }
  if (msg.type === 'error') {
    const p = state.pending.get(msg.id);
    if (p) { state.pending.delete(msg.id); p.reject(new Error(msg.message)); }
    else toast(msg.message);
    return;
  }
  if (msg.type === 'bridge') {
    if (msg.state === 'started') setStatus('已连接', 'live');
    if (msg.state === 'exited') setStatus('后端已退出', 'dead');
    return;
  }
  if (msg.type === 'request') { onServerRequest(msg); return; }
  if (msg.type === 'note') { onNote(msg.method, msg.params || {}); }
}

/* ---------------------------------------------------------------- notes */

function onNote(method, p) {
  if (method === 'item/completed' && p?.item?.type === 'agentMessage' && typeof p.item.text === 'string') {
    state.lastAgentText = p.item.text;
  }
  if (method === 'error') {
    state.lastError = p?.error || null;
  }
  if (method === 'turn/completed') {
    state.turnCount += 1;
    if (p?.turn?.error) state.lastError = p.turn.error;
  }
  fireScripts(method, p);
  switch (method) {
    case 'turn/started':
      state.turnId = p.turn?.id || state.turnId;
      setStatus('思考中…', 'busy');
      syncSendButton();
      break;

    case 'turn/completed':
      state.turnId = null;
      setStatus('空闲', 'live');
      syncSendButton();
      break;

    case 'thread/status/changed':
      if (p.status?.type === 'active') setStatus('思考中…', 'busy');
      else if (p.status?.type === 'idle') { setStatus('空闲', 'live'); }
      break;

    case 'item/started':
      upsertItem(p.item, p.turnId, true);
      break;

    case 'item/completed':
      upsertItem(p.item, p.turnId, false);
      break;

    case 'item/reasoning/textDelta':
      appendDelta(p.itemId, p.delta, 'reasoning');
      break;

    case 'item/agentMessage/delta':
      appendDelta(p.itemId, p.delta, 'agent');
      break;

    case 'thread/tokenUsage/updated':
      state.usage = p.tokenUsage;
      break;

    case 'thread/started':
      if (p.thread?.id) state.threadId = p.thread.id;
      break;

    default:
      break;
  }
}

/* ------------------------------------------------------------- rendering */

function turnRoot(turnId) {
  // An unknown turnId means "continue the block the user just started";
  // otherwise adopt that pending block under the real id so the question and
  // its answer stay in one visual group.
  if (turnId && state.turns.has(turnId)) {
    state.lastTurn = state.turns.get(turnId);
    return state.lastTurn;
  }
  if (!turnId) {
    if (state.pendingTurn) return state.pendingTurn;
    if (state.lastTurn) return state.lastTurn;
  }

  let t = state.pendingTurn;
  if (!t) {
    const root = el('div', 'turn');
    $('#stream').appendChild(root);
    const empty = $('#stream .empty');
    if (empty) empty.remove();
    t = { root };
  }
  state.pendingTurn = null;
  if (turnId) state.turns.set(turnId, t);
  state.lastTurn = t;
  return t;
}

function newTurnBlock() {
  const root = el('div', 'turn');
  $('#stream').appendChild(root);
  const empty = $('#stream .empty');
  if (empty) empty.remove();
  const t = { root };
  state.pendingTurn = t;
  return t;
}


function upsertItem(item, turnId, starting) {
  if (!item || !item.id) return;
  const existing = state.items.get(item.id);

  if (item.type === 'userMessage') {
    if (existing) return;
    const wrap = el('div', 'msg user');
    const body = el('div', 'body', textOf(item.content));
    wrap.appendChild(body);
    turnRoot(turnId).root.appendChild(wrap);
    state.items.set(item.id, { node: wrap, kind: 'user' });
    scrollIfNeeded();
    return;
  }

  if (item.type === 'reasoning') {
    if (existing) {
      if (!starting && item.content?.length) {
        existing.text = item.content.join('\n');
        existing.textEl.textContent = existing.text;
        existing.node.classList.remove('streaming');
      }
      return;
    }
    const wrap = el('details', 'think streaming');
    wrap.open = true;
    const sum = el('summary', null, '思考中');
    const body = el('div', 'body');
    const text = (item.content || []).join('\n');
    body.textContent = text;
    wrap.append(sum, body);
    turnRoot(turnId).root.appendChild(wrap);
    state.items.set(item.id, { node: wrap, kind: 'reasoning', textEl: body, text, summary: sum });
    scrollIfNeeded();
    return;
  }

  if (item.type === 'agentMessage') {
    if (existing) {
      if (!starting && typeof item.text === 'string') {
        existing.text = item.text;
        existing.textEl.innerHTML = md(item.text);
        existing.node.classList.remove('streaming');
      }
      return;
    }
    const wrap = el('div', 'msg agent');
    const body = el('div', 'body streaming');
    body.innerHTML = md(item.text || '');
    wrap.appendChild(body);
    turnRoot(turnId).root.appendChild(wrap);
    state.items.set(item.id, { node: wrap, kind: 'agent', textEl: body, text: item.text || '' });
    scrollIfNeeded();
    return;
  }

  // tools / commands / patches
  if (existing) {
    if (!starting) applyToolState(existing, item);
    return;
  }
  const card = renderTool(item, turnId);
  if (card) {
    turnRoot(turnId).root.appendChild(card.node);
    state.items.set(item.id, card);
    scrollIfNeeded();
  }
}

function textOf(content) {
  if (!Array.isArray(content)) return String(content ?? '');
  return content.map((c) => (typeof c === 'string' ? c : c.text || '')).join('');
}

const ICONS = {
  commandExecution: 'M4 7l4 5-4 5M12 17h8',
  fileChange: 'M6 3h8l4 4v14H6zM14 3v5h5',
  mcpToolCall: 'M12 3v4M12 17v4M3 12h4M17 12h4M7 7l2 2M15 15l2 2M17 7l-2 2M9 15l-2 2',
  webSearch: 'M11 4a7 7 0 105 12l4 4M11 4a7 7 0 010 14',
};

function renderTool(item, turnId) {
  const kind = item.type;
  if (!['commandExecution', 'fileChange', 'mcpToolCall', 'webSearch', 'todoList'].includes(kind)) return null;

  const node = el('div', 'tool');
  const ico = el('div', 'ico');
  ico.innerHTML = `<svg viewBox="0 0 24 24"><path d="${ICONS[kind] || ICONS.commandExecution}"/></svg>`;
  const main = el('div', 'main');
  const name = el('div', 'name', labelFor(kind, item));
  const cmd = el('div', 'cmd', detailFor(kind, item));
  const st = el('div', 'state', item.status || 'running');
  main.append(name, cmd, st);
  node.append(ico, main);

  if (item.status === 'completed' || item.status === 'succeeded') node.classList.add('ok');
  if (item.status === 'failed' || item.status === 'declined') node.classList.add('fail');

  // long outputs stay collapsed
  let outEl = null;
  const output = item.aggregatedOutput || item.output || item.stdout;
  if (output) {
    outEl = el('details');
    const s = el('summary', null, '输出');
    const pre = el('pre');
    pre.textContent = String(output).slice(0, 20000);
    outEl.append(s, pre);
    main.appendChild(outEl);
  }

  return { node, kind, cmd, st, outEl, item };
}

function applyToolState(rec, item) {
  rec.item = item;
  if (item.status) rec.st.textContent = item.status;
  if (item.status === 'completed' || item.status === 'succeeded') { rec.node.classList.add('ok'); rec.node.classList.remove('fail'); }
  if (item.status === 'failed' || item.status === 'declined') { rec.node.classList.add('fail'); rec.node.classList.remove('ok'); }
  const output = item.aggregatedOutput || item.output || item.stdout;
  if (output) {
    if (!rec.outEl) {
      rec.outEl = el('details');
      const s = el('summary', null, '输出');
      rec.outEl.append(s, el('pre'));
      rec.node.querySelector('.main').appendChild(rec.outEl);
    }
    const pre = rec.outEl.querySelector('pre');
    pre.textContent = String(output).slice(0, 20000);
  }
}

function labelFor(kind, item) {
  if (kind === 'commandExecution') return 'Shell';
  if (kind === 'fileChange') return '编辑文件';
  if (kind === 'mcpToolCall') return item.tool || 'MCP 工具';
  if (kind === 'webSearch') return '网页搜索';
  if (kind === 'todoList') return '任务清单';
  return kind;
}

function detailFor(kind, item) {
  if (kind === 'commandExecution') return item.command || item.commandLine || '';
  if (kind === 'fileChange') return (item.changes || []).map((c) => c.path).join(', ') || '';
  if (kind === 'mcpToolCall') return JSON.stringify(item.arguments || {}).slice(0, 200);
  if (kind === 'webSearch') return item.query || '';
  return '';
}

function appendDelta(itemId, delta, kind) {
  if (!itemId || !delta) return;
  let rec = state.items.get(itemId);
  if (!rec) {
    // delta arrived before item/started (fast streams) — create a stub
    const type = kind === 'reasoning' ? 'reasoning' : 'agentMessage';
    upsertItem({ id: itemId, type, content: [], text: '' }, null, true);
    rec = state.items.get(itemId);
    if (!rec) return;
  }
  rec.text = (rec.text || '') + delta;
  if (kind === 'reasoning') {
    rec.textEl.textContent = rec.text;
    if (rec.summary) rec.summary.textContent = rec.text.length > 400 ? '思考中… (' + rec.text.length + ' 字)' : '思考中';
  } else {
    rec.textEl.innerHTML = md(rec.text);
  }
  scrollIfNeeded();
}

/* ------------------------------------------------------------- approvals */

function onServerRequest(msg) {
  const method = msg.method || '';
  if (method.includes('requestUserInput')) return renderUserInput(msg);

  const box = el('div', 'approval');
  const t = el('div', 'title', method.includes('fileChange') ? '要修改文件，确认吗？' : '要执行命令，确认吗？');
  const d = el('div', 'detail', prettyParams(msg.params));
  const row = el('div', 'row');
  const ok = el('button', 'primary', '允许');
  const no = el('button', 'danger', '拒绝');

  const finish = (decision) => {
    state.ws.send(JSON.stringify({ type: 'respond', id: msg.id, result: { decision } }));
    box.classList.add('done');
    d.appendChild(el('div', 'state', decision === 'accept' ? '✓ 已允许' : '✕ 已拒绝'));
  };
  ok.onclick = () => finish('accept');
  no.onclick = () => finish('decline');

  row.append(ok, no);
  box.append(t, d, row);
  turnRoot(state.turnId).root.appendChild(box);
  state.approvals.set(msg.id, box);
  scrollIfNeeded();
}

// item/tool/requestUserInput → {answers: {questionId: {answers: [..]}}}
function renderUserInput(msg) {
  const questions = msg.params?.questions || [];
  const box = el('div', 'approval');
  box.appendChild(el('div', 'title', '需要你回答'));
  const answers = {};

  const submitAll = () => {
    state.ws.send(JSON.stringify({ type: 'respond', id: msg.id, result: { answers } }));
    box.classList.add('done');
    box.appendChild(el('div', 'state', '✓ 已提交'));
  };

  for (const q of questions) {
    const wrap = el('div');
    wrap.style.marginTop = '8px';
    wrap.appendChild(el('div', 'name', q.header || ''));
    const qText = el('div');
    qText.style.fontSize = '13.5px';
    qText.style.color = 'var(--fg)';
    qText.textContent = q.question || '';
    wrap.appendChild(qText);

    const opts = q.options || [];
    if (opts.length) {
      const list = el('div', 'row');
      list.style.flexWrap = 'wrap';
      opts.forEach((o) => {
        const b = el('button', null, o.label);
        b.style.flex = '1 1 40%';
        b.onclick = () => {
          answers[q.id] = { answers: [o.label] };
          list.querySelectorAll('button').forEach((x) => { x.classList.remove('primary'); });
          b.classList.add('primary');
        };
        list.appendChild(b);
      });
      wrap.appendChild(list);
    } else {
      const inp = el('input');
      inp.placeholder = q.isSecret ? '（隐藏输入）' : '输入回答…';
      inp.type = q.isSecret ? 'password' : 'text';
      inp.style.cssText = 'width:100%;margin-top:6px;padding:9px 11px;border-radius:10px;border:1px solid var(--line-strong);background:var(--panel-2);color:var(--fg);font:inherit;font-size:14px';
      inp.oninput = () => { answers[q.id] = { answers: [inp.value] }; };
      wrap.appendChild(inp);
    }
    box.appendChild(wrap);
  }

  const row = el('div', 'row');
  const go = el('button', 'primary', '提交');
  go.onclick = submitAll;
  row.appendChild(go);
  box.appendChild(row);

  turnRoot(state.turnId).root.appendChild(box);
  scrollIfNeeded();
  return box;
}


function prettyParams(p) {
  const cmd = p?.command || p?.commandLine || p?.item?.command;
  if (cmd) return String(Array.isArray(cmd) ? cmd.join(' ') : cmd);
  const s = JSON.stringify(p, null, 2) || '';
  return s.slice(0, 1200);
}

/* -------------------------------------------------------------- markdown */

function esc(s) {
  return String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
}

function md(src) {
  const parts = String(src).split(/```/);
  return parts.map((chunk, i) => {
    if (i % 2 === 1) {
      const body = chunk.replace(/^[a-zA-Z0-9+#-]*\n/, '');
      return `<pre><code>${esc(body)}</code></pre>`;
    }
    let html = esc(chunk);
    html = html.replace(/`([^`\n]+)`/g, '<code>$1</code>');
    html = html.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
    html = html.replace(/^### (.+)$/gm, '<h3>$1</h3>');
    html = html.replace(/^## (.+)$/gm, '<h2>$1</h2>');
    html = html.replace(/^# (.+)$/gm, '<h1>$1</h1>');
    html = html.replace(/^\s*[-*] (.+)$/gm, '<li>$1</li>');
    html = html.replace(/(<li>[\s\S]*?<\/li>)(?!\s*<li>)/g, '<ul>$1</ul>');
    html = html.replace(/\[([^\]]+)\]\((https?:[^)]+)\)/g, '<a href="$2" target="_blank" rel="noreferrer">$1</a>');
    html = html.split(/\n{2,}/).map((p) => (/^<(h\d|ul|pre|li)/.test(p.trim()) ? p : `<p>${p.replace(/\n/g, '<br>')}</p>`)).join('');
    return html;
  }).join('');
}

/* --------------------------------------------------------------- composer */

function syncSendButton() {
  const busy = !!state.turnId;
  const btn = $('#send');
  btn.classList.toggle('stop', busy);
  btn.setAttribute('aria-label', busy ? '停止' : '发送');
  btn.disabled = false;
}

async function submit() {
  const input = $('#input');
  const text = input.value.trim();
  const busy = !!state.turnId;

  // explicit stop: no text and a turn is running
  if (busy && !text) { await stopTurn(); return; }
  if (!text) return;

  input.value = '';
  autosize();
  pushUser(text);

  try {
    if (!state.threadId) await startThread();
    if (busy) {
      try {
        await call('turn/steer', {
          threadId: state.threadId,
          expectedTurnId: state.turnId,
          input: [{ type: 'text', text }],
        });
        return;
      } catch (e) {
        // stale turn id (the classic "no active turn to steer") — fall through
        if (!/no active turn|not found|stale/i.test(e.message)) throw e;
        state.turnId = null;
      }
    }
    const res = await call('turn/start', {
      threadId: state.threadId,
      input: [{ type: 'text', text }],
      model: state.model || undefined,
      effort: state.effort || undefined,
      cwd: state.cwd || undefined,
    });
    if (res?.turn?.id) state.turnId = res.turn.id;
    syncSendButton();
  } catch (e) {
    toast(e.message);
  }
}

async function stopTurn() {
  if (!state.turnId) return;
  const turnId = state.turnId;
  try {
    await call('turn/interrupt', { threadId: state.threadId, turnId });
    setStatus('已中断', 'live');
  } catch (e) {
    toast('中断失败：' + e.message);
  } finally {
    state.turnId = null;
    syncSendButton();
  }
}

function pushUser(text) {
  const block = newTurnBlock();
  const wrap = el('div', 'msg user');
  wrap.appendChild(el('div', 'body', text));
  block.root.appendChild(wrap);
  scrollIfNeeded(true);
}

/* ------------------------------------------------------------- thread/setup */

async function startThread() {
  const res = await call('thread/start', {
    cwd: state.cwd || undefined,
    model: state.model || undefined,
    config: state.effort ? { model_reasoning_effort: state.effort } : undefined,
  });
  state.threadId = res?.thread?.id || null;
  if (res?.thread?.environments?.[0]?.cwd) state.cwd = res.thread.environments[0].cwd;
}

async function boot() {
  try {
    await call('initialize', { clientInfo: { name: 'codex-ui', version: '0.1.0' }, capabilities: {} }, 15000);
  } catch (e) {
    toast('初始化失败：' + e.message);
  }
  try {
    const list = await call('model/list', {}, 15000);
    state.models = (list?.data || []).filter((m) => m && (m.id || m.model));
    if (!state.model && state.models.length) {
      const def = state.models.find((m) => m.isDefault) || state.models[0];
      pickModel(def);
    }
  } catch (e) {
    toast('读取模型失败：' + e.message);
  }
  setStatus('空闲', 'live');
}

/* ---------------------------------------------------------------- pickers */

function openPicker(kind) {
  const sheet = $('#picker');
  const list = $('#pickerList');
  $('#pickerTitle').textContent = kind === 'model' ? '模型' : '推理强度';
  list.innerHTML = '';

  const rows = kind === 'model'
    ? state.models.map((m) => ({ key: m.id || m.model, name: m.displayName || m.id || m.model, sub: m.id || m.model }))
    : effortRows();

  for (const r of rows) {
    const b = el('button');
    b.type = 'button';
    const left = el('span', null, r.name);
    b.appendChild(left);
    if (r.sub) b.appendChild(el('span', 'sub', r.sub));
    b.setAttribute('aria-selected', String((kind === 'model' ? state.model : state.effort) === r.key));
    b.onclick = () => {
      if (kind === 'model') {
        const m = state.models.find((x) => (x.id || x.model) === r.key);
        pickModel(m);
      } else {
        state.effort = r.key;
        $('#effortLabel').textContent = r.name;
      }
      sheet.hidden = true;
      if (state.threadId && kind === 'model') {
        startThread().catch(() => {});
      }
    };
    list.appendChild(b);
  }
  sheet.hidden = false;
}

function pickModel(m) {
  if (!m) return;
  state.model = m.id || m.model;
  $('#modelLabel').textContent = m.displayName || state.model;
  const efforts = (m.supportedReasoningEfforts || []).map((e) => e.reasoningEffort).filter(Boolean);
  state.efforts = efforts;
  const best = m.defaultReasoningEffort || efforts[0] || null;
  state.effort = best;
  const btn = $('#effortBtn');
  if (efforts.length) {
    btn.hidden = false;
    $('#effortLabel').textContent = best || efforts[0];
  } else {
    btn.hidden = true;
  }
}

function effortRows() {
  const efforts = state.efforts || [];
  return efforts.map((e) => ({ key: e, name: e }));
}

/* ------------------------------------------------------------------ chrome */

function setStatus(text, cls) {
  $('#status').textContent = text;
  const dot = $('#dot');
  dot.className = 'dot ' + (cls || '');
}

let toastTimer = null;
function toast(msg) {
  const t = $('#toast');
  t.textContent = String(msg).slice(0, 300);
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.hidden = true; }, 4200);
}

function nearBottom() {
  const s = $('#stream');
  return s.scrollHeight - s.scrollTop - s.clientHeight < 120;
}

function scrollIfNeeded(force) {
  if (force || state.stick) {
    const s = $('#stream');
    requestAnimationFrame(() => { s.scrollTop = s.scrollHeight; });
  }
  $('#jump').hidden = false;
  if (nearBottom()) $('#jump').hidden = true;
}

function autosize() {
  const i = $('#input');
  i.style.height = 'auto';
  i.style.height = Math.min(i.scrollHeight, window.innerHeight * 0.38) + 'px';
}

/* ------------------------------------------------------------------- wiring */

$('#send').onclick = submit;
$('#input').addEventListener('input', autosize);
$('#input').addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault();
    submit();
  }
});
$('#modelBtn').onclick = () => openPicker('model');
$('#effortBtn').onclick = () => openPicker('effort');
$('#menuBtn').onclick = () => { const m = $('#menu'); m.hidden = !m.hidden; };
$('#menu').addEventListener('click', async (e) => {
  const act = e.target?.dataset?.act;
  if (!act) return;
  $('#menu').hidden = true;
  if (act === 'newThread') {
    state.threadId = null;
    state.turnId = null;
    state.turns.clear();
    state.items.clear();
    $('#stream').innerHTML = '';
    renderEmpty();
    try { await startThread(); toast('新会话已就绪'); } catch (err) { toast(err.message); }
  }
  if (act === 'usage') {
    const u = state.usage?.total;
    toast(u ? `总 ${u.totalTokens} tokens（输入 ${u.inputTokens}，缓存 ${u.cachedInputTokens}，输出 ${u.outputTokens}）` : '还没有用量数据');
  }
  if (act === 'settings') openSettings();
  if (act === 'reload') location.reload();
});
$('#jump').onclick = () => { $('#stream').scrollTop = $('#stream').scrollHeight; $('#jump').hidden = true; };
$('#stream').addEventListener('scroll', () => {
  state.stick = nearBottom();
  $('#jump').hidden = state.stick;
}, { passive: true });

function renderEmpty() {
  const e = el('div', 'empty');
  e.innerHTML = '<span class="big">说点什么</span>codex 在本机 Termux 里跑，模型走 ~/.codex/config.toml';
  $('#stream').appendChild(e);
}

connect();
renderEmpty();
setTimeout(boot, 350);
