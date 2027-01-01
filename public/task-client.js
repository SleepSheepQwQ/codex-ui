// 手动任务栏客户端。失败后必须显式刷新，不重试可能已提交的命令。
export function createTaskClient(fetcher = globalThis.fetch) {
  let current = null;
  let busy = false;
  let needsRefresh = true;
  const states = new Set(['ready', 'claimed', 'pending_review', 'archived', 'paused', 'needs_reconcile', 'rework_exhausted']);
  const texts = items => Array.isArray(items) && items.every(item => typeof item === 'string');
  function validSnapshot(value) {
    // 这里只核验页面依赖的响应形状；权威状态机与写入校验仍在服务端。
    if (!Number.isSafeInteger(value?.revision) || value.revision < 0 || !Array.isArray(value.board?.tasks)
      || value.board.tasks.length > 48 || !Array.isArray(value.board.audit)
      || value.board.audit.some(entry => entry === null || typeof entry !== 'object')) return false;
    const ids = new Set();
    return value.board.tasks.every(item => {
      if (!item || typeof item.id !== 'string' || ids.has(item.id)) return false;
      ids.add(item.id);
      return typeof item.title === 'string' && typeof item.requirements === 'string' && states.has(item.status)
        && Number.isFinite(item.progress) && item.progress >= 0 && item.progress <= 100
        && Number.isSafeInteger(item.depth) && item.depth >= 0 && item.depth <= 3
        && (item.parentId === null || typeof item.parentId === 'string') && texts(item.dependencies)
        && texts(item.acceptance) && Array.isArray(item.acceptanceChecks)
        && item.acceptanceChecks.length === item.acceptance.length
        && item.acceptanceChecks.every(check => typeof check === 'boolean')
        && Array.isArray(item.reports) && texts(item.evidence)
        && (item.claim === null || (typeof item.claim?.agentId === 'string' && typeof item.claim.sessionId === 'string'
          && Number.isSafeInteger(item.claim.token) && item.claim.token > 0));
    });
  }
  async function request(url, options) {
    const response = await fetcher(url, { ...options, credentials: 'same-origin', cache: 'no-store' });
    if (response.status === 404) throw new Error('任务服务未开启，请检查 CODEX_UI_TASKS=1 后重新启动桥');
    const value = await response.json();
    if (!response.ok) {
      const detail = value.error ?? value;
      const error = new Error(detail.message || '任务服务拒绝了操作');
      error.code = detail.code || 'REQUEST_FAILED';
      throw error;
    }
    if (!validSnapshot(value)) {
      throw new Error('任务服务返回了无效快照，请核对服务版本');
    }
    return value;
  }
  async function serial(work) {
    if (busy) throw new Error('上一项任务操作尚未结束');
    busy = true;
    try { return await work(); }
    finally { busy = false; }
  }
  return Object.freeze({
    get snapshot() { return current === null ? null : structuredClone(current); },
    get needsRefresh() { return needsRefresh; },
    get busy() { return busy; },
    refresh: () => serial(async () => {
      // 刷新失败时不能继续使用旧版本写入。
      needsRefresh = true;
      const value = await request('/api/tasks');
      current = value;
      needsRefresh = false;
      return structuredClone(value);
    }),
    execute: (command, args) => serial(async () => {
      if (needsRefresh || current === null) throw new Error('请先刷新并核对任务状态');
      needsRefresh = true;
      const value = await request('/api/tasks/command', {
        method: 'POST', headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ command, args, expectedRevision: current.revision }),
      });
      if (value.revision !== current.revision + 1) throw new Error('任务提交版本异常，请刷新核对，不要重复提交');
      current = value;
      needsRefresh = false;
      return structuredClone(value);
    }),
  });
}
