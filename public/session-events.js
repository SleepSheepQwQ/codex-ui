// Shared by the UI and script host. No DOM, socket or model dependencies.
export const threadOf = p => p.threadId ?? p.thread?.id ?? null;
export const turnOf = p => p.turnId ?? p.turn?.id ?? null;

export function createSessionEvents() {
  const sessions = new Map();
  const history = [];
  const completions = [];
  const seen = new Set();
  const pending = new Set();
  let sequence = 0;
  let generation = 0;

  function session(id) {
    if (!sessions.has(id)) {
      sessions.set(id, {
        threadId: id, turnId: null, turnCount: 0, usage: null, lastError: null,
        lastAgentText: null, textTurn: null, completed: new Set(),
      });
    }
    return sessions.get(id);
  }

  function accept(method, params, replay = false, eventId) {
    // IDs are assigned by the bridge before broadcast and survive WebSocket
    // replay. Never guess identity from text: identical deltas can be genuine.
    if (typeof eventId === 'string') {
      if (seen.has(eventId)) return false;
      seen.add(eventId);
      if (seen.size > 1024) seen.delete(seen.values().next().value);
    }
    const threadId = threadOf(params);
    const turnId = turnOf(params);
    if ((method === 'turn/started' || method === 'turn/completed') && (!threadId || !turnId)) return false;
    const s = threadId ? session(threadId) : null;
    let text = null;
    if (s) {
      if (method === 'turn/started' && turnId) {
        if (s.completed.has(turnId)) return false;
        s.turnId = turnId;
      }
      const current = !turnId || (!s.completed.has(turnId) && (!s.turnId || s.turnId === turnId));
      if (method === 'thread/tokenUsage/updated' && (!s.turnId || s.turnId === turnId)) s.usage = params.tokenUsage;
      if (method === 'error' && current) s.lastError = params.error ?? null;
      if (current && method === 'item/completed' && params.item?.type === 'agentMessage') {
        s.textTurn = turnId;
        s.lastAgentText = params.item.text ?? null;
      }
      if (method === 'turn/completed') {
        if (s.completed.has(turnId)) return false;
        s.completed.add(turnId);
        if (s.completed.size > 512) s.completed.delete(s.completed.values().next().value);
        s.turnCount++;
        if (s.turnId === turnId) s.turnId = null;
        if (current && params.turn?.error) s.lastError = params.turn.error;
        text = params.turn?.items?.findLast(i => i.type === 'agentMessage')?.text
          ?? (s.textTurn === turnId ? s.lastAgentText : null);
        if (!s.turnId) {
          s.lastAgentText = text;
          s.textTurn = turnId;
        }
      }
    }
    // A reconnect may repaint history, but cannot satisfy a live wait.
    if (replay) return true;
    const record = { sequence: ++sequence, method, params, threadId, turnId, text };
    history.push(record);
    if (history.length > 512) history.shift();
    if (method === 'turn/completed') {
      completions.push(record);
      if (completions.length > 512) completions.shift();
    }
    for (const waiter of pending) {
      if (waiter.matches(record)) waiter.finish(record);
    }
    return true;
  }

  function scope(threadId, turnId) {
    const connection = generation;
    let cursor = sequence;
    const target = {
      threadId, turnId,
      check() {
        if (connection !== generation) throw new Error('连接已变更，请核对会话后重试');
      },
      bind(id, turn = null) {
        target.check();
        target.threadId = id;
        target.turnId = turn;
        cursor = sequence;
        delete target.reply;
      },
      async wait(method, timeoutMs) {
        target.check();
        const ms = Math.max(1, Math.min(Number(timeoutMs) || 30000, 300000));
        const matches = r => r.sequence > cursor && r.method === method &&
          (!target.threadId || r.threadId === target.threadId) &&
          (!target.turnId || r.turnId === target.turnId);
        const regular = history.find(matches);
        const completed = method === 'turn/completed' ? completions.find(matches) : null;
        const cached = completed && (!regular || completed.sequence < regular.sequence) ? completed : regular;
        const record = cached ?? await new Promise((resolve, reject) => {
          function finish(result, error) {
            clearTimeout(timer);
            pending.delete(waiter);
            if (error) reject(error);
            else resolve(result);
          }
          const waiter = { matches, finish };
          const timer = setTimeout(() => finish(null, new Error(`等 ${method} 超时（${ms}ms）`)), ms);
          pending.add(waiter);
        });
        target.check();
        cursor = record.sequence;
        if (method === 'turn/completed') target.reply = record.text;
        return record.params;
      },
    };
    return target;
  }

  function disconnect() {
    generation++;
    history.length = 0;
    completions.length = 0;
    for (const waiter of pending) waiter.finish(null, new Error('连接中断，等待已取消'));
  }

  return { accept, scope, disconnect, session };
}
