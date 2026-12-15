'use strict';

// Test support: fake clock, fake wall host, tiny PNG generator, HTTP client.

const fs = require('node:fs');
const os = require('node:os');
const net = require('node:net');
const http = require('node:http');
const path = require('node:path');
const zlib = require('node:zlib');
const { EventEmitter } = require('node:events');

const IS_VIDEO_URL = /\.(mp4|mov|m4v|webm|mkv)(\?|$)/i;

/** The first bytes of an MP4 file followed by `size` bytes of a recognisable pattern. */
function makeMp4(size = 1000) {
  const head = Buffer.from('\0\0\0\x18ftypmp42\0\0\0\0mp42isom', 'latin1');
  const body = Buffer.alloc(size);
  for (let i = 0; i < size; i++) body[i] = i % 251;
  return Buffer.concat([head, body]);
}

/** A manually advanced clock with setTimeout/clearTimeout. */
function fakeTimers(start = 0) {
  let t = start;
  let seq = 0;
  const queue = new Map();
  return {
    now: () => t,
    setTimeout(fn, ms) {
      queue.set(++seq, { at: t + Math.max(0, ms), fn, seq });
      return seq;
    },
    clearTimeout(id) {
      queue.delete(id);
    },
    pending: () => queue.size,
    advance(ms) {
      const end = t + ms;
      for (;;) {
        let next = null;
        for (const [id, e] of queue) {
          if (e.at <= end && (!next || e.at < next.e.at || (e.at === next.e.at && e.seq < next.e.seq))) next = { id, e };
        }
        if (!next) break;
        queue.delete(next.id);
        t = next.e.at;
        next.e.fn();
      }
      t = end;
    },
  };
}

/** Deterministic random numbers in [0, 1). */
function seededRandom(seed = 1) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let x = a;
    x = Math.imul(x ^ (x >>> 15), x | 1);
    x ^= x + Math.imul(x ^ (x >>> 7), x | 61);
    return ((x ^ (x >>> 14)) >>> 0) / 4294967296;
  };
}

function pngChunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type, 'latin1'), data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(zlib.crc32(body) >>> 0);
  return Buffer.concat([len, body, crc]);
}

/** A valid solid-colour RGB PNG. */
function makePng(width = 8, height = 8, [r, g, b] = [200, 80, 40]) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 2; // truecolour
  const row = Buffer.alloc(1 + width * 3);
  for (let x = 0; x < width; x++) row.set([r, g, b], 1 + x * 3);
  const raw = Buffer.concat(Array.from({ length: height }, () => row));
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', zlib.deflateSync(raw)),
    pngChunk('IEND', Buffer.alloc(0)),
  ]);
}

function tmpDir(prefix = 'photowall-test-') {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

async function waitFor(fn, { timeout = 4000, what = 'condition' } = {}) {
  const end = Date.now() + timeout;
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() > end) throw new Error(`timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 10));
  }
}

/** Raw HTTP request (full control over Host/Origin, no path normalisation). */
function request(port, { method = 'GET', path: p = '/', headers = {}, body, chunked = false } = {}) {
  return new Promise((resolve, reject) => {
    const h = { ...headers };
    if (h['Transfer-Encoding'] === 'chunked') chunked = true;
    if (body !== undefined && !chunked && h['Content-Length'] === undefined) h['Content-Length'] = Buffer.byteLength(body);
    const req = http.request({ host: '127.0.0.1', port, method, path: p, headers: h, agent: false }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        const buf = Buffer.concat(chunks);
        let json = null;
        try {
          json = JSON.parse(buf.toString('utf8'));
        } catch {}
        resolve({ status: res.statusCode, headers: res.headers, body: buf, json });
      });
      res.on('error', reject);
    });
    req.on('error', reject);
    if (body !== undefined) req.write(body);
    req.end();
  });
}

/**
 * A stand-in for the Android wall host's control port. Like the real one it
 * answers ping with pong, sends no state to clients that never said hello,
 * and on setImage either broadcasts a new state or replies with an error.
 */
class FakeHost extends EventEmitter {
  constructor() {
    super();
    this.lines = []; // every parsed message received
    this.setImages = []; // urls of setImage messages, in order
    this.sockets = new Set();
    this.connections = 0;
    this.mode = 'ok'; // 'ok' | 'error' | 'silent'
    this.replyToPing = true;
    this.fetchBeforeState = false;
    this.fetched = []; // { url, status, headers, body }
    this.image = null;
    this.rev = 0;
    this.stateRev = 0;
    this.answerGetState = true; // false: behave like a host that predates getState
    this.effects = { drift: true, transition: 'fade', overlay: 'none', ball: false, clock: false, window: false };
    this.view = { zoom: 1, cx: 0.5, cy: 0.5 };
    this.brightness = 0.6;
    this.legacyState = false; // true: state without the v2 fields
    this.audio = null; // { enabled, volume } on a desktop host
    this.screen = null; // { active, display, x, y, w, h, fps } on a desktop host
    this.displays = null;
    this.info = null; // the info pages on a desktop host (never with the key)
    this.shownInfo = []; // pages of the showInfo messages received
    this.infoKey = ''; // the Google Maps key a setInfo stored
    this.devices = [];
    this.ignoreSeek = false; // true: an older host that does not know seekVideo
    this.reportClock = false; // true: pongs carry the host clock, images carry `at`
    this.clockSkewMs = 0; // host clock minus ours
    this.atLeadMs = 2000; // a new image starts this far in the future
    this.rejectVideos = false; // true: a phone host, which cannot play videos
    this.videoDurationMs = null; // reported for videos when set
    this.cameras = undefined; // boolean in state when set (missing: an older host)
    this.chimes = undefined; // { on, volume } in state when set (missing: an older host)
    this.chimeNows = 0; // chimeNow messages received
    this.server = net.createServer((socket) => this._onSocket(socket));
  }

  listen(port = 0) {
    return new Promise((resolve) => this.server.listen(port, '127.0.0.1', () => resolve(this.port)));
  }

  get port() {
    return this.server.address().port;
  }

  stateLine() {
    const state = { type: 'state', rev: ++this.stateRev, mode: 'photo', brightness: this.brightness, image: this.image, devices: this.devices };
    if (!this.legacyState) Object.assign(state, { view: this.view, effects: this.effects, tzOffsetMin: 0, ball: null });
    if (this.audio) state.audio = this.audio;
    if (this.screen) Object.assign(state, { screen: this.screen, displays: this.displays, devices: this.devices });
    if (this.info) state.info = this.info;
    if (this.cameras !== undefined) state.cameras = this.cameras;
    if (this.chimes !== undefined) state.chimes = this.chimes;
    return JSON.stringify(state) + '\n';
  }

  broadcast(line) {
    for (const s of this.sockets) s.write(line);
  }

  setImage(url) {
    this.image = { rev: ++this.rev, width: 8, height: 8, port: 47802, url };
    if (IS_VIDEO_URL.test(url) && this.videoDurationMs) Object.assign(this.image, { kind: 'video', durationMs: this.videoDurationMs });
    if (this.reportClock) this.image.at = this.now() + this.atLeadMs;
    this.broadcast(this.stateLine());
  }

  now() {
    return Date.now() + this.clockSkewMs;
  }

  dropAll() {
    for (const s of this.sockets) s.destroy();
  }

  _onSocket(socket) {
    this.connections++;
    this.sockets.add(socket);
    socket.on('error', () => {});
    socket.on('close', () => this.sockets.delete(socket));
    let buf = '';
    socket.on('data', (chunk) => {
      buf += chunk.toString('utf8');
      let i;
      while ((i = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, i);
        buf = buf.slice(i + 1);
        let msg;
        try {
          msg = JSON.parse(line);
        } catch {
          continue;
        }
        this.lines.push(msg);
        this._handle(socket, msg);
      }
    });
  }

  async _handle(socket, msg) {
    if (msg.type === 'ping') {
      if (!this.replyToPing) return;
      // A current host echoes `t` and adds its own clock; an old one sends a bare pong.
      socket.write((this.reportClock ? JSON.stringify({ type: 'pong', t: msg.t, host: this.now() }) : '{"type":"pong"}') + '\n');
      return;
    }
    if (msg.type === 'getState') {
      if (this.answerGetState) socket.write(this.stateLine());
      return;
    }
    if (!this.legacyState && (msg.type === 'setEffects' || msg.type === 'setView' || msg.type === 'setBrightness')) {
      if (msg.type === 'setEffects') {
        for (const k of Object.keys(this.effects)) if (msg[k] !== undefined) this.effects[k] = msg[k];
      } else if (msg.type === 'setView') {
        this.view = { zoom: msg.zoom, cx: msg.cx, cy: msg.cy };
      } else {
        this.brightness = msg.value;
      }
      this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'setScreen' && this.screen) {
      for (const k of Object.keys(this.screen)) if (msg[k] !== undefined) this.screen[k] = msg[k];
      this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'showInfo') {
      this.shownInfo.push(msg.page); // like the real host: no state follows
      return;
    }
    if (msg.type === 'setInfo' && this.info) {
      // The key is kept apart, like the real host: state only says whether there is one.
      for (const k of ['on', 'everySec', 'pageSec', 'mapEverySec', 'lat', 'lon', 'zoom']) if (msg[k] !== undefined) this.info[k] = msg[k];
      if (typeof msg.key === 'string') {
        this.infoKey = msg.key;
        this.info.hasKey = msg.key !== '';
      }
      this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'seekVideo') {
      if (this.ignoreSeek || !this.image || this.image.kind !== 'video') return;
      const position = Math.min(this.image.durationMs, Math.max(0, msg.positionMs));
      this.image.at = this.now() + 250 - position;
      this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'setAudio' && this.audio) {
      if (typeof msg.enabled === 'boolean') this.audio.enabled = msg.enabled;
      if (typeof msg.volume === 'number') this.audio.volume = Math.min(1, Math.max(0, msg.volume));
      this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'setCameras') {
      if (typeof msg.on !== 'boolean') return;
      const changed = (this.cameras === true) !== msg.on; // a missing field counts as false
      this.cameras = msg.on;
      if (changed) this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'setChimes') {
      const next = { ...(this.chimes || { on: false, volume: 0.6 }) };
      if (typeof msg.on === 'boolean') next.on = msg.on;
      if (typeof msg.volume === 'number' && Number.isFinite(msg.volume)) next.volume = Math.min(1, Math.max(0, msg.volume));
      const changed = !this.chimes || next.on !== this.chimes.on || next.volume !== this.chimes.volume;
      this.chimes = next;
      if (changed) this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'setDevice') {
      // Only `chimes` is modelled; non-boolean is ignored, unknown ids too.
      const d = this.devices.find((x) => x && x.id === msg.id);
      if (!d || typeof msg.chimes !== 'boolean') return;
      const changed = d.chimes !== msg.chimes;
      d.chimes = msg.chimes;
      if (changed) this.broadcast(this.stateLine());
      return;
    }
    if (msg.type === 'chimeNow') {
      this.chimeNows++;
      this.emit('chimeNow');
      return;
    }
    if (msg.type === 'setBrightness') {
      this.brightness = msg.value;
      this.broadcast(this.stateLine());
      return;
    }
    if (msg.type !== 'setImage') return;
    this.setImages.push(msg.url);
    this.emit('setImage', msg.url);
    if (this.mode === 'silent') return;
    if (this.rejectVideos && IS_VIDEO_URL.test(msg.url)) {
      socket.write(JSON.stringify({ type: 'error', message: 'Videos need the Mac host' }) + '\n');
      return;
    }
    if (this.mode === 'error') {
      socket.write(JSON.stringify({ type: 'error', message: 'Image failed: could not decode image' }) + '\n');
      return;
    }
    if (this.fetchBeforeState) {
      const res = await fetchUrl(msg.url).catch((e) => ({ status: 0, error: e, headers: {}, body: Buffer.alloc(0) }));
      this.fetched.push({ url: msg.url, ...res });
      if (res.status !== 200) {
        socket.write(JSON.stringify({ type: 'error', message: `Image failed: HTTP ${res.status}` }) + '\n');
        return;
      }
    }
    this.setImage(msg.url);
  }

  close() {
    this.dropAll();
    return new Promise((resolve) => this.server.close(() => resolve()));
  }
}

function fetchUrl(url) {
  return new Promise((resolve, reject) => {
    http
      .get(url, { agent: false }, (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) }));
        res.on('error', reject);
      })
      .on('error', reject);
  });
}

/** A tiny valid GIF: `frames` 2x2 frames with the given delays (ms). */
function makeGif({ frames = 2, delays = [100], pad = 0 } = {}) {
  const parts = [Buffer.from('GIF89a', 'latin1'), Buffer.from([2, 0, 2, 0, 0x80, 0, 0, 0, 0, 0, 255, 255, 255])];
  if (frames > 1) parts.push(Buffer.from([0x21, 0xff, 0x0b]), Buffer.from('NETSCAPE2.0', 'latin1'), Buffer.from([3, 1, 0, 0, 0]));
  for (let i = 0; i < frames; i++) {
    const cs = Math.round(delays[i % delays.length] / 10);
    parts.push(Buffer.from([0x21, 0xf9, 4, 0, cs & 255, cs >> 8, 0, 0]));
    parts.push(Buffer.from([0x2c, 0, 0, 0, 0, 2, 0, 2, 0, 0]));
    // LZW, minimum code size 2: clear, four pixels of colour i % 2, end.
    parts.push(Buffer.from(i % 2 ? [2, 3, 0x4c, 0x12, 0x05, 0] : [2, 3, 0x04, 0x00, 0x05, 0]));
  }
  if (pad) parts.push(Buffer.from([0x21, 0xfe]), ...commentBlocks(pad));
  parts.push(Buffer.from([0x3b]));
  return Buffer.concat(parts);
}

function commentBlocks(bytes) {
  const out = [];
  while (bytes > 0) {
    const n = Math.min(255, bytes);
    out.push(Buffer.from([n]), Buffer.alloc(n, 0x20));
    bytes -= n;
  }
  out.push(Buffer.from([0]));
  return out;
}

function riffChunk(fourcc, body) {
  const head = Buffer.alloc(8);
  head.write(fourcc, 0, 'latin1');
  head.writeUInt32LE(body.length, 4);
  return Buffer.concat([head, body, Buffer.alloc(body.length & 1)]);
}

function u24le(n) {
  return Buffer.from([n & 255, (n >> 8) & 255, (n >> 16) & 255]);
}

/**
 * The container of a WebP file (no real pixel data): enough for detection.
 * kind: 'lossy' | 'lossless' | 'extended' | 'animated'.
 */
function makeWebpContainer({ kind = 'lossy', width = 16, height = 12, alpha = false, durations = [100, 200, 50] } = {}) {
  const vp8 = () => riffChunk('VP8 ', Buffer.concat([Buffer.from([0, 0, 0, 0x9d, 0x01, 0x2a]), Buffer.from([width & 255, width >> 8, height & 255, height >> 8]), Buffer.alloc(6)]));
  const chunks = [];
  if (kind === 'lossy') {
    chunks.push(vp8());
  } else if (kind === 'lossless') {
    const bits = ((width - 1) | ((height - 1) << 14) | ((alpha ? 1 : 0) << 28)) >>> 0;
    const body = Buffer.alloc(8);
    body[0] = 0x2f;
    body.writeUInt32LE(bits, 1);
    chunks.push(riffChunk('VP8L', body));
  } else {
    const flags = (kind === 'animated' ? 0x02 : 0) | (alpha ? 0x10 : 0);
    chunks.push(riffChunk('VP8X', Buffer.concat([Buffer.from([flags, 0, 0, 0]), u24le(width - 1), u24le(height - 1)])));
    if (kind === 'animated') {
      chunks.push(riffChunk('ANIM', Buffer.alloc(6)));
      for (const d of durations) {
        chunks.push(riffChunk('ANMF', Buffer.concat([u24le(0), u24le(0), u24le(width - 1), u24le(height - 1), u24le(d), Buffer.from([0]), vp8()])));
      }
    } else {
      if (alpha) chunks.push(riffChunk('ALPH', Buffer.alloc(4)));
      chunks.push(vp8());
    }
  }
  const body = Buffer.concat([Buffer.from('WEBP', 'latin1'), ...chunks]);
  const head = Buffer.alloc(8);
  head.write('RIFF', 0, 'latin1');
  head.writeUInt32LE(body.length, 4);
  return Buffer.concat([head, body]);
}

/**
 * A stand-in for api.giphy.com that also serves the media, all from one
 * origin. `items` are { id, title, body, type, redirect, noStill }.
 */
class FakeGiphy {
  constructor({ key = 'TESTKEY0123456789' } = {}) {
    this.key = key;
    this.requests = []; // { path, query } of API calls
    this.mediaRequests = [];
    this.mode = 'ok'; // 'ok' | '429' | '500' | 'garbage'
    this.retryAfter = null;
    this.search = [];
    this.trending = [];
    this.server = http.createServer((req, res) => this._handle(req, res));
  }

  listen() {
    return new Promise((resolve) => this.server.listen(0, '127.0.0.1', () => resolve(this.base)));
  }

  get base() {
    return `http://127.0.0.1:${this.server.address().port}`;
  }

  _gif(item) {
    const url = item.mediaUrl || `${this.base}/media/${item.id}/giphy.gif`;
    const images = { original: { url, width: '2', height: '2', size: String((item.body || makeGif()).length), frames: '2' } };
    if (!item.noStill) images.fixed_width_still = { url: `${this.base}/media/${item.id}/200w_s.gif`, width: '200', height: '200' };
    return { type: 'gif', id: item.id, title: item.title === undefined ? `Title ${item.id}` : item.title, images, ...(item.extra || {}) };
  }

  _handle(req, res) {
    const u = new URL(req.url, this.base);
    const json = (code, body, headers = {}) => {
      res.writeHead(code, { 'Content-Type': 'application/json', ...headers });
      res.end(JSON.stringify(body));
    };
    const api = /^\/v1\/gifs\/(search|trending)$/.exec(u.pathname);
    if (api) {
      this.requests.push({ path: u.pathname, query: Object.fromEntries(u.searchParams) });
      if (u.searchParams.get('api_key') !== this.key) return json(401, { meta: { status: 401, msg: 'Unauthorized' } });
      if (this.mode === '429') return json(429, { meta: { status: 429, msg: 'Too Many Requests' } }, this.retryAfter ? { 'Retry-After': String(this.retryAfter) } : {});
      if (this.mode === '500') return json(500, { meta: { status: 500 } });
      if (this.mode === 'garbage') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end('<html>not json</html>');
      }
      const list = api[1] === 'search' ? this.search : this.trending;
      return json(200, { data: list.map((i) => (i.raw ? i.raw : this._gif(i))), pagination: { count: list.length }, meta: { status: 200, msg: 'OK' } });
    }
    const media = /^\/media\/([A-Za-z0-9]+)\/(giphy\.gif|200w_s\.gif)$/.exec(u.pathname);
    if (media) {
      this.mediaRequests.push(u.pathname);
      const item = [...this.search, ...this.trending].find((i) => i.id === media[1]);
      if (!item) return json(404, {});
      if (item.redirect && media[2] === 'giphy.gif') {
        res.writeHead(302, { Location: item.redirect });
        return res.end();
      }
      const body = item.body || makeGif();
      const headers = { 'Content-Type': item.type || 'image/gif' };
      if (!item.noLength) headers['Content-Length'] = body.length;
      res.writeHead(200, headers);
      return res.end(body);
    }
    json(404, {});
  }

  close() {
    return new Promise((resolve) => {
      this.server.close(() => resolve());
      this.server.closeAllConnections();
    });
  }
}

module.exports = {
  FakeGiphy,
  FakeHost,
  fakeTimers,
  fetchUrl,
  makeGif,
  makeMp4,
  makePng,
  makeWebpContainer,
  request,
  seededRandom,
  tmpDir,
  waitFor,
};
