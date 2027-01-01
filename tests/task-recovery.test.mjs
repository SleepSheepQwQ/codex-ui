import assert from 'node:assert/strict';
import { test } from 'node:test';
import { planTaskRecovery } from '../lib/task-recovery.mjs';

const record = (status, extra = {}) => ({
  status, authorized: true, budget: { remainingRequests: 2, remainingMs: 1000 }, ...extra,
});
const lease = (ownerId, epoch) => ({ ownerId, epoch });

test('重启和断线的在途记录只进入核对，不自动重发或重新领取', () => {
  for (const reason of ['restart', 'disconnect']) {
    for (const status of ['claimed', 'sending', 'running', 'waiting']) {
      const result = planTaskRecovery(record(status), { reason });
      assert.equal(result.status, 'needs_reconcile');
      assert.equal(result.schedulable, false);
      assert.equal(result.executorState, 'unknown');
      assert.ok(result.reasons.includes('in_flight_result_unknown'));
      assert.equal(result.reasons.includes('delivery_uncertain'), status === 'sending');
    }
  }
});

test('未开始且已授权的记录也必须另经恢复核对，不能隐式派发旧任务', () => {
  for (const status of ['pending', 'ready']) {
    const result = planTaskRecovery(record(status));
    assert.equal(result.status, status);
    assert.equal(result.schedulable, false);
    assert.ok(result.reasons.includes('recovery_review_required'));
  }
});

test('终态、暂停及本地停止标记保留且不可调度', () => {
  for (const status of ['completed', 'failed', 'cancelled', 'paused', 'stopped']) {
    const result = planTaskRecovery(record(status));
    assert.equal(result.status, status);
    assert.equal(result.schedulable, false);
    assert.equal(result.executorState, 'unknown');
  }
  const stopping = planTaskRecovery(record('running', { stopRequested: true }));
  assert.equal(stopping.status, 'needs_reconcile');
  assert.ok(stopping.reasons.includes('stop_requested'));
});

test('未授权、预算未知或耗尽均保持阻断，恢复不会补充预算', () => {
  for (const authorized of [undefined, false, 'true']) {
    assert.ok(planTaskRecovery(record('ready', { authorized })).reasons.includes('authorization_required'));
  }
  for (const budget of [undefined, {}, { remainingRequests: 1 }]) {
    assert.ok(planTaskRecovery(record('ready', { budget })).reasons.includes('budget_unknown'));
  }
  for (const budget of [
    { remainingRequests: 0, remainingMs: 1000 },
    { remainingRequests: 1, remainingMs: 0 },
    { remainingRequests: -1, remainingMs: 1000 },
  ]) {
    const result = planTaskRecovery(record('ready', { budget }));
    assert.equal(result.schedulable, false);
    assert.ok(result.reasons.includes('budget_exhausted'));
  }
});

test('预算必须是有限数值，请求额度必须是安全整数', () => {
  for (const budget of [
    { remainingRequests: Infinity, remainingMs: 1000 },
    { remainingRequests: 1.5, remainingMs: 1000 },
    { remainingRequests: '1', remainingMs: 1000 },
    { remainingRequests: 1, remainingMs: NaN },
    { remainingRequests: 1, remainingMs: Infinity },
  ]) assert.ok(planTaskRecovery(record('ready', { budget })).reasons.includes('invalid_budget'));
});

test('旧 epoch 需要 fencing，租约超时不能证明旧执行者已停止', () => {
  const result = planTaskRecovery(record('running', { lease: lease('old', 4) }), {
    currentLease: lease('new', 5), leaseExpired: true,
  });
  assert.equal(result.ownership, 'stale');
  assert.equal(result.fenceRequired, true);
  assert.equal(result.executorState, 'unknown');
  assert.equal(result.status, 'needs_reconcile');
  assert.equal(result.schedulable, false);
  assert.ok(result.reasons.includes('stale_executor'));
  assert.ok(result.reasons.includes('lease_expired_not_stop_evidence'));
});

test('同 epoch 不同拥有者及倒退的权威快照均视为冲突', () => {
  for (const currentLease of [lease('other', 4), lease('worker', 3)]) {
    const result = planTaskRecovery(record('ready', { lease: lease('worker', 4) }), { currentLease });
    assert.equal(result.ownership, 'conflict');
    assert.equal(result.fenceRequired, true);
    assert.equal(result.status, 'needs_reconcile');
  }
});

test('匹配的租约只确认快照归属，不能证明执行者已停或允许重发', () => {
  const result = planTaskRecovery(record('sending', { lease: lease('worker', 4) }), {
    currentLease: lease('worker', 4),
  });
  assert.equal(result.ownership, 'current');
  assert.equal(result.executorState, 'unknown');
  assert.equal(result.status, 'needs_reconcile');
  assert.equal(result.schedulable, false);
  assert.equal(result.fenceRequired, true);
});

test('缺少权威租约或损坏的 fencing token 不按超时自动接管', () => {
  for (const [stored, currentLease] of [
    [lease('worker', 1), undefined],
    [undefined, lease('worker', 1)],
    [lease('', 1), lease('worker', 1)],
    [lease('worker', -1), lease('worker', 1)],
    [lease('worker', 1), lease('worker', 1.5)],
  ]) {
    const result = planTaskRecovery(record('ready', { lease: stored }), { currentLease });
    assert.equal(result.ownership, 'unknown');
    assert.equal(result.status, 'needs_reconcile');
    assert.equal(result.schedulable, false);
    assert.ok(result.reasons.includes('lease_unverified'));
  }
});

test('未知状态、无效记录和无效恢复上下文全部关闭调度', () => {
  for (const source of [null, [], 'running', record('future_status')]) {
    const result = planTaskRecovery(source);
    assert.equal(result.status, 'needs_reconcile');
    assert.equal(result.schedulable, false);
  }
  for (const context of [null, [], { reason: 'manual_dispatch' }]) {
    const result = planTaskRecovery(record('ready'), context);
    assert.ok(result.reasons.includes('invalid_recovery_reason'));
    assert.equal(result.schedulable, false);
  }
});

test('恢复只输出新决策，不修改调用者的任务、授权、额度或租约', () => {
  const source = Object.freeze(record('running', {
    budget: Object.freeze({ remainingRequests: 2, remainingMs: 1000 }),
    lease: Object.freeze(lease('worker', 1)),
  }));
  const context = Object.freeze({ currentLease: Object.freeze(lease('next', 2)) });
  const before = JSON.stringify({ source, context });
  const first = planTaskRecovery(source, context);
  first.reasons.push('caller_change');
  assert.equal(JSON.stringify({ source, context }), before);
  assert.ok(!planTaskRecovery(source, context).reasons.includes('caller_change'));
});
