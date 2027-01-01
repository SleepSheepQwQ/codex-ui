// codex-ui script host: exposes app-server state as numbers and a small action API.
// The engine (engine.js) is a sandboxed interpreter; everything a script can touch
// is declared here. Nothing else from the page is reachable.

import { runScript, checkScript } from './engine.js';
import { createSessionEvents, turnOf } from './session-events.js';
import { createPluginData } from './plugin-data.js';

const STORE_KEY = 'codexui.scripts.v1';

// Methods a script may call directly. Config writes, fs, shell and auth are out.
const ALLOWED_CALL = /^(thread\/(list|read|resume|start|fork|archive|unarchive|delete|turns\/list|items\/list|compact\/start|name\/set|goal\/(get|set|clear))|turn\/(start|steer|interrupt)|model\/list|modelProvider\/list|account\/(read|usage\/read|rateLimits\/read)|skills\/list|hooks\/list|mcpServerStatus\/list)$/;

export function createHost(bridge, options = {}) {
  const events = createSessionEvents();
  const listeners = [];
  const logs = [];
  let stopped = false;
  let running = 0;

  const noteSub = (fn) => {
    listeners.push(fn);
    return () => { const i = listeners.indexOf(fn); if (i >= 0) listeners.splice(i, 1); };
  };

  function acceptNote(method, params, replay = false, eventId) {
    if (!events.accept(method, params, replay, eventId)) return false;
    if (replay) return true;
    for (const fn of listeners.slice()) {
      try { fn(method, params); } catch { /* a broken watcher must not kill the stream */ }
    }
    return true;
  }
  bridge.onNote?.(acceptNote);

  const log = (msg) => {
    const line = `[${new Date().toLocaleTimeString('zh-CN', { hour12: false })}] ${msg}`;
    logs.push(line);
    if (logs.length > 400) logs.shift();
    bridge.onLog?.(line);
  };

  // Open storage only when a script uses it: a blocked/corrupt store must not
  // prevent ordinary chat from starting. Never silently fall back to memory.
  let dataStore;
  const data = () => dataStore ??= options.dataStore ?? createPluginData(
    options.storage ?? globalThis.localStorage,
  );
  const shared = { bridge, events, log, data, stop: () => { stopped = true; return true; } };
  return {
    // Settings inspect the selected thread; scripts get their own execution scope.
    globals: createGlobals(shared),
    logs, noteSub, log, acceptNote,
    session: events.session,
    disconnect: events.disconnect,
    resetStop() { stopped = false; },
    isStopped() { return stopped; },
    get running() { return running; },
    async run(code, label = 'script', event = null, binding = {}) {
      const check = checkScript(code);
      if (!check.ok) throw new Error(check.error);
      const scope = events.scope(bridge.state.threadId, event ? turnOf(event.params) : bridge.state.turnId);
      if (scope.threadId) {
        const { model, effort, cwd } = bridge.state;
        Object.assign(events.session(scope.threadId), { model, effort, cwd });
      }
      // Only the trusted caller chooses the namespace. It is not a script API.
      const dataScope = {
        pluginId: Object.hasOwn(binding, 'pluginId') ? binding.pluginId : 'adhoc',
        taskId: binding.taskId,
      };
      const globals = createGlobals(shared, scope, event, dataScope);
      stopped = false;
      running++;
      const warns = [];
      try {
        const out = await runScript(code, globals, {
          shouldStop: () => stopped,
          onWarn: (m) => { warns.push(m); log(`提示：${m}`); },
        });
        return { ok: true, value: out, warns, label };
      } catch (e) {
        log(`${label} 出错：${e.message}`);
        return { ok: false, error: e.message, warns, label };
      } finally {
        running--;
      }
    },
  };
}

function createGlobals({ bridge, events, log, data, stop }, scope, event, dataScope = { pluginId: 'adhoc' }) {
  const selected = () => scope ? scope.threadId : bridge.state.threadId;
  const state = (id = selected()) => id === bridge.state.threadId
    ? bridge.state : events.session(id);
  const usage = () => state().usage || null;
  const total = () => usage()?.total || {};
  const last = () => usage()?.last || {};
  const clone = (v) => JSON.parse(JSON.stringify(v ?? null));

  async function call(method, params) {
    scope?.check();
    // Set the cursor BEFORE the RPC: a fast completion can beat its reply.
    if (method === 'turn/start') scope?.bind(params.threadId);
    const result = await bridge.call(method, params);
    scope?.check();
    if (scope && method === 'turn/start') {
      scope.turnId = turnOf(result ?? {});
      if (!scope.turnId) throw new Error('未收到回合 ID，请核对会话，勿重复发送');
    }
    return result;
  }

  const ctx = {
    __host: {},
    get threadId() { return selected(); },
    get turnId() { return state().turnId; },
    get model() { return state().model; },
    get effort() { return state().effort; },
    get cwd() { return state().cwd; },
    get busy() { return !!state().turnId; },
    get window() { return usage()?.modelContextWindow ?? null; },
    get used() { return last().inputTokens ?? 0; },
    get usedTotal() { return total().totalTokens ?? 0; },
    get output() { return total().outputTokens ?? 0; },
    get cached() { return last().cachedInputTokens ?? 0; },
    get turns() { return state().turnCount ?? 0; },
    get free() {
      const w = usage()?.modelContextWindow;
      return w == null ? null : Math.max(0, w - (last().inputTokens ?? 0));
    },
    get usedPercent() {
      const w = usage()?.modelContextWindow;
      if (!w) return null;
      return Math.round(((last().inputTokens ?? 0) / w) * 1000) / 10;
    },
    get lastError() { return clone(state().lastError); },
    get lastAgentText() { return scope && 'reply' in scope ? scope.reply : state().lastAgentText || null; },
    get models() { return (bridge.state.models || []).map((m) => m.id || m.model); },
    get event() { return clone(event ?? state().lastEvent); },
  };

  const api = {
    __host: {
      log: (m) => { log(String(m)); return true; },
      toast: (m) => { bridge.toast?.(String(m)); return true; },
      sleep: (ms) => new Promise((r) => setTimeout(r, Math.min(Number(ms) || 0, 60000))),
      usage: () => clone(usage()),

      call: async (method, params) => {
        const m = String(method || '');
        if (!ALLOWED_CALL.test(m)) throw new Error(`不允许调用 ${m}（只开放会话/回合/模型/用量的读写）`);
        return clone(await call(m, params || {}));
      },

      newThread: async (opts) => {
        const o = opts || {};
        const current = state();
        const cwd = o.cwd || current.cwd || undefined;
        const model = o.model || current.model || undefined;
        const effort = o.effort || (model === current.model ? current.effort : undefined);
        const res = await call('thread/start', { cwd, model });
        const id = res?.thread?.id || null;
        if (!id) throw new Error('未收到新会话 ID');
        Object.assign(events.session(id), { cwd, model, effort });
        if (o.background !== true && selected() === bridge.state.threadId) bridge.switchThread?.(id);
        scope?.bind(id);
        log(`新会话 ${id}`);
        return id;
      },

      send: async (text, opts) => {
        const o = opts || {};
        const threadId = o.threadId || selected();
        if (!threadId) throw new Error('还没有会话，先 await api.newThread()');
        const current = state(threadId);
        const res = await call('turn/start', {
          threadId,
          input: [{ type: 'text', text: String(text) }],
          model: o.model || current.model || undefined,
          effort: o.effort || (!o.model || o.model === current.model ? current.effort : undefined),
        });
        return turnOf(res ?? {});
      },

      interrupt: async (id) => {
        const threadId = id || selected();
        const turnId = state(threadId).turnId;
        if (!threadId || !turnId) return false;
        await call('turn/interrupt', { threadId, turnId });
        return true;
      },

      archive: async (threadId) => {
        const id = threadId || selected();
        if (!id) return false;
        await call('thread/archive', { threadId: id });
        log(`已归档 ${id}`);
        return true;
      },

      remove: async (threadId) => {
        const id = threadId || selected();
        if (!id) throw new Error('要删哪个会话？');
        await call('thread/delete', { threadId: id });
        log(`已删除 ${id}`);
        return true;
      },

      list: async (opts) => {
        const res = await call('thread/list', opts || {});
        const rows = res?.data || res?.threads || [];
        return rows.map((t) => ({
          id: t.id, name: t.name || null, preview: t.preview || null,
          cwd: t.cwd || null, updatedAt: t.updatedAt ?? t.recencyAt ?? null,
        }));
      },

      read: async (threadId) => {
        const id = threadId || selected();
        if (!id) return null;
        const res = await call('thread/read', { threadId: id, includeTurns: false });
        return res?.thread ? { id: res.thread.id, name: res.thread.name || null, cwd: res.thread.cwd } : null;
      },

      wait: async (method, timeoutMs) => {
        const target = scope ?? events.scope(selected(), state().turnId);
        return clone(await target.wait(method, timeoutMs));
      },

      get: (k) => { scope?.check(); return data().read(dataScope, String(k)); },
      set: (k, v) => { scope?.check(); data().set(dataScope, String(k), v); return true; },
      snapshot: () => { scope?.check(); return data().snapshot(dataScope); },
      transact: (revision, changes = {}, removeKeys = []) => {
        scope?.check();
        return data().transact(dataScope, revision, changes, removeKeys);
      },

      stop,
      now: () => Date.now(),
      round: (n, d) => { const p = Math.pow(10, Number(d) || 0); return Math.round(Number(n) * p) / p; },
      min: (...a) => Math.min(...a),
      max: (...a) => Math.max(...a),
      abs: (n) => Math.abs(Number(n)),
      floor: (n) => Math.floor(Number(n)),
      json: (v) => JSON.stringify(v),
    },
  };

  return { ctx, api };
}

/* --------------------------------------------------------------- storage */

// Preserve malformed legacy definitions for editing, but never let missing or
// duplicate IDs silently share the ad-hoc/private persistent namespace.
export function scriptDataBinding(script, scripts) {
  const id = script?.id;
  if (typeof id !== 'string' || !id || id.length > 256 || id.trim() !== id ||
      /[\u0000-\u001f\u007f-\u009f]/u.test(id) || scripts.filter(item => item?.id === id).length !== 1) {
    throw new Error('脚本标识缺失或重复，请保留代码并新建唯一脚本后再运行');
  }
  return { pluginId: id };
}

export const DEFAULT_SCRIPTS = [
  {
    id: 'ctx-report',
    name: '上下文体检',
    trigger: 'manual',
    enabled: true,
    code: `// 读当前会话的数值，算出还剩多少
var w = ctx.window;
if (w == null) { api.log("还没有用量数据，先发一条消息"); return null; }
var free = w - ctx.used;
api.log("窗口 " + w + "，已用 " + ctx.used + "（" + api.round(ctx.used / w * 100, 1) + "%），剩 " + free);
api.log("本会话累计 " + ctx.usedTotal + " tokens，输出 " + ctx.output + "，缓存命中 " + ctx.cached);
if (free < 30000) { api.toast("上下文快满了，剩 " + free); }
return free;`,
  },
  {
    id: 'auto-handoff',
    name: '自动交接（阈值换会话）',
    trigger: 'turn/completed',
    enabled: false,
    code: `// 每轮结束后检查；剩余低于阈值就写摘要、开新会话、归档旧会话
var threshold = 30000;
var w = ctx.window;
if (w == null) { return null; }
var free = w - ctx.used;
if (free > threshold) { return free; }

var old = ctx.threadId;
api.log("剩余 " + free + " < " + threshold + "，开始交接");

await api.send("把当前进度、已做的决定、未完成项写成一份简短交接说明，直接输出正文，不要写文件。");
var done = await api.wait("turn/completed", 180000);
var summary = ctx.lastAgentText;
if (!summary || done.turn.error || done.turn.status != "completed") {
  api.toast("未取得有效摘要，已停止交接"); return null;
}

var next = await api.newThread({});
await api.send("接手上一个会话。交接说明：\\n" + summary + "\\n先确认你理解了，再继续未完成项。", { threadId: next });
var resumed = await api.wait("turn/completed", 180000);
if (resumed.turn.error || resumed.turn.status != "completed" || !ctx.lastAgentText) {
  api.toast("接管未确认，已保留旧会话"); return null;
}
await api.archive(old);
api.toast("已交接，新会话已就绪");
return next;`,
  },
  {
    id: 'error-watch',
    name: '报错翻译（429/503/上限）',
    trigger: 'error',
    enabled: true,
    code: `// 把上游错误翻译成能行动的提示
var e = ctx.lastError || {};
var msg = e.message || "";
var extra = e.additionalDetails || "";
var all = msg + " " + extra;
if (all.indexOf("100 次") >= 0) { api.toast("单会话调用到上限，需要新开会话"); }
else if (all.indexOf("429") >= 0) { api.toast("限流或并发满了，先停一会儿"); }
else if (all.indexOf("503") >= 0) { api.toast("站点算力紧张，优先级不够"); }
else if (all.indexOf("422") >= 0) { api.toast("推理档位不被上游接受，改成 high"); }
else if (msg) { api.toast(msg); }
api.log("错误：" + msg);
return msg;`,
  },
  {
    id: 'turn-counter',
    name: '轮数统计（到 90 轮提醒）',
    trigger: 'turn/completed',
    enabled: false,
    code: `// 站点单会话有累计调用上限，提前提醒
var n = ctx.turns;
if (n == 80) { api.toast("本会话已 80 轮，接近上限"); }
if (n >= 90) { api.log("已 " + n + " 轮，建议准备交接"); }
return n;`,
  },
];

export function loadScripts() {
  try {
    const raw = localStorage.getItem(STORE_KEY);
    const arr = raw ? JSON.parse(raw) : null;
    if (Array.isArray(arr) && arr.length) return arr;
  } catch { /* fall through */ }
  return DEFAULT_SCRIPTS.map((s) => ({ ...s }));
}

export function saveScripts(list) {
  localStorage.setItem(STORE_KEY, JSON.stringify(list));
}

export function resetScripts() {
  localStorage.removeItem(STORE_KEY);
  return DEFAULT_SCRIPTS.map((s) => ({ ...s }));
}

export { checkScript };
