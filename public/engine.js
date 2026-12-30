// codex-ui script engine
// Runs user scripts against the live app-server stream: read numbers, branch, act.
// No eval(). A tiny JS subset interpreter (AST walk) so a bad script can't touch
// the page, the bridge process, or the network.
//
// Async model: the walker is a generator. `await expr` yields a pending promise to
// the driver, which awaits it and resumes the walk with the resolved value. Host
// functions may also return promises; a bare (non-awaited) promise is an error, so
// scripts can't silently fire-and-forget a turn.

/* ------------------------------------------------------------------ lexer */

const KEYWORDS = new Set([
  'var', 'let', 'const', 'if', 'else', 'while', 'for', 'return', 'break',
  'continue', 'function', 'true', 'false', 'null', 'await',
]);

function lineOf(src, pos) {
  let line = 1;
  for (let i = 0; i < pos && i < src.length; i++) if (src[i] === '\n') line++;
  return line;
}

function tokenize(src) {
  const out = [];
  let i = 0;
  const n = src.length;
  const push = (type, value, start) => out.push({ type, value, start });
  while (i < n) {
    const c = src[i];
    if (c === ' ' || c === '\t' || c === '\r' || c === '\n') { i++; continue; }
    if (c === '/' && src[i + 1] === '/') { while (i < n && src[i] !== '\n') i++; continue; }
    if (c === '/' && src[i + 1] === '*') {
      const end = src.indexOf('*/', i + 2);
      i = end < 0 ? n : end + 2;
      continue;
    }
    if (c === '"' || c === "'" || c === '`') {
      const quote = c;
      let j = i + 1;
      let buf = '';
      while (j < n && src[j] !== quote) {
        if (src[j] === '\\') {
          const e = src[j + 1];
          buf += e === 'n' ? '\n' : e === 't' ? '\t' : e === 'r' ? '\r' : e;
          j += 2;
        } else { buf += src[j]; j++; }
      }
      if (j >= n) throw new Error(`第 ${lineOf(src, i)} 行：字符串没有结束`);
      push('str', buf, i);
      i = j + 1;
      continue;
    }
    if (/[0-9]/.test(c) || (c === '.' && /[0-9]/.test(src[i + 1] || ''))) {
      let j = i;
      while (j < n && /[0-9._]/.test(src[j])) j++;
      const raw = src.slice(i, j).replace(/_/g, '');
      const num = Number(raw);
      if (!Number.isFinite(num)) throw new Error(`第 ${lineOf(src, i)} 行：数字写法不对 ${raw}`);
      push('num', num, i);
      i = j;
      continue;
    }
    if (/[A-Za-z_$]/.test(c)) {
      let j = i;
      while (j < n && /[A-Za-z0-9_$]/.test(src[j])) j++;
      const word = src.slice(i, j);
      push(KEYWORDS.has(word) ? 'kw' : 'id', word, i);
      i = j;
      continue;
    }
    const three = src.slice(i, i + 3);
    if (three === '===' || three === '!==') { push('op', three, i); i += 3; continue; }
    const two = src.slice(i, i + 2);
    if (['==', '!=', '<=', '>=', '&&', '||', '+=', '-=', '*=', '/=', '=>'].includes(two)) {
      push('op', two, i); i += 2; continue;
    }
    if ('+-*/%<>=!?:.,;(){}[]'.includes(c)) { push('op', c, i); i++; continue; }
    throw new Error(`第 ${lineOf(src, i)} 行：看不懂的字符 ${c}`);
  }
  push('eof', null, n);
  return out;
}

/* ----------------------------------------------------------------- parser */

const PREC = {
  '||': 1, '&&': 2, '==': 3, '!=': 3, '===': 3, '!==': 3,
  '<': 4, '>': 4, '<=': 4, '>=': 4,
  '+': 5, '-': 5, '*': 6, '/': 6, '%': 6,
};

function parse(src) {
  const ts = tokenize(src);
  let p = 0;
  const peek = (k = 0) => ts[p + k];
  const at = (type, value) => {
    const t = ts[p];
    return t.type === type && (value === undefined || t.value === value);
  };
  const eat = (type, value) => {
    if (!at(type, value)) {
      const t = ts[p];
      throw new Error(`第 ${lineOf(src, t.start)} 行：这里应该是 ${value ?? type}，实际是 ${t.value ?? t.type}`);
    }
    return ts[p++];
  };
  const accept = (type, value) => (at(type, value) ? ts[p++] : null);

  function program() {
    const body = [];
    while (!at('eof')) body.push(statement());
    return { type: 'Program', body };
  }

  function block() {
    eat('op', '{');
    const body = [];
    while (!at('op', '}')) {
      if (at('eof')) throw new Error('少了一个 }');
      body.push(statement());
    }
    eat('op', '}');
    return { type: 'Block', body };
  }

  function statement() {
    if (at('op', '{')) return block();
    if (at('kw', 'var') || at('kw', 'let') || at('kw', 'const')) {
      p++;
      const name = eat('id').value;
      let init = null;
      if (accept('op', '=')) init = expression();
      accept('op', ';');
      return { type: 'Var', name, init };
    }
    if (at('kw', 'if')) {
      p++;
      eat('op', '(');
      const test = expression();
      eat('op', ')');
      const consequent = statement();
      let alternate = null;
      if (accept('kw', 'else')) alternate = statement();
      return { type: 'If', test, consequent, alternate };
    }
    if (at('kw', 'while')) {
      p++;
      eat('op', '(');
      const test = expression();
      eat('op', ')');
      return { type: 'While', test, body: statement() };
    }
    if (at('kw', 'for')) {
      p++;
      eat('op', '(');
      let init = null;
      if (!at('op', ';')) {
        init = (at('kw', 'var') || at('kw', 'let') || at('kw', 'const')) ? statement() : exprStatement(true);
      } else { p++; }
      const test = at('op', ';') ? null : expression();
      eat('op', ';');
      const update = at('op', ')') ? null : expression();
      eat('op', ')');
      return { type: 'For', init, test, update, body: statement() };
    }
    if (at('kw', 'function')) {
      p++;
      const name = eat('id').value;
      eat('op', '(');
      const params = [];
      while (!at('op', ')')) {
        params.push(eat('id').value);
        if (!accept('op', ',')) break;
      }
      eat('op', ')');
      return { type: 'Func', name, params, body: block() };
    }
    if (at('kw', 'return')) {
      p++;
      const arg = (at('op', ';') || at('op', '}') || at('eof')) ? null : expression();
      accept('op', ';');
      return { type: 'Return', arg };
    }
    if (at('kw', 'break')) { p++; accept('op', ';'); return { type: 'Break' }; }
    if (at('kw', 'continue')) { p++; accept('op', ';'); return { type: 'Continue' }; }
    return exprStatement(false);
  }

  function exprStatement(noSemi) {
    const expr = expression();
    if (!noSemi) accept('op', ';');
    return { type: 'ExprStmt', expr };
  }

  function expression() { return assign(); }

  function assign() {
    const left = binary(0);
    const t = peek();
    if (t.type === 'op' && ['=', '+=', '-=', '*=', '/='].includes(t.value)) {
      p++;
      const right = assign();
      if (left.type !== 'Ident' && left.type !== 'Member') {
        throw new Error(`第 ${lineOf(src, t.start)} 行：左边不能被赋值`);
      }
      return { type: 'Assign', op: t.value, target: left, value: right };
    }
    return left;
  }

  function binary(min) {
    let left = unary();
    for (;;) {
      const t = peek();
      if (t.type !== 'op' || !(t.value in PREC) || PREC[t.value] < min) break;
      p++;
      const right = binary(PREC[t.value] + 1);
      left = { type: 'Binary', op: t.value, left, right };
    }
    if (min === 0 && at('op', '?')) {
      p++;
      const yes = expression();
      eat('op', ':');
      const no = expression();
      return { type: 'Cond', test: left, yes, no };
    }
    return left;
  }

  function unary() {
    if (at('kw', 'await')) {
      p++;
      return { type: 'Await', arg: unary() };
    }
    if (at('op', '!') || at('op', '-') || at('op', '+')) {
      const op = ts[p++].value;
      return { type: 'Unary', op, arg: unary() };
    }
    return postfix(primary());
  }

  function postfix(node) {
    for (;;) {
      if (accept('op', '.')) {
        const t = ts[p++];
        if (t.type !== 'id' && t.type !== 'kw') throw new Error('点号后面要是名字');
        node = { type: 'Member', object: node, key: t.value, computed: false };
      } else if (accept('op', '[')) {
        const key = expression();
        eat('op', ']');
        node = { type: 'Member', object: node, key, computed: true };
      } else if (at('op', '(')) {
        p++;
        const args = [];
        while (!at('op', ')')) {
          args.push(expression());
          if (!accept('op', ',')) break;
        }
        eat('op', ')');
        node = { type: 'Call', callee: node, args };
      } else break;
    }
    return node;
  }

  function primary() {
    const t = peek();
    if (t.type === 'num' || t.type === 'str') { p++; return { type: 'Lit', value: t.value }; }
    if (t.type === 'kw' && (t.value === 'true' || t.value === 'false')) { p++; return { type: 'Lit', value: t.value === 'true' }; }
    if (t.type === 'kw' && t.value === 'null') { p++; return { type: 'Lit', value: null }; }
    if (t.type === 'id' && peek(1).value === '=>') {
      const name = ts[p++].value;
      eat('op', '=>');
      const body = at('op', '{') ? block() : expression();
      return { type: 'Arrow', params: [name], body };
    }
    if (t.type === 'id') { p++; return { type: 'Ident', name: t.value }; }
    if (t.type === 'op' && t.value === '(') {
      p++;
      if (at('op', ')') || (at('id') && (peek(1).value === ',' || peek(1).value === ')'))) {
        const save = p;
        const params = [];
        let ok = true;
        if (!at('op', ')')) {
          for (;;) {
            if (!at('id')) { ok = false; break; }
            params.push(ts[p++].value);
            if (!accept('op', ',')) break;
          }
        }
        if (ok && at('op', ')') && ts[p + 1] && ts[p + 1].value === '=>') {
          eat('op', ')'); eat('op', '=>');
          const body = at('op', '{') ? block() : expression();
          return { type: 'Arrow', params, body };
        }
        p = save;
      }
      const e = expression();
      eat('op', ')');
      return e;
    }
    if (t.type === 'op' && t.value === '[') {
      p++;
      const items = [];
      while (!at('op', ']')) {
        items.push(expression());
        if (!accept('op', ',')) break;
      }
      eat('op', ']');
      return { type: 'Array', items };
    }
    if (t.type === 'op' && t.value === '{') {
      p++;
      const props = [];
      while (!at('op', '}')) {
        const kt = ts[p++];
        if (kt.type !== 'id' && kt.type !== 'str' && kt.type !== 'kw') throw new Error('对象的键要是名字或字符串');
        eat('op', ':');
        props.push({ key: kt.value, value: expression() });
        if (!accept('op', ',')) break;
      }
      eat('op', '}');
      return { type: 'Object', props };
    }
    throw new Error(`第 ${lineOf(src, t.start)} 行：这里读不懂 ${t.value ?? t.type}`);
  }

  return program();
}

/* ------------------------------------------------------------ interpreter */

const BREAK = Symbol('break');
const CONTINUE = Symbol('continue');
class ReturnSignal { constructor(v) { this.value = v; } }

const MAX_STEPS = 500000;
const MAX_LOOP = 20000;

function makeEnv(parent = null) { return { vars: new Map(), parent }; }
function envGet(env, name) {
  for (let e = env; e; e = e.parent) if (e.vars.has(name)) return e.vars.get(name);
  throw new Error(`没有这个变量：${name}`);
}
function envSet(env, name, value) {
  for (let e = env; e; e = e.parent) if (e.vars.has(name)) { e.vars.set(name, value); return; }
  env.vars.set(name, value);
}
function envDeclare(env, name, value) { env.vars.set(name, value); }
function truthy(v) { return !!v; }

function applyBinary(op, a, b) {
  switch (op) {
    case '+': return (typeof a === 'string' || typeof b === 'string') ? String(a) + String(b) : a + b;
    case '-': return a - b;
    case '*': return a * b;
    case '/': return a / b;
    case '%': return a % b;
    case '<': return a < b;
    case '>': return a > b;
    case '<=': return a <= b;
    case '>=': return a >= b;
    case '==': return a == b;
    case '!=': return a != b;
    case '===': return a === b;
    case '!==': return a !== b;
    default: throw new Error(`不支持的运算 ${op}`);
  }
}

function isPlainData(v) {
  return v === null || ['string', 'number', 'boolean', 'undefined'].includes(typeof v)
    || Array.isArray(v) || (typeof v === 'object' && !v.__host);
}

// Member reads never climb the prototype chain and never return host functions.
function safeGet(obj, key) {
  if (obj === null || obj === undefined) throw new Error(`读不到 ${String(key)}（值是 ${obj}）`);
  if (typeof obj === 'string') {
    if (key === 'length') return obj.length;
    if (typeof key === 'number') return obj[key];
    return undefined;
  }
  if (Array.isArray(obj)) {
    if (key === 'length') return obj.length;
    if (typeof key === 'number') return obj[key];
    return undefined;
  }
  if (obj && obj.__host) {
    if (!Object.prototype.hasOwnProperty.call(obj, key)) return undefined;
    const v = obj[key];
    return typeof v === 'function' ? undefined : v;
  }
  if (typeof obj === 'object') {
    if (!Object.prototype.hasOwnProperty.call(obj, key)) return undefined;
    const v = obj[key];
    return typeof v === 'function' ? undefined : v;
  }
  return undefined;
}

const ARRAY_METHODS = ['push', 'pop', 'join', 'slice', 'indexOf', 'includes', 'map', 'filter', 'forEach', 'reduce', 'sort', 'reverse'];
const STRING_METHODS = ['slice', 'indexOf', 'includes', 'split', 'trim', 'toUpperCase', 'toLowerCase', 'replace', 'startsWith', 'endsWith'];
const NUMBER_METHODS = ['toFixed', 'toString'];

function hostMethod(obj, key) {
  if (obj && obj.__host) {
    const m = obj.__host[key];
    return typeof m === 'function' ? m : undefined;
  }
  if (Array.isArray(obj)) {
    if (!ARRAY_METHODS.includes(key)) return undefined;
    // Higher-order methods take script functions; those must run on the same
    // generator driver, so we return a generator the walker can delegate to.
    const ho = { map: 1, filter: 1, forEach: 1, reduce: 1 };
    if (ho[key]) {
      return (...args) => ({ __hostGen: { kind: key, obj, args } });
    }
    switch (key) {
      case 'push': return (...a) => obj.push(...a);
      case 'pop': return () => obj.pop();
      case 'join': return (s) => obj.join(s);
      case 'slice': return (a, b) => obj.slice(a, b);
      case 'indexOf': return (x) => obj.indexOf(x);
      case 'includes': return (x) => obj.includes(x);
      case 'sort': return () => obj.slice().sort();
      case 'reverse': return () => obj.slice().reverse();
      default: return undefined;
    }
  }
  if (typeof obj === 'string') {
    if (!STRING_METHODS.includes(key)) return undefined;
    const f = obj[key];
    return typeof f === 'function' ? (...a) => f.apply(obj, a) : undefined;
  }
  if (typeof obj === 'number') {
    if (!NUMBER_METHODS.includes(key)) return undefined;
    return (...a) => obj[key](...a);
  }
  if (obj && typeof obj === 'object') {
    const v = Object.prototype.hasOwnProperty.call(obj, key) ? obj[key] : undefined;
    return typeof v === 'function' && v.__scriptFn ? v : undefined;
  }
  return undefined;
}

// Generator walk. `yield promise` suspends until the driver resolves it.
function* walk(ast, globals, hooks) {
  const root = makeEnv();
  for (const [k, v] of Object.entries(globals)) envDeclare(root, k, v);
  let steps = 0;
  const tick = () => {
    if (++steps > MAX_STEPS) throw new Error('脚本跑太久（超过 50 万步），已停止');
    if (hooks.shouldStop && hooks.shouldStop()) throw new Error('脚本已被停止');
  };

  function* execBlock(body, env) {
    for (const st of body) {
      const r = yield* exec(st, env);
      if (r === BREAK || r === CONTINUE || r instanceof ReturnSignal) return r;
    }
    return undefined;
  }

  function* exec(node, env) {
    tick();
    switch (node.type) {
      case 'Program': return yield* execBlock(node.body, env);
      case 'Block': return yield* execBlock(node.body, makeEnv(env));
      case 'Var': envDeclare(env, node.name, node.init ? yield* ev(node.init, env) : null); return undefined;
      case 'ExprStmt': {
        const v = yield* ev(node.expr, env);
        if (v && typeof v.then === 'function') {
          throw new Error('异步调用要写 await，例如 await api.send(...)');
        }
        return undefined;
      }
      case 'If':
        if (truthy(yield* ev(node.test, env))) return yield* exec(node.consequent, env);
        if (node.alternate) return yield* exec(node.alternate, env);
        return undefined;
      case 'While': {
        let guard = 0;
        while (truthy(yield* ev(node.test, env))) {
          if (++guard > MAX_LOOP) throw new Error('循环超过 2 万次，已停止');
          tick();
          const r = yield* exec(node.body, env);
          if (r === BREAK) break;
          if (r instanceof ReturnSignal) return r;
        }
        return undefined;
      }
      case 'For': {
        const inner = makeEnv(env);
        if (node.init) yield* exec(node.init, inner);
        let guard = 0;
        while (node.test ? truthy(yield* ev(node.test, inner)) : true) {
          if (++guard > MAX_LOOP) throw new Error('循环超过 2 万次，已停止');
          tick();
          const r = yield* exec(node.body, inner);
          if (r === BREAK) break;
          if (r instanceof ReturnSignal) return r;
          if (node.update) yield* ev(node.update, inner);
        }
        return undefined;
      }
      case 'Return': return new ReturnSignal(node.arg ? yield* ev(node.arg, env) : null);
      case 'Break': return BREAK;
      case 'Continue': return CONTINUE;
      case 'Func': {
        const gen = function* (args) {
          const fe = makeEnv(env);
          node.params.forEach((p, i) => envDeclare(fe, p, args[i]));
          const r = yield* exec(node.body, fe);
          return r instanceof ReturnSignal ? r.value : undefined;
        };
        const fn = makeScriptFn(gen);
        envDeclare(env, node.name, fn);
        return undefined;
      }
      default: throw new Error(`不支持的语句 ${node.type}`);
    }
  }

  // Script functions run on the same driver so they can await too.
  function makeScriptFn(gen) {
    const fn = (...args) => ({ __scriptCall: gen, args });
    fn.__scriptFn = true;
    return fn;
  }

  function* callFn(fn, args, label) {
    if (fn && fn.__scriptFn) {
      const pending = fn(...args);
      return yield* pending.__scriptCall(pending.args);
    }
    if (typeof fn !== 'function') throw new Error(`${label} 不是可调用的函数`);
    const out = fn(...args);
    if (out && out.__hostGen) return yield* runHigherOrder(out.__hostGen);
    // A bare async call would silently fire-and-forget a turn. Auto-await it and
    // tell the author to be explicit, so side effects can't escape the script.
    if (out && typeof out.then === 'function') {
      const v = yield out;
      hooks.onWarn?.(`${label}(...) 是异步的，已自动等待；建议写成 await ${label}(...)`);
      return v;
    }
    return out;
  }

  // map/filter/forEach/reduce with script callbacks, driven step by step.
  function* runHigherOrder({ kind, obj, args }) {
    const f = args[0];
    if (!f || !f.__scriptFn) throw new Error(`${kind} 需要一个函数，例如 x => x*2`);
    const call = function* (a, b, c) {
      const pending = f(a, b, c);
      return yield* pending.__scriptCall(pending.args);
    };
    if (kind === 'map') {
      const out = [];
      for (let i = 0; i < obj.length; i++) out.push(yield* call(obj[i], i, obj));
      return out;
    }
    if (kind === 'filter') {
      const out = [];
      for (let i = 0; i < obj.length; i++) if (truthy(yield* call(obj[i], i, obj))) out.push(obj[i]);
      return out;
    }
    if (kind === 'forEach') {
      for (let i = 0; i < obj.length; i++) yield* call(obj[i], i, obj);
      return undefined;
    }
    let acc = args.length > 1 ? args[1] : obj[0];
    for (let i = args.length > 1 ? 0 : 1; i < obj.length; i++) acc = yield* call(acc, obj[i], i);
    return acc;
  }

  function* ev(node, env) {
    tick();
    switch (node.type) {
      case 'Lit': return node.value;
      case 'Ident': return envGet(env, node.name);
      case 'Array': {
        const out = [];
        for (const x of node.items) out.push(yield* ev(x, env));
        return out;
      }
      case 'Object': {
        const o = {};
        for (const p of node.props) o[p.key] = yield* ev(p.value, env);
        return o;
      }
      case 'Member': {
        const obj = yield* ev(node.object, env);
        const key = node.computed ? yield* ev(node.key, env) : node.key;
        return safeGet(obj, key);
      }
      case 'Unary': {
        const v = yield* ev(node.arg, env);
        if (node.op === '!') return !truthy(v);
        if (node.op === '-') return -v;
        return +v;
      }
      case 'Await': {
        const v = yield* ev(node.arg, env);
        if (v && typeof v.then === 'function') return yield v;
        if (v && v.__scriptCall) return yield* v.__scriptCall(v.args);
        return v;
      }
      case 'Binary': {
        if (node.op === '&&') return truthy(yield* ev(node.left, env)) ? yield* ev(node.right, env) : false;
        if (node.op === '||') { const l = yield* ev(node.left, env); return truthy(l) ? l : yield* ev(node.right, env); }
        const a = yield* ev(node.left, env);
        const b = yield* ev(node.right, env);
        return applyBinary(node.op, a, b);
      }
      case 'Cond': return truthy(yield* ev(node.test, env)) ? yield* ev(node.yes, env) : yield* ev(node.no, env);
      case 'Assign': {
        const value = yield* ev(node.value, env);
        if (value && typeof value.then === 'function') throw new Error('异步调用要写 await');
        if (node.target.type === 'Ident') {
          const name = node.target.name;
          let next = value;
          if (node.op !== '=') next = applyBinary(node.op.slice(0, 1), envGet(env, name), value);
          envSet(env, name, next);
          return next;
        }
        const obj = yield* ev(node.target.object, env);
        const key = node.target.computed ? yield* ev(node.target.key, env) : node.target.key;
        if (obj === null || typeof obj !== 'object' || obj.__host) throw new Error('只能给普通对象或数组的成员赋值');
        let next = value;
        if (node.op !== '=') next = applyBinary(node.op.slice(0, 1), safeGet(obj, key), value);
        obj[key] = next;
        return next;
      }
      case 'Arrow': {
        const gen = function* (args) {
          const fe = makeEnv(env);
          node.params.forEach((p, i) => envDeclare(fe, p, args[i]));
          if (node.body.type === 'Block') {
            const r = yield* exec(node.body, fe);
            return r instanceof ReturnSignal ? r.value : undefined;
          }
          return yield* ev(node.body, fe);
        };
        return makeScriptFn(gen);
      }
      case 'Call': {
        let fn;
        let label;
        if (node.callee.type === 'Member') {
          const obj = yield* ev(node.callee.object, env);
          const key = node.callee.computed ? yield* ev(node.callee.key, env) : node.callee.key;
          label = String(key);
          fn = hostMethod(obj, key);
        } else {
          label = node.callee.type === 'Ident' ? node.callee.name : '(匿名)';
          fn = yield* ev(node.callee, env);
        }
        const args = [];
        for (const a of node.args) args.push(yield* ev(a, env));
        return yield* callFn(fn, args, label);
      }
      default: throw new Error(`不支持的表达式 ${node.type}`);
    }
  }

  const r = yield* exec(ast, root);
  return r instanceof ReturnSignal ? r.value : undefined;
}

// Drive the generator: resolve every yielded promise, feed the value back.
async function drive(gen, hooks) {
  let input;
  let threw = null;
  for (;;) {
    const step = threw ? gen.throw(threw) : gen.next(input);
    threw = null;
    const { value, done } = step;
    if (done) return value;
    if (hooks.shouldStop && hooks.shouldStop()) { gen.return(undefined); throw new Error('脚本已被停止'); }
    try {
      input = await value;
    } catch (e) {
      threw = e;
      input = undefined;
    }
  }
}

/* ------------------------------------------------------------------ export */

// Keep the public parser independent: callers may mutate the returned AST.
// Cached programs are private and walk() always creates a fresh execution scope.
export function parseScript(src) { return parse(src); }

const grammarVersion = 1;
const programs = new Map();
let cachedUnits = 0;
function compile(src) {
  if (typeof src !== 'string' || src.length > 100000) return parse(src);
  const key = `${grammarVersion}:${src}`;
  if (programs.has(key)) {
    const program = programs.get(key);
    programs.delete(key);
    programs.set(key, program);
    return program;
  }
  const program = parse(src);
  programs.set(key, program);
  cachedUnits += key.length;
  while (programs.size > 16 || cachedUnits > 200000) {
    const oldest = programs.keys().next().value;
    programs.delete(oldest);
    cachedUnits -= oldest.length;
  }
  return program;
}

export function checkScript(src) {
  try { compile(src); return { ok: true }; }
  catch (e) { return { ok: false, error: e.message }; }
}

export async function runScript(src, globals, hooks = {}) {
  const ast = compile(src);
  return drive(walk(ast, globals, hooks), hooks);
}
