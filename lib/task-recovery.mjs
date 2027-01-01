// M4 的薄恢复决策契约，不是调度器或后台服务。
// 输入必须由未来的事务存储/宿主核实；这里不访问文件、时钟、网络或后端。
// schedulable 始终为 false：恢复快照不能成为重发或重新领取任务的授权。

const IN_FLIGHT = new Set(['claimed', 'sending', 'running', 'waiting']);
const TERMINAL = new Set(['completed', 'failed', 'cancelled']);
const KNOWN = new Set([...IN_FLIGHT, ...TERMINAL, 'pending', 'ready', 'paused', 'stopped', 'needs_reconcile']);

const object = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const validLease = lease => object(lease) && typeof lease.ownerId === 'string' &&
  lease.ownerId.length > 0 && Number.isSafeInteger(lease.epoch) && lease.epoch >= 0;

/**
 * record: { status, authorized, stopRequested, budget: { remainingRequests,
 *   remainingMs }, lease?: { ownerId, epoch } }
 * context: { reason?: 'restart'|'disconnect', currentLease?, leaseExpired? }
 * currentLease 表示宿主从权威存储读到的租约，不是旧执行者自己的声明。
 * epoch 只能识别旧拥有者；真正的写入端仍须校验 fencing token。
 * leaseExpired 只表示需要核对，绝不证明旧进程或后端回合已停止。
 */
export function planTaskRecovery(record, context = {}) {
  const reasons = [];
  const validRecord = object(record);
  const source = validRecord ? record : {};
  const recovery = object(context) ? context : {};
  const knownStatus = KNOWN.has(source.status);
  const inFlight = IN_FLIGHT.has(source.status);
  const terminal = TERMINAL.has(source.status);
  let status = knownStatus ? source.status : 'needs_reconcile';
  let ownership = 'unclaimed';
  let fenceRequired = false;

  if (!validRecord) reasons.push('invalid_record');
  if (!knownStatus) reasons.push('unknown_status');
  if (!object(context) || !['restart', 'disconnect'].includes(recovery.reason ?? 'restart')) {
    reasons.push('invalid_recovery_reason');
  }
  if (!terminal) reasons.push('recovery_review_required');
  if (inFlight) {
    status = 'needs_reconcile';
    ownership = 'unknown';
    fenceRequired = true;
    reasons.push('in_flight_result_unknown');
    if (source.status === 'sending') reasons.push('delivery_uncertain');
  }
  if (source.authorized !== true) reasons.push('authorization_required');
  if (source.stopRequested === true || source.status === 'stopped') reasons.push('stop_requested');
  if (source.status === 'paused') reasons.push('paused');
  if (terminal) reasons.push('terminal');

  const budget = source.budget;
  if (!object(budget) || budget.remainingRequests == null || budget.remainingMs == null) {
    reasons.push('budget_unknown');
  } else if (!Number.isSafeInteger(budget.remainingRequests) || !Number.isFinite(budget.remainingMs)) {
    reasons.push('invalid_budget');
  } else if (budget.remainingRequests <= 0 || budget.remainingMs <= 0) {
    reasons.push('budget_exhausted');
  }

  const lease = source.lease;
  const current = recovery.currentLease;
  if (lease != null || current != null) {
    if (!validLease(lease) || !validLease(current)) {
      ownership = 'unknown';
      fenceRequired = true;
      reasons.push('lease_unverified');
    } else if (lease.epoch < current.epoch) {
      ownership = 'stale';
      fenceRequired = true;
      reasons.push('stale_executor');
    } else if (lease.epoch > current.epoch || lease.ownerId !== current.ownerId) {
      ownership = 'conflict';
      fenceRequired = true;
      reasons.push('lease_conflict');
    } else {
      ownership = 'current';
    }
    if (fenceRequired && !terminal && source.status !== 'stopped') status = 'needs_reconcile';
  }
  if (recovery.leaseExpired === true) {
    reasons.push('lease_expired_not_stop_evidence');
    fenceRequired = true;
    if (!terminal && source.status !== 'stopped') status = 'needs_reconcile';
  }

  return { status, schedulable: false, reasons, ownership, executorState: 'unknown', fenceRequired };
}
