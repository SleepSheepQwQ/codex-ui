import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createTaskClient } from '../public/task-client.js';

test('手动任务完整闭环经过真实桥HTTP、客户端和文件，正常重启不重复领取', { timeout: 15000 }, async t => {
  const temporary = await mkdtemp(join(tmpdir(), 'codex-task-workflow-'));
  const file = join(temporary, 'tasks.json');
  let bridge;
  async function stop() {
    if (!bridge || bridge.exitCode !== null || bridge.signalCode !== null) return;
    const exited = once(bridge, 'exit');
    bridge.kill('SIGTERM');
    assert.deepEqual(await exited, [0, null]);
  }
  t.after(async () => { await stop(); await rm(temporary, { recursive: true, force: true }); });
  async function start() {
    bridge = spawn(process.execPath, ['server.mjs'], {
      env: { ...process.env, PORT: '0', HOST: '127.0.0.1', CODEX_BIN: process.execPath,
        CODEX_CWD: fileURLToPath(new URL('./fixtures/', import.meta.url)),
        CODEX_UI_TASKS: '1', CODEX_UI_TASKS_FILE: file },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    let errors = '';
    bridge.stderr.on('data', chunk => { errors += chunk; });
    for await (const line of createInterface({ input: bridge.stdout })) {
      if (!line.startsWith('[bridge] http://')) continue;
      const base = line.split(' ')[1];
      const client = createTaskClient((url, options) => fetch(base + url, { ...options,
        headers: { ...options?.headers, Origin: base } }));
      return { base, client };
    }
    assert.fail(`桥未监听：${errors}`);
  }
  let { base, client } = await start();
  assert.match(await (await fetch(base + '/tasks.html')).text(), /任务栏/u);
  await client.refresh();
  assert.equal(client.snapshot.revision, 0);
  await client.execute('publish', [{ id: 'root', title: '根任务', requirements: '保留原始要求', acceptance: ['集成测试通过'] }]);
  await client.execute('publish', [{ id: 'child', title: '独立成果', parentId: 'root',
    requirements: '完成并提交证据', acceptance: ['子项测试通过'] }]);
  await client.execute('claim', ['child', { agentId: 'worker', sessionId: 'session-1' }]);
  const stale = client.snapshot.revision;
  const token = client.snapshot.board.tasks.find(task => task.id === 'child').claim.token;
  await stop();
  ({ base, client } = await start());
  await client.refresh();
  assert.equal(client.snapshot.revision, stale);
  assert.equal(client.snapshot.board.tasks.find(task => task.id === 'child').claim.token, token);
  const rival = createTaskClient((url, options) => fetch(base + url, { ...options,
    headers: { ...options?.headers, Origin: base } }));
  await rival.refresh();
  await assert.rejects(rival.execute('claim', ['child', { agentId: 'other', sessionId: 'session-2' }]),
    { code: 'INVALID_STATE' });
  await client.execute('report', ['child', { agentId: 'worker', claimToken: token,
    progress: 100, acceptanceChecks: [true], note: '已实现', evidence: ['离线测试记录'] }]);
  await client.execute('submit', ['child', { agentId: 'worker', claimToken: token }]);
  assert.equal(client.snapshot.board.tasks.find(task => task.id === 'child').status, 'pending_review');
  await client.execute('review', ['child', { reviewerId: 'independent', accepted: true, note: '子项独立通过' }]);
  await client.execute('claim', ['root', { agentId: 'integrator', sessionId: 'session-3' }]);
  const rootToken = client.snapshot.board.tasks.find(task => task.id === 'root').claim.token;
  assert.ok(rootToken > token);
  await client.execute('submit', ['root', { agentId: 'integrator', claimToken: rootToken }]);
  await client.execute('review', ['root', { reviewerId: 'independent', accepted: true, note: '完成根任务集成验证' }]);
  const done = client.snapshot;
  assert.ok(done.board.tasks.every(task => task.status === 'archived'));
  const raw = JSON.parse(await readFile(file, 'utf8'));
  assert.deepEqual(raw.scopes[0].values.board.audit, done.board.audit);
  await stop();
  ({ client } = await start());
  await client.refresh();
  assert.deepEqual(client.snapshot, done);
});
