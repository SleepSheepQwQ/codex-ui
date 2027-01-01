import { createTaskClient } from './task-client.js';

const client = createTaskClient();
const byId = id => document.getElementById(id);
const labels = { ready: '待领取', claimed: '已领取', pending_review: '待验收', archived: '已归档',
  paused: '已暂停', needs_reconcile: '待核对', rework_exhausted: '返工次数已用尽' };
let selectedId = null;
let working = false;
const field = (form, name) => form.elements.namedItem(name);
const value = (form, name) => field(form, name).value.trim();
const lines = text => text.split(/\r?\n/u).map(line => line.trim()).filter(Boolean);
const task = () => client.snapshot?.board.tasks.find(item => item.id === selectedId);

function message(text, error = false) {
  byId('status').textContent = text;
  byId('status').className = error ? 'error' : '';
}
function controls() {
  byId('refresh').disabled = working;
  byId('export').disabled = working || client.snapshot === null;
  for (const button of document.querySelectorAll('[data-mutation]')) {
    button.disabled = working || client.needsRefresh;
  }
  const current = task();
  if (current) {
    for (const button of byId('worker').querySelectorAll('button')) {
      button.disabled ||= button.value === 'claim' ? current.status !== 'ready' : current.status !== 'claimed';
    }
    for (const button of byId('review').querySelectorAll('button')) button.disabled ||= current.status !== 'pending_review';
    byId('pause').disabled ||= ['paused', 'archived', 'rework_exhausted'].includes(current.status);
    byId('resume').disabled ||= current.status !== 'paused';
    byId('reconcile').querySelector('button').disabled ||= current.status !== 'needs_reconcile';
  }
}
function renderSelected() {
  const current = task();
  byId('selected').hidden = !current;
  if (!current) return;
  byId('task-title').textContent = `${current.id} · ${current.title}`;
  byId('task-detail').textContent = `${labels[current.status]} · 进度 ${current.progress}% · 拆解深度 ${current.depth}\n` +
    `父任务：${current.parentId ?? '无'}\n依赖：${current.dependencies.join('、') || '无'}\n` +
    `当前领取：${current.claim ? `${current.claim.agentId} / ${current.claim.sessionId} / 序号 ${current.claim.token}` : '无'}\n\n${current.requirements}`;
  byId('checks').replaceChildren();
  current.acceptance.forEach((item, index) => {
    const row = document.createElement('li');
    const label = document.createElement('label');
    const check = document.createElement('input');
    check.type = 'checkbox'; check.checked = current.acceptanceChecks[index];
    check.disabled = current.status !== 'claimed';
    label.append(check, document.createTextNode(item)); row.append(label); byId('checks').append(row);
  });
  byId('history').textContent = JSON.stringify({ reports: current.reports, evidence: current.evidence,
    review: current.review, audit: client.snapshot.board.audit.filter(entry => entry.taskId === current.id) }, null, 2);
}
function render() {
  const snapshot = client.snapshot;
  for (const name of ['active', 'archived']) byId(name).replaceChildren();
  if (snapshot) {
    for (const current of snapshot.board.tasks) {
      const row = document.createElement('button');
      row.type = 'button'; row.className = 'task-row'; row.setAttribute('aria-current', String(current.id === selectedId));
      row.textContent = `${'　'.repeat(current.depth)}${current.id} · ${current.title} · ${labels[current.status]} · ${current.progress}%`;
      row.onclick = () => { selectedId = current.id; render(); };
      byId(current.status === 'archived' ? 'archived' : 'active').append(row);
    }
    if (!snapshot.board.tasks.length) byId('active').textContent = '暂无任务，可以先发布根任务。';
  }
  renderSelected(); controls();
}
async function perform(work, success) {
  if (working) return;
  working = true; controls();
  try {
    await work(); render();
    message(`${success} · 版本 ${client.snapshot.revision}`);
  } catch (error) {
    message(`${error.message}。若操作可能已提交，请刷新核对，不要直接重复。`, true);
  } finally { working = false; controls(); }
}
const execute = (command, args) => perform(() => client.execute(command, args), '已保存');
byId('refresh').onclick = () => perform(() => client.refresh(), '已刷新（不会自动派发）');
byId('publish').onsubmit = event => {
  event.preventDefault(); const form = event.currentTarget;
  const input = { id: value(form, 'id'), title: value(form, 'title'), requirements: value(form, 'requirements'),
    acceptance: lines(value(form, 'acceptance')), dependencies: lines(value(form, 'dependencies')),
    priority: Number(value(form, 'priority')) };
  for (const name of ['parentId', 'allowThirdLevelReason']) if (value(form, name)) input[name] = value(form, name);
  void execute('publish', [input]);
};
byId('worker').onsubmit = event => {
  event.preventDefault(); const form = event.currentTarget; const current = task();
  if (!current) return;
  const command = event.submitter?.value;
  const actor = { agentId: value(form, 'agentId') };
  if (command === 'claim') actor.sessionId = value(form, 'sessionId');
  else actor.claimToken = current.claim?.token;
  if (command === 'report') {
    if (value(form, 'progress')) actor.progress = Number(value(form, 'progress'));
    if (value(form, 'note')) actor.note = value(form, 'note');
    if (value(form, 'evidence')) actor.evidence = lines(value(form, 'evidence'));
    actor.acceptanceChecks = [...byId('checks').querySelectorAll('input')].map(check => check.checked);
  }
  if (['claim', 'report', 'submit'].includes(command)) void execute(command, [current.id, actor]);
};
byId('review').onsubmit = event => {
  event.preventDefault(); const form = event.currentTarget; if (!task()) return;
  if (!['accept', 'reject'].includes(event.submitter?.value)) return;
  void execute('review', [selectedId, { accepted: event.submitter?.value === 'accept',
    note: value(form, 'note'), reviewerId: value(form, 'reviewerId') }]);
};
byId('pause').onclick = () => {
  if (task() && window.confirm('暂停只撤销记录写入权，不会中断真实代理。确定暂停？')) void execute('pause', [selectedId]);
};
byId('resume').onclick = () => { if (task()) void execute('resume', [selectedId]); };
byId('reconcile').onsubmit = event => {
  event.preventDefault(); const form = event.currentTarget; if (!task()) return;
  void execute('reconcile', [selectedId, { confirmedStopped: field(form, 'confirmedStopped').checked, note: value(form, 'note') }]);
};
byId('export').onclick = () => {
  const url = URL.createObjectURL(new Blob([JSON.stringify(client.snapshot, null, 2)], { type: 'application/json' }));
  const link = document.createElement('a'); link.href = url; link.download = 'codex-ui-tasks.json';
  document.body.append(link); link.click(); link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
};
controls();
void perform(() => client.refresh(), '已读取');
