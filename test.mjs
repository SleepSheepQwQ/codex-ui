import WebSocket from '/data/data/com.termux/files/home/codex-ui/node_modules/ws/index.js';

const ws = new WebSocket('ws://127.0.0.1:8787/ws');
let seq = 1;
const pending = new Map();
const seen = new Set();

function call(method, params) {
  const id = seq++;
  return new Promise((res, rej) => {
    pending.set(id, { res, rej });
    ws.send(JSON.stringify({ type: 'call', id, method, params: params || {} }));
    setTimeout(() => { if (pending.has(id)) { pending.delete(id); rej(new Error(method + ' timeout')); } }, 20000);
  });
}

ws.on('message', (raw) => {
  const m = JSON.parse(raw);
  if (m.type === 'result') { const p = pending.get(m.id); if (p) { pending.delete(m.id); p.res(m.result); } return; }
  if (m.type === 'error') { const p = pending.get(m.id); if (p) { pending.delete(m.id); p.rej(new Error(m.message)); } else console.log('ERRFRAME', m.message); return; }
  if (m.type === 'note') {
    seen.add(m.method);
    if (m.method === 'item/reasoning/textDelta') process.stdout.write('.');
    else if (m.method === 'item/agentMessage/delta') process.stdout.write('#');
    else console.log('\n  note:', m.method);
  }
  if (m.type === 'request') console.log('\n  REQUEST:', m.method, JSON.stringify(m.params).slice(0, 200));
});

ws.on('open', async () => {
  try {
    console.log('health:', await (await fetch('http://127.0.0.1:8787/api/health')).text());
    await call('initialize', { clientInfo: { name: 'probe', version: '1' }, capabilities: {} });
    const models = await call('model/list', {});
    console.log('\nmodels:', (models.data || []).map((m) => m.id).join(', '));
    const t = await call('thread/start', { cwd: process.env.HOME + '/workspace', model: 'deepseek-flash' });
    console.log('thread:', t.thread.id);
    const turn = await call('turn/start', {
      threadId: t.thread.id,
      model: 'deepseek-flash',
      input: [{ type: 'text', text: '只回复两个字：收到' }],
    });
    console.log('turn:', turn.turn.id, '→ waiting events\n');
    setTimeout(() => {
      console.log('\n\nnotifications seen:', [...seen].join(', '));
      process.exit(0);
    }, 14000);
  } catch (e) {
    console.error('FAIL:', e.message);
    process.exit(1);
  }
});
ws.on('error', (e) => { console.error('ws error', e.message); process.exit(1); });
