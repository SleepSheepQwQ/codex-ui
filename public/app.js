// codex-ui frontend: talks to the bridge over /ws, renders the raw
// app-server event stream (reasoning, tool calls, approvals, deltas).

import { createHost, loadScripts, saveScripts, resetScripts, checkScript, scriptDataBinding } from './host.js';
import { threadOf } from './session-events.js';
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

const host = createHost({
  state,
  call: (method, params) => call(method, params, 120000),
  toast: (m) => toast(m),
  onLog: (line) => { window.dispatchEvent(new CustomEvent('script-log', { detail: line })); },
  switchThread: (id) => adoptThread(id),
});
let scripts = loadScripts();

// Keep background rendering offscreen, without sharing item IDs or pending
// user blocks. This is a page cache, not durable history.
const views = new Map();
const evictedViews = new Set();
let renderingView = null;
function view(id = state.threadId) {
  if (!views.has(id)) {
    const root = el('div', 'session-stream');
    root.dataset.threadId = id ?? '';
    root.hidden = id !== state.threadId;
    $('#stream').appendChild(root);
    views.set(id, { root, turns: new Map(), items: new Map(), approvals: new Map(), pendingTurn: null, lastTurn: null, scrollTop: 0, stick: true });
    if (evictedViews.delete(id)) root.appendChild(el('div', 'empty', '本页会话缓存已释放，仅显示后续消息。'));
    while (views.size > 16) {
      const old = [...views.keys()].find(key => key !== state.threadId && key !== id);
      if (old === undefined) break;
      views.get(old).root.remove();
      views.delete(old);
      evictedViews.add(old);
      if (evictedViews.size > 128) evictedViews.delete(evictedViews.values().next().value);
    }
  }
  return views.get(id);
}
const paintView = () => renderingView ?? view();
function paintIn(id, fn) {
  const previous = renderingView;
  renderingView = view(id);
  try { return fn(); } finally { renderingView = previous; }
}

function adoptThread(id) {
  const previous = views.get(state.threadId);
  if (previous) {
    previous.scrollTop = $('#stream').scrollTop;
    previous.stick = state.stick;
  }
  if (state.threadId) {
    const { cwd, model, effort } = state;
    Object.assign(host.session(state.threadId), { cwd, model, effort });
  }
  state.threadId = id;
  const session = id ? host.session(id) : { cwd: state.cwd, model: state.model, effort: state.effort };
  state.cwd = session.cwd ?? null;
  if (session.model) {
    const model = state.models.find(m => (m.id || m.model) === session.model);
    pickModel(model ?? { id: session.model });
  } else {
    state.model = null;
    state.efforts = [];
    $('#modelLabel').textContent = '选择模型';
    $('#effortBtn').hidden = true;
  }
  state.effort = session.effort ?? null;
  $('#effortLabel').textContent = state.effort ?? '';
  state.turnId = session.turnId ?? null;
  state.usage = session.usage ?? null;
  state.turnCount = session.turnCount ?? 0;
  state.lastAgentText = session.lastAgentText ?? null;
  state.lastError = session.lastError ?? null;
  state.lastEvent = null;
  syncSendButton();
  const selected = view(id);
  for (const cached of views.values()) cached.root.hidden = cached !== selected;
  state.stick = selected.stick;
  $('#stream').scrollTop = selected.scrollTop;
  if (!selected.root.children.length) renderEmpty();
}

let handingOff = false;
async function runRegisteredScript(script, code = script.code, event = null) {
  try {
    return await host.run(code, script.name, event, scriptDataBinding(script, scripts));
  } catch (error) {
    return { ok: false, error: error.message, warns: [], label: script.name };
  }
}
function fireScripts(method, params) {
  state.lastEvent = { method, params };
  for (const s of scripts) {
    if (!s.enabled || s.trigger !== method) continue;
    // The summary and takeover themselves emit turn/completed.
    const handoff = s.id === 'auto-handoff';
    if (handoff && (handingOff || params.turn?.status !== 'completed')) continue;
    if (handoff) handingOff = true;
    runRegisteredScript(s, s.code, state.lastEvent).then((r) => {
      if (!r.ok) toast(`${s.name}：${r.error}`);
      window.dispatchEvent(new CustomEvent('script-ran', { detail: { script: s, result: r } }));
    }).catch(e => toast(e.message)).finally(() => { if (handoff) handingOff = false; });
  }
}

window.codexScripts = {
  host,
  list: () => scripts,
  save: (next) => { saveScripts(next); scripts = next; },
  run: runRegisteredScript,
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
    disconnectScripts();
    state.connected = false;
    setStatus('连接断开，重连中…', 'dead');
    setTimeout(connect, 1200);
  };

  ws.onerror = () => {};

  ws.onmessage = (ev) => {
    if (state.ws !== ws) return;
    let msg;
    try { msg = JSON.parse(ev.data); } catch { return; }
    route(msg);
  };
}

function disconnectScripts() {
  host.disconnect();
  for (const p of state.pending.values()) p.reject(new Error('连接中断，请核对执行结果'));
  state.pending.clear();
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
    if (msg.state === 'exited') {
      disconnectScripts();
      setStatus('后端已退出', 'dead');
    }
    return;
  }
  if (msg.type === 'request') {
    const id = threadOf(msg.params || {});
    if (!id) { toast('收到缺少会话来源的审批，请核对后端'); return; }
    paintIn(id, () => onServerRequest(msg));
    return;
  }
  if (msg.type === 'note') onNote(msg.method, msg.params || {}, msg.replay === true, msg.eventId);
}

/* ---------------------------------------------------------------- notes */

function onNote(method, p, replay, eventId) {
  if (!host.acceptNote(method, p, replay, eventId)) return;
  const id = threadOf(p);
  if (replay && !state.threadId && id) adoptThread(id);
  // Paint every session into its own container; only the selection can affect
  // foreground controls and script triggers.
  if (method === 'item/started' || method === 'item/completed') {
    if (id) paintIn(id, () => upsertItem(p.item, p.turnId, method === 'item/started'));
  } else if (method === 'item/reasoning/textDelta' || method === 'item/agentMessage/delta') {
    if (id) paintIn(id, () => appendDelta(p.itemId, p.delta, method === 'item/reasoning/textDelta' ? 'reasoning' : 'agent'));
  }
  // All sessions reach their waiting scripts. Only the selected one changes
  // controls or runs foreground triggers; thread/started never steals focus.
  if (id && id !== state.threadId) return;
  if (id) {
    const s = host.session(id);
    state.turnId = s.turnId;
    state.usage = s.usage;
    state.lastAgentText = s.lastAgentText;
    state.turnCount = s.turnCount;
    state.lastError = s.lastError;
  } else if (method === 'error') {
    state.lastError = p.error ?? null;
  }
  if (!replay && !(method === 'turn/completed' && state.turnId)) fireScripts(method, p);
  switch (method) {
    case 'turn/started':
      state.turnId = p.turn?.id || state.turnId;
      setStatus('思考中…', 'busy');
      syncSendButton();
      break;

    case 'turn/completed':
      if (state.turnId) break;
      setStatus('空闲', 'live');
      syncSendButton();
      break;

    case 'thread/status/changed':
      if (p.status?.type === 'active') setStatus('思考中…', 'busy');
      else if (p.status?.type === 'idle') { setStatus('空闲', 'live'); }
      break;

    default:
      break;
  }
}

/* ------------------------------------------------------------- rendering */

function turnRoot(turnId) {
  const current = paintView();
  // An unknown turnId means "continue the block the user just started";
  // otherwise adopt that pending block under the real id so the question and
  // its answer stay in one visual group.
  if (turnId && current.turns.has(turnId)) {
    current.lastTurn = current.turns.get(turnId);
    return current.lastTurn;
  }
  if (!turnId) {
    if (current.pendingTurn) return current.pendingTurn;
    if (current.lastTurn) return current.lastTurn;
  }

  let t = current.pendingTurn;
  if (!t) {
    const root = el('div', 'turn');
    current.root.appendChild(root);
    const empty = current.root.querySelector('.empty');
    if (empty) empty.remove();
    t = { root };
  }
  current.pendingTurn = null;
  if (turnId) current.turns.set(turnId, t);
  current.lastTurn = t;
  return t;
}

function newTurnBlock() {
  const current = paintView();
  const root = el('div', 'turn');
  current.root.appendChild(root);
  const empty = current.root.querySelector('.empty');
  if (empty) empty.remove();
  const t = { root };
  current.pendingTurn = t;
  return t;
}


function upsertItem(item, turnId, starting) {
  if (!item || !item.id) return;
  const items = paintView().items;
  const existing = items.get(item.id);

  if (item.type === 'userMessage') {
    if (existing) return;
    const wrap = el('div', 'msg user');
    const body = el('div', 'body', textOf(item.content));
    wrap.appendChild(body);
    turnRoot(turnId).root.appendChild(wrap);
    items.set(item.id, { node: wrap, kind: 'user' });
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
    items.set(item.id, { node: wrap, kind: 'reasoning', textEl: body, text, summary: sum });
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
    items.set(item.id, { node: wrap, kind: 'agent', textEl: body, text: item.text || '' });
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
    items.set(item.id, card);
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
  let rec = paintView().items.get(itemId);
  if (!rec) {
    // delta arrived before item/started (fast streams) — create a stub
    const type = kind === 'reasoning' ? 'reasoning' : 'agentMessage';
    upsertItem({ id: itemId, type, content: [], text: '' }, null, true);
    rec = paintView().items.get(itemId);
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
  const current = paintView();
  const key = `${msg.backendId ?? ''}:${msg.id}`;
  if (current.approvals.has(key)) return;
  const method = msg.method || '';
  if (method.includes('requestUserInput')) return renderUserInput(msg);

  const box = el('div', 'approval');
  box.appendChild(el('div', 'source', `会话 ${threadOf(msg.params || {})} · 回合 ${msg.params?.turnId ?? '未知'}`));
  const t = el('div', 'title', method.includes('fileChange') ? '要修改文件，确认吗？' : '要执行命令，确认吗？');
  const d = el('div', 'detail', prettyParams(msg.params));
  const row = el('div', 'row');
  const ok = el('button', 'primary', '允许');
  const no = el('button', 'danger', '拒绝');

  const finish = (decision) => {
    state.ws.send(JSON.stringify({ type: 'respond', id: msg.id, backendId: msg.backendId, result: { decision } }));
    box.classList.add('done');
    d.appendChild(el('div', 'state', decision === 'accept' ? '✓ 已允许' : '✕ 已拒绝'));
  };
  ok.onclick = () => finish('accept');
  no.onclick = () => finish('decline');

  row.append(ok, no);
  box.append(t, d, row);
  turnRoot(msg.params?.turnId).root.appendChild(box);
  current.approvals.set(key, box);
  scrollIfNeeded();
}

// item/tool/requestUserInput → {answers: {questionId: {answers: [..]}}}
function renderUserInput(msg) {
  const questions = msg.params?.questions || [];
  const box = el('div', 'approval');
  box.appendChild(el('div', 'source', `会话 ${threadOf(msg.params || {})} · 回合 ${msg.params?.turnId ?? '未知'}`));
  box.appendChild(el('div', 'title', '需要你回答'));
  const answers = {};

  const submitAll = () => {
    state.ws.send(JSON.stringify({ type: 'respond', id: msg.id, backendId: msg.backendId, result: { answers } }));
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

  turnRoot(msg.params?.turnId).root.appendChild(box);
  paintView().approvals.set(`${msg.backendId ?? ''}:${msg.id}`, box);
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
    const threadId = state.threadId;
    if (busy) {
      try {
        await call('turn/steer', {
          threadId,
          expectedTurnId: state.turnId,
          input: [{ type: 'text', text }],
        });
        return;
      } catch (e) {
        // stale turn id (the classic "no active turn to steer") — fall through
        if (state.threadId !== threadId || !/no active turn|not found|stale/i.test(e.message)) throw e;
        host.session(threadId).turnId = state.turnId = null;
      }
    }
    const res = await call('turn/start', {
      threadId,
      input: [{ type: 'text', text }],
      model: state.model || undefined,
      effort: state.effort || undefined,
      cwd: state.cwd || undefined,
    });
    if (threadId === state.threadId && res?.turn?.id && !host.session(threadId).completed.has(res.turn.id)) {
      host.session(threadId).turnId = state.turnId = res.turn.id;
    }
    syncSendButton();
  } catch (e) {
    toast(e.message);
  }
}

async function stopTurn() {
  if (!state.turnId) return;
  const { threadId, turnId } = state;
  try {
    await call('turn/interrupt', { threadId, turnId });
    const session = host.session(threadId);
    if (session.turnId === turnId) session.turnId = null;
    if (state.threadId === threadId && state.turnId === turnId) {
      state.turnId = null;
      setStatus('已中断', 'live');
      syncSendButton();
    }
  } catch (e) {
    toast('中断失败：' + e.message);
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
  const config = { model: state.model, effort: state.effort, cwd: state.cwd };
  const res = await call('thread/start', {
    cwd: config.cwd || undefined,
    model: config.model || undefined,
    config: config.effort ? { model_reasoning_effort: config.effort } : undefined,
  });
  const id = res?.thread?.id;
  if (!id) throw new Error('未收到新会话 ID');
  Object.assign(host.session(id), config);
  if (state.threadId) adoptThread(id);
  else {
    // Preserve the first pending user message and its rendering indexes.
    const pending = views.get(null);
    if (pending) {
      views.delete(null);
      views.set(id, pending);
      pending.root.dataset.threadId = id;
    }
    state.threadId = id;
  }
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
  if (renderingView && renderingView !== views.get(state.threadId)) return;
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
    adoptThread(null);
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
  paintView().root.appendChild(e);
}

connect();
renderEmpty();
setTimeout(boot, 350);
