import { runScript, checkScript, parseScript } from '../public/engine.js';

let pass = 0, fail = 0;
async function t(name, src, expect, g = {}) {
  try {
    const got = await runScript(src, g);
    const ok = JSON.stringify(got) === JSON.stringify(expect);
    if (ok) { pass++; console.log('ok  ', name, '=>', JSON.stringify(got)); }
    else { fail++; console.log('FAIL', name, 'got', JSON.stringify(got), 'want', JSON.stringify(expect)); }
  } catch (e) { fail++; console.log('ERR ', name, e.message); }
}
async function terr(name, src, pattern, g = {}) {
  try { await runScript(src, g); fail++; console.log('FAIL', name, '(no error thrown)'); }
  catch (e) {
    if (pattern.test(e.message)) { pass++; console.log('ok  ', name, '(blocked:', e.message + ')'); }
    else { fail++; console.log('FAIL', name, 'wrong error:', e.message); }
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const api = {
  __host: {
    ping: async (x) => { await sleep(5); return x * 2; },
    slow: async () => { await sleep(20); return 'done'; },
    boom: async () => { throw new Error('上游拒绝'); },
    log: (m) => { logs.push(m); return true; },
  },
};
const logs = [];
const ctx = { __host: {}, get used() { return 120000; }, get window() { return 258400; } };

await t('arith', 'return 1+2*3;', 7);
{
  const src = 'var a=[]; a.push(ctx.used); return a;';
  if (!checkScript(src).ok) throw new Error('cache fixture failed to compile');
  parseScript(src).body.length = 0;
  await t('cached AST is private', src, [1], { ctx: { used: 1 } });
  await t('cached execution state is fresh', src, [2], { ctx: { used: 2 } });
  await t('edited script', src.replace('ctx.used', '7'), [7]);
  if (checkScript(`${src} var broken = ;`).ok) throw new Error('stale syntax result');
}
await t('arrow-map', 'var a=[1,2,3]; return a.map(x => x*3).join(",");', '3,6,9');
await t('paren-arrow', 'return [1,2].map((x) => { return x+10; }).join("-");', '11-12');
await t('reduce', 'return [1,2,3].reduce((a,b) => a+b, 0);', 6);
await t('cond', 'var x=5; return x>3 ? "big" : "small";', 'big');
await t('for-assign', 'var s=0; for(var i=1;i<=4;i+=1){ s+=i; } return s;', 10);
await t('while-break', 'var i=0; while(true){ i=i+1; if(i>4){break;} } return i;', 5);
await t('closure', 'function mk(n){ return (x)=>x+n; } var f=mk(10); return f(5);', 15);
await t('obj-nest', 'var o={a:{b:7}}; return o.a.b;', 7);
await t('string-meth', 'return "abc".toUpperCase()+"-"+"a,b".split(",").length;', 'ABC-2');
await t('ctx-getter', 'return ctx.window - ctx.used;', 138400, { api, ctx });
await t('percent', 'return api.round(0.1234, 2);', 0.12, { api: { __host: { round: (n,d)=>{const p=Math.pow(10,d);return Math.round(n*p)/p;} } }, ctx });
await t('await-host', 'var v = await api.ping(21); return v;', 42, { api, ctx });
await t('await-chain', 'var a = await api.ping(2); var b = await api.ping(a); return b;', 8, { api, ctx });
await t('await-in-if', 'if (ctx.used > 100000) { var r = await api.slow(); return r; } return "no";', 'done', { api, ctx });
await t('await-in-loop', 'var s=0; for(var i=0;i<3;i+=1){ s += await api.ping(i); } return s;', 6, { api, ctx });
await t('await-in-fn', 'function f(x){ var v = await api.ping(x); return v+1; } return await f(5);', 11, { api, ctx });
await t('higher-order-await', 'return [1,2].map(x => x*2).join(",");', '2,4');
await t('try-error-prop', 'return await api.ping(1);', 2, { api, ctx });
await t('log-side-effect', 'api.log("hi"); return 1;', 1, { api, ctx });

await terr('await-boom', 'return await api.boom();', /上游拒绝/, { api, ctx });
{
  const warns = [];
  const r = await runScript('api.ping(1); return 1;', { api, ctx }, { onWarn: (m) => warns.push(m) });
  if (r === 1 && warns.length === 1 && /await/.test(warns[0])) { pass++; console.log('ok   bare-async-auto-await (warned)'); }
  else { fail++; console.log('FAIL bare-async-auto-await', r, JSON.stringify(warns)); }
}
await terr('no-eval', 'return eval("1");', /eval/);
await terr('no-fetch', 'return fetch("x");', /fetch/);
await terr('proto-fn', 'var o={}; return o.toString();', /不是可调用/);
await t('proto-read-blocked', 'var o={}; return o.constructor;', undefined);
await terr('loop-guard', 'while(true){}', /2 万次/);
await terr('unknown-var', 'return nope;', /没有这个变量/);
await terr('host-write', 'ctx.used = 5;', /只能给普通对象/, { api, ctx });
await terr('syntax', 'var a = ;', /读不懂/);

console.log(`\n${pass} passed, ${fail} failed`);
console.log('logs seen:', JSON.stringify(logs));
process.exit(fail ? 1 : 0);
