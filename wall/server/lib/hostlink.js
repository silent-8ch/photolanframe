'use strict';

const net = require('node:net');
const { EventEmitter } = require('node:events');
const { StringDecoder } = require('node:string_decoder');

const CONTROL_PORT = 47801;
const PING_MS = 5000;
const SILENCE_MS = 15000;
const CONNECT_TIMEOUT_MS = 5000;
const MAX_LINE_CHARS = 1024 * 1024;
const BACKOFF_SECONDS = [1, 2, 4, 8, 10];

/** Delay before reconnect attempt number `attempt` (0-based): 1, 2, 4, 8, 10, 10... s */
function backoffMs(attempt) {
  return BACKOFF_SECONDS[Math.min(Math.max(0, attempt), BACKOFF_SECONDS.length - 1)] * 1000;
}

/** Splits a byte stream into `\n`-terminated UTF-8 lines. */
class LineFramer {
  constructor(maxChars = MAX_LINE_CHARS) {
    this._decoder = new StringDecoder('utf8');
    this._buf = '';
    this._max = maxChars;
  }

  /** Returns the complete lines in `chunk`. Throws if a line is too long. */
  push(chunk) {
    this._buf += typeof chunk === 'string' ? chunk : this._decoder.write(chunk);
    const lines = [];
    let i;
    while ((i = this._buf.indexOf('\n')) >= 0) {
      let line = this._buf.slice(0, i);
      this._buf = this._buf.slice(i + 1);
      if (line.endsWith('\r')) line = line.slice(0, -1);
      if (line.length > this._max) throw new Error('line too long');
      if (line) lines.push(line);
    }
    if (this._buf.length > this._max) throw new Error('line too long');
    return lines;
  }
}

/** One JSON object per line. Returns null for anything that is not one. */
function parseMessage(line) {
  let o;
  try {
    o = JSON.parse(line);
  } catch {
    return null;
  }
  if (!o || typeof o !== 'object' || Array.isArray(o) || typeof o.type !== 'string') return null;
  return o;
}

function encodeMessage(obj) {
  return JSON.stringify(obj) + '\n';
}

/** `::ffff:192.168.1.5` -> `192.168.1.5`; scoped IPv6 loses its zone. */
function normalizeAddress(addr) {
  if (typeof addr !== 'string') return null;
  const m = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/i.exec(addr);
  if (m) return m[1];
  return addr.split('%')[0];
}

/**
 * The URL the host is told to download: this machine as seen from the host
 * (the control socket's local address), cache-busted with the file's mtime.
 */
function buildImageUrl(localAddress, port, name, mtime) {
  const addr = normalizeAddress(localAddress);
  const host = net.isIPv6(addr) ? `[${addr}]` : addr;
  return `http://${host}:${port}/img/${encodeURIComponent(name)}?v=${Math.trunc(mtime)}`;
}

/**
 * Keeps one control connection to the wall host, forever.
 *
 * `resolveHost()` is called before every attempt and resolves to
 * `{ host, port }` or null (nothing found yet).
 *
 * Events: 'connect' ({ localAddress, remoteAddress, remotePort }),
 *         'disconnect' (reason), 'message' (object), 'attempt' (target|null).
 */
class HostLink extends EventEmitter {
  constructor({
    resolveHost,
    connect = (opts) => net.connect(opts),
    timers = { setTimeout, clearTimeout },
    pingMs = PING_MS,
    silenceMs = SILENCE_MS,
    connectTimeoutMs = CONNECT_TIMEOUT_MS,
    backoff = backoffMs,
  }) {
    super();
    this._resolveHost = resolveHost;
    this._connect = connect;
    this._timers = timers;
    this._pingMs = pingMs;
    this._silenceMs = silenceMs;
    this._connectTimeoutMs = connectTimeoutMs;
    this._backoff = backoff;
    this._socket = null;
    this._attempt = 0;
    this._generation = 0;
    this._running = false;
    this._retryTimer = null;
    this._pingTimer = null;
    this._silenceTimer = null;
    this._connectTimer = null;
    this.connected = false;
    this.target = null;
    this.localAddress = null;
  }

  start() {
    if (this._running) return;
    this._running = true;
    this._attempt = 0;
    this._tryConnect();
  }

  /** `farewell`: a last message, sent before the connection is closed. */
  stop(farewell = null) {
    this._running = false;
    this._generation++;
    this._clear('_retryTimer');
    this._teardown('stopped', farewell);
  }

  /** Sends one message. False if there is no connection to send it on. */
  send(obj) {
    const s = this._socket;
    if (!this.connected || !s || s.destroyed) return false;
    try {
      s.write(encodeMessage(obj));
      return true;
    } catch {
      return false;
    }
  }

  // ------------------------------------------------------------ internals

  _clear(name) {
    if (this[name] !== null) this._timers.clearTimeout(this[name]);
    this[name] = null;
  }

  async _tryConnect() {
    const gen = ++this._generation;
    let target = null;
    try {
      target = await this._resolveHost();
    } catch {
      target = null;
    }
    if (!this._running || gen !== this._generation) return;
    this.emit('attempt', target);
    if (!target || !target.host) return this._scheduleRetry();
    this.target = { host: target.host, port: target.port || CONTROL_PORT };

    let socket;
    try {
      socket = this._connect({ host: this.target.host, port: this.target.port });
    } catch {
      return this._scheduleRetry();
    }
    this._socket = socket;
    const framer = new LineFramer();
    const mine = () => this._socket === socket && gen === this._generation;

    this._connectTimer = this._timers.setTimeout(() => {
      this._connectTimer = null;
      if (mine()) this._drop('connect timed out');
    }, this._connectTimeoutMs);

    socket.on('connect', () => {
      if (!mine()) return;
      this._clear('_connectTimer');
      if (socket.setNoDelay) socket.setNoDelay(true);
      this.connected = true;
      this.localAddress = normalizeAddress(socket.localAddress);
      this._touch();
      // Ping right away: the pong tells us the host is really there.
      this._ping();
      this.emit('connect', {
        localAddress: this.localAddress,
        remoteAddress: this.target.host,
        remotePort: this.target.port,
      });
    });
    socket.on('data', (chunk) => {
      if (!mine()) return;
      this._touch();
      let lines;
      try {
        lines = framer.push(chunk);
      } catch (e) {
        return this._drop(e.message);
      }
      for (const line of lines) {
        const msg = parseMessage(line);
        if (!msg) continue;
        // Only a host that talks back resets the backoff.
        this._attempt = 0;
        this.emit('message', msg);
        if (!mine()) return;
      }
    });
    socket.on('error', (e) => {
      if (mine()) this._drop(e.code || e.message);
    });
    socket.on('close', () => {
      if (mine()) this._drop('closed by host');
    });
  }

  _ping() {
    this._clear('_pingTimer');
    if (!this.connected) return;
    // `t` is echoed in the pong, next to the host's clock.
    this.send({ type: 'ping', t: Date.now() });
    this._pingTimer = this._timers.setTimeout(() => {
      this._pingTimer = null;
      this._ping();
    }, this._pingMs);
  }

  _touch() {
    this._clear('_silenceTimer');
    this._silenceTimer = this._timers.setTimeout(() => {
      this._silenceTimer = null;
      this._drop('host silent');
    }, this._silenceMs);
  }

  _teardown(reason, farewell = null) {
    this._clear('_pingTimer');
    this._clear('_silenceTimer');
    this._clear('_connectTimer');
    const socket = this._socket;
    this._socket = null;
    const was = this.connected;
    this.connected = false;
    this.localAddress = null;
    if (socket) {
      socket.on('error', () => {});
      if (was && farewell && !socket.destroyed) {
        // Let the last message out before closing.
        try {
          socket.end(encodeMessage(farewell), () => socket.destroy());
          if (socket.unref) socket.unref();
        } catch {
          socket.destroy();
        }
      } else {
        socket.destroy();
      }
    }
    if (was) this.emit('disconnect', reason);
  }

  _drop(reason) {
    this._teardown(reason);
    if (this._running) this._scheduleRetry();
  }

  _scheduleRetry() {
    this._clear('_retryTimer');
    const delay = this._backoff(this._attempt++);
    this._retryTimer = this._timers.setTimeout(() => {
      this._retryTimer = null;
      if (this._running) this._tryConnect();
    }, delay);
  }
}

module.exports = {
  BACKOFF_SECONDS,
  CONTROL_PORT,
  HostLink,
  LineFramer,
  backoffMs,
  buildImageUrl,
  encodeMessage,
  normalizeAddress,
  parseMessage,
};
