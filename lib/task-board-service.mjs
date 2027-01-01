import {
  closeSync, constants, fstatSync, fsyncSync, lstatSync, mkdirSync, openSync,
  readSync, realpathSync, renameSync, unlinkSync, writeFileSync,
} from 'node:fs';
import { basename, dirname, join, resolve } from 'node:path';
import { randomUUID } from 'node:crypto';
import { createPluginData, PLUGIN_DATA_LIMITS } from '../public/plugin-data.js';
import { createTaskBoard } from '../public/task-board.js';

const MAX_BODY_BYTES = 64 * 1024;
const COMMANDS = Object.freeze({ publish: 1, claim: 2, report: 2, submit: 2, review: 2, pause: 1, resume: 1, reconcile: 2 });
const fail = (code, message) => { throw Object.assign(new Error(message), { code }); };
const sameFile = (a, b) => a.dev === b.dev && a.ino === b.ino;

// 一个进程内同步串行；跨实例/进程通过独占锁拒绝第二写者，不猜测 PID 或锁龄。
// 崩溃留下的 .lock 必须由管理员核实所有者已退出后显式清理。
export function createTaskBoardService({ file } = {}) {
  if (typeof file !== 'string' || !file || file.includes('\0')) {
    fail('INVALID_OPTIONS', '任务板需要独立的持久化文件');
  }
  const requestedFile = resolve(file);
  let location, lockPath, lockFd, lockStat, board;
  let closed = false;

  function assertOwned() {
    if (closed) fail('SERVICE_CLOSED', '任务板服务已关闭');
    if (lockFd === undefined) return;
    let current;
    try { current = lstatSync(lockPath); } catch {
      fail('LOCK_LOST', '任务板独占锁已变更，请人工核对后重启服务');
    }
    if (!current.isFile() || !sameFile(current, lockStat)) {
      fail('LOCK_LOST', '任务板独占锁已变更，请人工核对后重启服务');
    }
  }

  function acquire() {
    assertOwned();
    if (board) return board;
    // 构造时不触碰文件：任务数据或锁损坏不能影响未使用任务板的聊天请求。
    if (lockFd === undefined) {
      try {
        mkdirSync(dirname(requestedFile), { recursive: true });
        location = join(realpathSync(dirname(requestedFile)), basename(requestedFile));
        lockPath = `${location}.lock`;
        lockFd = openSync(lockPath, 'wx', 0o600);
      } catch (error) {
        if (error.code === 'EEXIST') fail('LOCKED', '任务板已被占用；遗留锁需要人工核对，服务不会自动抢占');
        fail('STORAGE_UNAVAILABLE', '任务板持久化存储不可用');
      }
      try {
        lockStat = fstatSync(lockFd);
        writeFileSync(lockFd, JSON.stringify({ version: 1, pid: process.pid, startedAt: new Date().toISOString() }));
        fsyncSync(lockFd);
      } catch {
        // 没有可证明的完整锁状态时保留锁，避免错误地释放其他所有者。
        try { closeSync(lockFd); } catch {}
        lockFd = undefined;
        fail('STORAGE_UNAVAILABLE', '任务板独占锁初始化失败，需要人工核对');
      }
    }

    const storage = {
      getItem() {
        assertOwned();
        let fd;
        try {
          // NONBLOCK 防止误放入 FIFO/设备后阻塞整个 Node 事件循环；随后只接受普通文件。
          fd = openSync(location, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0));
          const stat = fstatSync(fd);
          if (!stat.isFile() || stat.nlink !== 1) fail('CORRUPT_DATA', '任务数据必须是独立的普通文件');
          const max = PLUGIN_DATA_LIMITS.maxTotalBytes;
          if (stat.size > max) fail('LIMIT_EXCEEDED', '任务数据超过大小上限');
          const buffer = Buffer.alloc(max + 1);
          let length = 0;
          while (length < buffer.length) {
            const count = readSync(fd, buffer, length, buffer.length - length, null);
            if (count === 0) break;
            length += count;
          }
          if (length > max) fail('LIMIT_EXCEEDED', '任务数据超过大小上限');
          return new TextDecoder('utf-8', { fatal: true }).decode(buffer.subarray(0, length));
        } catch (error) {
          if (error.code === 'ENOENT') return null;
          throw error;
        } finally {
          if (fd !== undefined) closeSync(fd);
        }
      },
      setItem(_key, raw) {
        assertOwned();
        const temp = `${location}.tmp-${randomUUID()}`;
        let fd, committed = false;
        try {
          fd = openSync(temp, 'wx', 0o600);
          writeFileSync(fd, raw, 'utf8');
          fsyncSync(fd);
          closeSync(fd);
          fd = undefined;
          assertOwned();
          renameSync(temp, location);
          // rename 是提交点；之后不得执行可能失败并把已提交状态报告为失败的动作。
          committed = true;
        } finally {
          if (!committed) {
            if (fd !== undefined) { try { closeSync(fd); } catch {} }
            try { unlinkSync(temp); } catch {}
          }
        }
      },
    };
    board = createTaskBoard({ store: createPluginData(storage), pluginId: 'task-board' });
    return board;
  }

  return Object.freeze({
    snapshot() { return acquire().snapshot(); },
    execute(command, args, expectedRevision) {
      if (typeof command !== 'string' || !Object.hasOwn(COMMANDS, command)) fail('INVALID_COMMAND', '不支持此手动任务命令');
      if (!Array.isArray(args) || args.length !== COMMANDS[command]) fail('INVALID_ARGUMENTS', '任务命令参数数量不正确');
      if (!Number.isSafeInteger(expectedRevision) || expectedRevision < 0) fail('INVALID_REVISION', 'expectedRevision 必须是非负安全整数');
      const target = acquire();
      // 只允许固定命令；字段、状态转换与权限由任务板核心校验。
      return target[command](...args, expectedRevision);
    },
    close() {
      if (closed) return;
      closed = true;
      if (lockFd === undefined) return;
      try {
        const current = lstatSync(lockPath);
        if (current.isFile() && sameFile(current, lockStat)) unlinkSync(lockPath);
      } catch {}
      try { closeSync(lockFd); } catch {}
      lockFd = undefined;
    },
  });
}

function headerCount(req, name) {
  let count = 0;
  for (let i = 0; i < (req.rawHeaders?.length ?? 0); i += 2) {
    if (req.rawHeaders[i].toLowerCase() === name) count++;
  }
  return count;
}

function sameOrigin(req, fixedOrigin, required) {
  const host = req.headers.host;
  const origin = req.headers.origin;
  if (typeof host !== 'string' || !host || headerCount(req, 'host') !== 1) return false;
  const expected = `http://${host}`;
  try { if (new URL(expected).origin !== expected) return false; } catch { return false; }
  if (fixedOrigin !== undefined && expected !== fixedOrigin) return false;
  if (origin === undefined) return !required;
  return headerCount(req, 'origin') === 1 && typeof origin === 'string' && origin === expected
    && (fixedOrigin === undefined || origin === fixedOrigin);
}

function readBody(req, timeoutMs) {
  return new Promise((resolveBody, reject) => {
    let length = 0;
    const chunks = [];
    // 绝对总时限而非空闲时限；持续滴入字节不能无限延长手动命令的正文读取。
    const timer = setTimeout(() => {
      cleanup(); req.resume();
      reject(Object.assign(new Error('请求正文读取超时'), { code: 'BODY_TIMEOUT' }));
    }, timeoutMs);
    timer.unref();
    function cleanup() {
      clearTimeout(timer);
      req.off('data', data); req.off('end', end); req.off('error', error); req.off('aborted', aborted);
    }
    function error() { cleanup(); reject(Object.assign(new Error('请求正文读取失败'), { code: 'INVALID_BODY' })); }
    function aborted() { error(); }
    function data(chunk) {
      length += chunk.length;
      if (length > MAX_BODY_BYTES) {
        cleanup(); req.resume();
        reject(Object.assign(new Error('请求正文超过大小上限'), { code: 'BODY_TOO_LARGE' }));
      } else chunks.push(chunk);
    }
    function end() { cleanup(); resolveBody(Buffer.concat(chunks, length)); }
    req.on('data', data); req.on('end', end); req.on('error', error); req.on('aborted', aborted);
  });
}

const unavailable = /^(STORAGE_|CORRUPT_DATA$|UNSUPPORTED_VERSION$|LOCKED$|LOCK_LOST$|SERVICE_CLOSED$|INVALID_STORE$|INVALID_STORAGE$)/u;
function publicError(error) {
  const code = typeof error?.code === 'string' && /^[A-Z_]+$/u.test(error.code) ? error.code : 'TASK_SERVICE_FAILED';
  const status = code === 'REVISION_CONFLICT' ? 409 : code === 'BODY_TOO_LARGE' ? 413 : code === 'BODY_TIMEOUT' ? 408
    : code === 'ORIGIN_REJECTED' ? 403 : code === 'METHOD_NOT_ALLOWED' ? 405
      : code === 'UNSUPPORTED_MEDIA_TYPE' ? 415 : unavailable.test(code) || code === 'TASK_SERVICE_FAILED' ? 503 : 400;
  // 文件系统/底层异常文本可能包含本地路径，HTTP 从不原样输出异常消息。
  const message = status === 503 ? '任务板暂不可用，请检查持久化数据或独占锁'
    : status === 409 ? '任务板已更新，请重新读取后明确决定'
      : status === 403 ? '任务板仅接受同源请求' : '任务请求被拒绝，请检查命令、参数和请求格式';
  return { status, body: { code, message } };
}

// 无 CORS、无 RPC、无模型调用；此适配器仅提供显式的手动任务命令。
export function createTaskBoardHttpHandler({ service, origin, bodyTimeoutMs = 10_000 } = {}) {
  if (!service || typeof service.snapshot !== 'function' || typeof service.execute !== 'function') {
    fail('INVALID_OPTIONS', '缺少任务板服务');
  }
  if (!Number.isSafeInteger(bodyTimeoutMs) || bodyTimeoutMs < 1 || bodyTimeoutMs > 10_000) {
    fail('INVALID_OPTIONS', '任务正文时限必须是 1 到 10000 毫秒的有限整数');
  }
  if (origin !== undefined) {
    let parsed;
    try { parsed = new URL(origin); } catch {}
    if (!parsed || parsed.protocol !== 'http:' || parsed.origin !== origin) fail('INVALID_OPTIONS', '任务板来源必须是完整 HTTP origin');
  }
  return async function handle(req, res) {
    const pathname = req.url?.split('?')[0];
    if (pathname !== '/api/tasks' && pathname !== '/api/tasks/command') return false;
    const send = (status, body) => {
      // 正文超时后拒绝复用该连接，让 Node 在响应完成后关闭尚未结束的上传。
      if (status === 408) res.shouldKeepAlive = false;
      res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff',
        ...(status === 408 ? { Connection: 'close' } : {}) });
      res.end(JSON.stringify(body));
    };
    try {
      const write = pathname === '/api/tasks/command';
      if (req.method !== (write ? 'POST' : 'GET')) fail('METHOD_NOT_ALLOWED', '不支持此方法');
      if (!sameOrigin(req, origin, write)) fail('ORIGIN_REJECTED', '请求不是同源');
      if (!write) { send(200, service.snapshot()); return true; }
      if (headerCount(req, 'content-type') !== 1 || !/^application\/json(?:\s*;\s*charset=utf-8)?$/iu.test(req.headers['content-type'] ?? '')) {
        fail('UNSUPPORTED_MEDIA_TYPE', '只接受 UTF-8 JSON');
      }
      const contentLength = req.headers['content-length'];
      if (contentLength !== undefined && (!/^\d+$/u.test(contentLength) || Number(contentLength) > MAX_BODY_BYTES)) {
        fail('BODY_TOO_LARGE', '请求正文超过大小上限');
      }
      let body;
      const bytes = await readBody(req, bodyTimeoutMs);
      try { body = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes)); } catch {
        fail('INVALID_BODY', '请求正文不是合法 UTF-8 JSON');
      }
      if (!body || typeof body !== 'object' || Array.isArray(body)
        || Object.keys(body).sort().join(',') !== 'args,command,expectedRevision') fail('INVALID_BODY', '任务请求字段无效');
      send(200, service.execute(body.command, body.args, body.expectedRevision));
    } catch (error) {
      req.resume();
      const result = publicError(error);
      send(result.status, result.body);
    }
    return true;
  };
}
