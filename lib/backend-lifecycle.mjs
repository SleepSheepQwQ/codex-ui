import { EventEmitter } from 'node:events';

/**
 * 单个 stdio 后端的有界生命周期。构造不启动进程；调用方取得监听地址后再 start。
 * spawnBackend 和计时器可注入，组件不访问网络，也不重发任何应用请求。
 * 重启预算属于整个实例，成功启动不会恢复预算。
 */
export class BackendLifecycle extends EventEmitter {
  constructor({ spawnBackend, setTimer = setTimeout, clearTimer = clearTimeout,
    maxRestarts = 5, baseDelayMs = 700, maxDelayMs = 10000, stopGraceMs = 3000,
    maxLineBytes = 4 * 1024 * 1024 } = {}) {
    super();
    if (typeof spawnBackend !== 'function') throw new TypeError('spawnBackend is required');
    for (const [key, value] of Object.entries({ maxRestarts, baseDelayMs, maxDelayMs, stopGraceMs })) {
      if (!Number.isSafeInteger(value) || value < 0) throw new TypeError(`${key} must be a nonnegative integer`);
    }
    if (!Number.isSafeInteger(maxLineBytes) || maxLineBytes < 1) throw new TypeError('maxLineBytes must be a positive integer');
    this.spawnBackend = spawnBackend;
    this.setTimer = setTimer;
    this.clearTimer = clearTimer;
    this.maxRestarts = maxRestarts;
    this.baseDelayMs = baseDelayMs;
    this.maxDelayMs = maxDelayMs;
    this.stopGraceMs = stopGraceMs;
    this.maxLineBytes = maxLineBytes;
    this.state = 'idle';
    this.generation = 0;
    this.restartsUsed = 0;
    this.active = null;
    this.retryTimer = null;
    this.stopping = false;
    this.stopPromise = null;
  }

  get running() { return this.state === 'running' && this.active !== null; }
  get child() { return this.active?.child ?? null; }

  _state(state, details = {}) {
    this.state = state;
    this.emit('state', { state, generation: this.generation, restartsUsed: this.restartsUsed, ...details });
  }

  start() {
    if (this.state !== 'idle' || this.stopping) return false;
    this._spawn();
    return true;
  }

  _spawn() {
    if (this.stopping) return;
    const token = { generation: ++this.generation, child: null, buffer: '', bufferBytes: 0, ended: false, unavailable: false, killTimer: null };
    this.active = token;
    this._state('starting');
    if (this.stopping) { this._finish(token, {}); return; }
    try {
      token.child = this.spawnBackend(token.generation);
    } catch (error) {
      this._finish(token, { error });
      return;
    }
    const child = token.child;
    child.once('spawn', () => {
      if (this.active !== token || token.ended) return;
      if (this.stopping) { this._terminate(token); return; }
      this._state('running', { pid: child.pid ?? null });
    });
    child.stdout?.setEncoding('utf8');
    child.stdout?.on('data', chunk => {
      if (this.active !== token || !this.running) return;
      const text = String(chunk);
      let offset = 0;
      while (offset < text.length && this.active === token && this.running) {
        const nl = text.indexOf('\n', offset);
        const fragment = text.slice(offset, nl < 0 ? text.length : nl);
        const bytes = Buffer.byteLength(fragment, 'utf8');
        // 在拼接之前按 UTF-8 字节数拒绝，未带换行的输出也不能无限积累。
        if (bytes > this.maxLineBytes - token.bufferBytes) {
          this._transportFailure(token, Object.assign(new Error(`codex stdio line exceeds ${this.maxLineBytes} bytes`), { code: 'BACKEND_LINE_TOO_LARGE' }));
          return;
        }
        token.buffer += fragment;
        token.bufferBytes += bytes;
        if (nl < 0) return;
        const line = token.buffer.trim();
        token.buffer = '';
        token.bufferBytes = 0;
        offset = nl + 1;
        if (!line) continue;
        let message;
        try { message = JSON.parse(line); } catch { continue; }
        if (message && typeof message === 'object' && !Array.isArray(message) && this.active === token && this.running) {
          this.emit('message', message, token.generation);
        }
      }
    });
    child.stderr?.setEncoding('utf8');
    child.stderr?.on('data', chunk => {
      if (this.active === token && !token.ended) this.emit('stderr', String(chunk), token.generation);
    });
    child.on('error', error => {
      if (this.active !== token || token.ended) return;
      // ENOENT 等 spawn 错误没有子进程可等；晚到的 close/exit 会被代次隔离。
      if (child.pid == null) this._finish(token, { error });
      else this._transportFailure(token, error);
    });
    child.stdin?.on('error', error => this._transportFailure(token, error));
    child.stdout?.on('error', error => this._transportFailure(token, error));
    child.stderr?.on('error', error => this._transportFailure(token, error));
    child.once('exit', (code, signal) => this._finish(token, { code, signal, error: token.error }));
    // 某些 spawn 失败只有 close；exit 后 close 则是幂等的。
    child.once('close', (code, signal) => this._finish(token, { code, signal, error: token.error }));
    if (this.stopping) this._terminate(token);
  }

  _unavailable(token, details) {
    if (token.unavailable) return;
    token.unavailable = true;
    token.buffer = '';
    token.bufferBytes = 0;
    this.emit('unavailable', { generation: token.generation, ...details });
  }

  _transportFailure(token, error) {
    if (this.active !== token || token.ended || token.error || this.stopping) return;
    token.error = error;
    this._state('terminating', { error });
    this._unavailable(token, { error });
    this._terminate(token);
  }

  _terminate(token) {
    if (token.ended || this.active !== token || !token.child) return;
    try { token.child.kill('SIGTERM'); } catch (error) { token.error ??= error; }
    if (token.ended || this.active !== token) return;
    if (token.killTimer !== null) return;
    token.killTimer = this.setTimer(() => {
      token.killTimer = null;
      if (this.active !== token || token.ended) return;
      try { token.child.kill('SIGKILL'); } catch (error) { token.error ??= error; }
    }, this.stopGraceMs);
  }

  _finish(token, details) {
    if (this.active !== token || token.ended) return;
    token.ended = true;
    if (token.killTimer !== null) this.clearTimer(token.killTimer);
    this.active = null;
    this._unavailable(token, details);
    if (this.stopping) { this._stopped(); return; }
    if (this.restartsUsed >= this.maxRestarts) { this._state('exhausted', details); return; }
    const delayMs = Math.min(this.maxDelayMs, this.baseDelayMs * (2 ** this.restartsUsed));
    this.restartsUsed++;
    this._state('backoff', { ...details, delayMs });
    if (this.stopping) return;
    this.retryTimer = this.setTimer(() => {
      this.retryTimer = null;
      if (!this.stopping && this.state === 'backoff' && this.active === null) this._spawn();
    }, delayMs);
  }

  send(message) {
    const token = this.active;
    if (!this.running || !token.child.stdin?.writable) return false;
    try {
      // write 返回 false 只是流背压，不表示需要重发。
      token.child.stdin.write(JSON.stringify(message) + '\n');
      return true;
    } catch (error) {
      this._transportFailure(token, error);
      return false;
    }
  }

  stop() {
    if (this.stopPromise) return this.stopPromise;
    this.stopPromise = new Promise(resolve => { this.resolveStop = resolve; });
    this.stopping = true;
    if (this.retryTimer !== null) this.clearTimer(this.retryTimer);
    this.retryTimer = null;
    this._state('stopping');
    if (this.active) {
      this._unavailable(this.active, { error: new Error('codex backend stopping') });
      this._terminate(this.active);
    } else this._stopped();
    return this.stopPromise;
  }

  _stopped() {
    if (this.state === 'stopped') return;
    this._state('stopped');
    this.resolveStop?.();
  }
}

/** 先取得唯一监听身份，再允许调用方生成后端。监听失败从不调用 startBackend。 */
export function listenBeforeBackend(server, { port, host, startBackend }) {
  return new Promise((resolve, reject) => {
    const failed = error => { server.off('listening', listening); reject(error); };
    const listening = () => {
      server.off('error', failed);
      const address = server.address();
      try {
        Promise.resolve(startBackend(address)).then(() => resolve(address), error => {
          server.close();
          reject(error);
        });
      }
      catch (error) { server.close(); reject(error); }
    };
    server.once('error', failed);
    server.once('listening', listening);
    try { server.listen(port, host); }
    catch (error) { server.off('error', failed); failed(error); }
  });
}
