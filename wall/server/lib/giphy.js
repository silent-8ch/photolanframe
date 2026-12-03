'use strict';

// GIPHY as a picture source. The list comes from GIPHY's API; the GIFs
// themselves are downloaded into the cache and served by this machine, so the
// wall host never talks to GIPHY and never sees the API key.

const fs = require('node:fs');
const path = require('node:path');
const { isGif } = require('./imageinfo');
const { DEFAULT_GIF_MAX, GIF_LIMITS, findFfmpeg, needsShrink, shrinkGif, toolRunner } = require('./convert');
const { gifInfo } = require('./imageinfo');

const DEFAULT_BASE = 'https://api.giphy.com';
const RATINGS = ['g', 'pg', 'pg-13', 'r'];
const ID_RE = /^[A-Za-z0-9]{1,64}$/;
const KEY_RE = /^[A-Za-z0-9_-]{8,128}$/;
const LIST_LIMIT = 50;
const REFRESH_MS = 30 * 60 * 1000;
const MAX_MEDIA_BYTES = 50 * 1024 * 1024;
const MAX_API_BYTES = 4 * 1024 * 1024;
const MAX_REDIRECTS = 3;

function isGiphyId(id) {
  return typeof id === 'string' && ID_RE.test(id);
}

function isGiphyKey(key) {
  return typeof key === 'string' && KEY_RE.test(key);
}

/** Free text from the control page -> a search query (may be empty). */
function cleanQuery(value) {
  if (typeof value !== 'string') return null;
  return value.replace(/[\u0000-\u001f\u007f]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 100);
}

function cleanTitle(value, id) {
  const t = typeof value === 'string' ? value.replace(/[\u0000-\u001f\u007f‪-‮]/g, ' ').replace(/\s+/g, ' ').trim() : '';
  return (t || `GIPHY ${id}`).slice(0, 200);
}

/**
 * Decides which URLs may be fetched or handed to the browser: https on
 * giphy.com and its subdomains, plus the exact origin of a non-default API
 * base (which only the person starting the server can set).
 */
function mediaUrlChecker(baseUrl) {
  let extraOrigin = null;
  try {
    const base = new URL(baseUrl);
    if (base.origin !== new URL(DEFAULT_BASE).origin) extraOrigin = base.origin;
  } catch {}
  return (value) => {
    let u;
    try {
      u = new URL(value);
    } catch {
      return false;
    }
    if (u.username || u.password) return false;
    if (extraOrigin && u.origin === extraOrigin) return true;
    if (u.protocol !== 'https:') return false;
    const host = u.hostname.toLowerCase();
    return host === 'giphy.com' || host.endsWith('.giphy.com');
  };
}

function num(v) {
  const n = Number(v);
  return Number.isFinite(n) && n > 0 ? n : 0;
}

/** Picks the GIF rendition to download: the original unless it is known to exceed what the wall can animate. */
function pickRendition(images, allowed) {
  const usable = (r) => r && typeof r.url === 'string' && allowed(r.url);
  const original = images.original;
  if (usable(original)) {
    const size = num(original.size);
    const volume = num(original.width) * num(original.height) * num(original.frames);
    if (size <= GIF_LIMITS.bytes && volume <= GIF_LIMITS.pixelFrames) return original.url;
  }
  for (const name of ['downsized_large', 'downsized_medium', 'downsized']) {
    if (usable(images[name])) return images[name].url;
  }
  return usable(original) ? original.url : null;
}

/** API response -> our items. Anything malformed is dropped. */
function parseItems(json, allowed) {
  const data = json && Array.isArray(json.data) ? json.data : [];
  const items = [];
  const seen = new Set();
  for (const d of data) {
    if (!d || typeof d !== 'object' || !isGiphyId(d.id) || seen.has(d.id)) continue;
    const images = d.images && typeof d.images === 'object' ? d.images : {};
    const mediaUrl = pickRendition(images, allowed);
    if (!mediaUrl) continue;
    let thumb = null;
    for (const name of ['fixed_width_still', 'fixed_width_small_still', 'fixed_height_still', 'original_still']) {
      const r = images[name];
      if (r && typeof r.url === 'string' && allowed(r.url)) {
        thumb = r.url;
        break;
      }
    }
    seen.add(d.id);
    items.push({ id: d.id, title: cleanTitle(d.title, d.id), mediaUrl, thumb });
    if (items.length >= LIST_LIMIT) break;
  }
  return items;
}

class GiphyError extends Error {
  constructor(message, extra = {}) {
    super(message);
    Object.assign(this, extra);
  }
}

async function readCapped(res, max, onChunk) {
  if (!res.body) return 0;
  const reader = res.body.getReader();
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return total;
    total += value.length;
    if (total > max) {
      await reader.cancel().catch(() => {});
      throw new GiphyError('too large', { tooLarge: true });
    }
    try {
      onChunk(Buffer.from(value.buffer, value.byteOffset, value.byteLength));
    } catch (e) {
      await reader.cancel().catch(() => {});
      throw e;
    }
  }
}

class Giphy {
  constructor({
    cacheDir,
    baseUrl = DEFAULT_BASE,
    fetchImpl = (...a) => fetch(...a),
    timers = { setTimeout, clearTimeout },
    now = Date.now,
    log = () => {},
    refreshMs = REFRESH_MS,
    maxBytes = MAX_MEDIA_BYTES,
    requestTimeoutMs = 15000,
    downloadTimeoutMs = 60000,
    gifMax = DEFAULT_GIF_MAX,
    runFfmpeg,
  }) {
    this.gifMax = gifMax;
    this._runFfmpeg = runFfmpeg || toolRunner(findFfmpeg(), 180000);
    this.notes = new Map(); // id -> why the GIF was not made smaller
    this.dir = path.join(path.resolve(cacheDir), 'giphy');
    this.baseUrl = String(baseUrl || DEFAULT_BASE).replace(/\/+$/, '');
    this.allowed = mediaUrlChecker(this.baseUrl);
    this._fetch = fetchImpl;
    this._timers = timers;
    this._now = now;
    this._log = log;
    this._refreshMs = refreshMs;
    this._maxBytes = maxBytes;
    this._requestTimeoutMs = requestTimeoutMs;
    this._downloadTimeoutMs = downloadTimeoutMs;
    this.onChange = () => {};

    this.enabled = false;
    this.key = '';
    this.query = '';
    this.rating = 'g';
    this.state = 'off'; // off | no-key | loading | ok | error
    this.error = null; // { message, at }
    this.fetchedAt = null;
    this._all = []; // as returned by the API
    this._bad = new Map(); // id -> why it cannot be shown
    this._cached = new Set(); // ids with a file in the cache
    this._downloads = new Map(); // id -> Promise<boolean>
    this._gen = 0;
    this._timer = null;
    this._failures = 0;
    this._lastProblem = null;
    this._closed = false;
    this._scanCache();
  }

  /** The origins the control page may load thumbnails from. */
  imageOrigins() {
    const out = ['https://*.giphy.com'];
    try {
      const base = new URL(this.baseUrl);
      if (base.origin !== new URL(DEFAULT_BASE).origin) out.push(base.origin);
    } catch {}
    return out;
  }

  /** Items that can be shown, in API order. */
  get items() {
    return this._all.filter((i) => !this._bad.has(i.id));
  }

  item(id) {
    return this._all.find((i) => i.id === id && !this._bad.has(i.id)) || null;
  }

  status() {
    return {
      state: this.state,
      error: this.error,
      count: this.items.length,
      fetchedAt: this.fetchedAt,
    };
  }

  /** Applies the settings; fetches a new list when something relevant changed. */
  configure({ enabled, key, query, rating }) {
    const next = { enabled: !!enabled, key: key || '', query: query || '', rating: RATINGS.includes(rating) ? rating : 'g' };
    const changed = ['enabled', 'key', 'query', 'rating'].some((k) => this[k] !== next[k]);
    Object.assign(this, next);
    if (!changed) return;
    this._bad.clear();
    this._failures = 0;
    if (!this.enabled || !this.key) {
      this._cancel();
      this._gen++;
      this.state = this.enabled ? 'no-key' : 'off';
      this.error = this.enabled ? { message: 'GIPHY needs an API key', at: this._now() } : null;
      const had = this._all.length > 0;
      this._all = [];
      if (had) this.onChange();
      return;
    }
    this.refresh();
  }

  _cancel() {
    if (this._timer !== null) this._timers.clearTimeout(this._timer);
    this._timer = null;
  }

  _schedule(ms) {
    this._cancel();
    if (this._closed || !this.enabled || !this.key) return;
    this._timer = this._timers.setTimeout(() => {
      this._timer = null;
      this.refresh();
    }, ms);
  }

  /** Never let the key reach a log line or the status, whatever threw. */
  _scrub(text) {
    let s = String(text || '');
    if (this.key) s = s.split(this.key).join('***');
    return s.replace(/api_key=[^&\s"']*/gi, 'api_key=***').slice(0, 200);
  }

  _listUrl() {
    const u = new URL(`${this.baseUrl}/v1/gifs/${this.query ? 'search' : 'trending'}`);
    u.searchParams.set('api_key', this.key);
    if (this.query) u.searchParams.set('q', this.query);
    u.searchParams.set('limit', String(LIST_LIMIT));
    u.searchParams.set('rating', this.rating);
    return u.href;
  }

  /** Fetches the list now. Resolves when done; never rejects. */
  async refresh() {
    if (this._closed || !this.enabled || !this.key) return;
    this._cancel();
    const gen = ++this._gen;
    if (this.state !== 'ok') this.state = 'loading';
    let items = null;
    let failure = null;
    try {
      const res = await this._fetch(this._listUrl(), {
        redirect: 'error',
        headers: { Accept: 'application/json' },
        signal: AbortSignal.timeout(this._requestTimeoutMs),
      });
      if (!res.ok) {
        if (res.body) await res.body.cancel().catch(() => {});
        const retryAfter = Number(res.headers.get('retry-after'));
        throw new GiphyError(`HTTP ${res.status}`, { status: res.status, retryAfter });
      }
      const chunks = [];
      await readCapped(res, MAX_API_BYTES, (c) => chunks.push(c));
      items = parseItems(JSON.parse(Buffer.concat(chunks).toString('utf8')), this.allowed);
    } catch (e) {
      failure = e;
    }
    if (gen !== this._gen || this._closed) return;

    if (!failure) {
      this._all = items;
      for (const id of [...this._bad.keys()]) if (!items.some((i) => i.id === id)) this._bad.delete(id);
      this.state = 'ok';
      this.error = null;
      this.fetchedAt = this._now();
      this._failures = 0;
      this._log(`giphy: ${items.length} GIFs (${this.query ? `search "${this.query}"` : 'trending'}, rating ${this.rating})`);
      this._schedule(this._refreshMs);
      this.onChange();
      return;
    }

    this._failures++;
    const backoff = Math.min(this._refreshMs, 60000 * 2 ** Math.min(this._failures - 1, 10));
    let message;
    let delay = backoff;
    let clear = false;
    if (failure.status === 401 || failure.status === 403) {
      message = 'GIPHY rejected the API key';
      clear = true;
      delay = this._refreshMs;
    } else if (failure.status === 429) {
      message = 'GIPHY rate limit reached; keeping the current list';
      if (failure.retryAfter > 0) delay = Math.min(3600000, Math.max(60000, failure.retryAfter * 1000));
    } else if (failure.status) {
      message = `GIPHY request failed (HTTP ${failure.status})`;
    } else if (failure.tooLarge || failure instanceof SyntaxError) {
      message = 'GIPHY sent an unusable answer';
    } else {
      message = 'GIPHY could not be reached';
    }
    this.state = 'error';
    this.error = { message, at: this._now() };
    this._log(`giphy: ${message}${failure.status ? '' : ` (${this._scrub(failure.name === 'TimeoutError' ? 'timed out' : failure.message)})`}`);
    this._schedule(delay);
    if (clear && this._all.length) {
      this._all = [];
    }
    this.onChange();
  }

  // ------------------------------------------------------------ media cache

  _scanCache() {
    let files;
    try {
      files = fs.readdirSync(this.dir);
    } catch {
      return;
    }
    for (const f of files) {
      const m = /^([A-Za-z0-9]{1,64})\.gif$/.exec(f);
      if (m) this._cached.add(m[1]);
      else if (/\.tmp$/.test(f)) fs.rmSync(path.join(this.dir, f), { force: true });
    }
  }

  _path(id) {
    return path.join(this.dir, `${id}.gif`);
  }

  _smallPath(id) {
    return path.join(this.dir, `${id}.s${this.gifMax}.gif`);
  }

  /** Makes a smaller copy of a downloaded GIF that is too big for slow frames. */
  async _shrink(id) {
    let info = null;
    try {
      info = gifInfo(fs.readFileSync(this._path(id)));
    } catch {}
    if (!needsShrink(info, this.gifMax)) return;
    const tmp = path.join(this.dir, `${id}.${process.pid}.s.tmp`);
    try {
      await shrinkGif({ input: this._path(id), output: tmp, info, max: this.gifMax, runFfmpeg: this._runFfmpeg });
      fs.renameSync(tmp, this._smallPath(id));
      this.notes.delete(id);
    } catch (e) {
      fs.rmSync(tmp, { force: true });
      const note = `Not made smaller for slow frames (${String(e.message).slice(0, 80)}); the original GIF is used`;
      this.notes.set(id, note);
      this._log(`giphy: ${id}: ${note}`);
    }
  }

  /** The cached file for `id`, or null: { file, mtime, size }. */
  cached(id) {
    if (!isGiphyId(id) || !this._cached.has(id)) return null;
    // A copy shrunk for slow frames is preferred over the original.
    for (const file of [this._smallPath(id), this._path(id)]) {
      try {
        const st = fs.statSync(file);
        if (st.isFile() && st.size > 0) return { file, mtime: Math.trunc(st.mtimeMs), size: st.size };
      } catch {}
    }
    this._cached.delete(id);
    return null;
  }

  /** True if `id` may be served: it is in the list, or still in the cache. */
  known(id) {
    return isGiphyId(id) && (!!this.item(id) || this._cached.has(id));
  }

  /** Why an item was dropped from the list, if it was. */
  problem(id) {
    if (this._bad.has(id)) return this._bad.get(id);
    return this._lastProblem && this._lastProblem.id === id ? this._lastProblem.reason : null;
  }

  /**
   * Makes sure the GIF for `id` is in the cache. Resolves to true when it
   * is. An item that cannot be downloaded is taken out of the list.
   */
  ensure(id) {
    if (this.cached(id)) return Promise.resolve(true);
    const item = this.item(id);
    if (!item || this._closed) return Promise.resolve(false);
    const running = this._downloads.get(id);
    if (running) return running;
    const job = this._download(item).then(() => this._shrink(id)).then(
      () => {
        this._cached.add(id);
        return true;
      },
      (e) => {
        const reason = e instanceof GiphyError ? e.message : 'download failed';
        this._lastProblem = { id, reason };
        if (e instanceof GiphyError && e.permanent) {
          // It will never work: take it out of the list.
          this._bad.set(id, reason);
          this._log(`giphy: skipping ${id}: ${this._scrub(reason)}`);
          if (!this._closed) this.onChange();
        } else {
          this._log(`giphy: ${id} ${this._scrub(reason)}`);
        }
        return false;
      },
    );
    this._downloads.set(id, job);
    job.finally(() => this._downloads.delete(id));
    return job;
  }

  async _download(item) {
    let url = item.mediaUrl;
    let res = null;
    const signal = AbortSignal.timeout(this._downloadTimeoutMs);
    for (let hop = 0; ; hop++) {
      if (!this.allowed(url)) throw new GiphyError('not a GIPHY address', { permanent: true });
      try {
        res = await this._fetch(url, { redirect: 'manual', signal, headers: { Accept: 'image/gif' } });
      } catch {
        throw new GiphyError('could not be downloaded');
      }
      if (res.status < 300 || res.status >= 400) break;
      // Redirects are followed by hand so that every hop is checked.
      const location = res.headers.get('location');
      if (res.body) await res.body.cancel().catch(() => {});
      if (!location || hop >= MAX_REDIRECTS) throw new GiphyError('too many redirects', { permanent: true });
      try {
        url = new URL(location, url).href;
      } catch {
        throw new GiphyError('bad redirect', { permanent: true });
      }
    }
    if (res.status !== 200) {
      if (res.body) await res.body.cancel().catch(() => {});
      throw new GiphyError(`download failed (HTTP ${res.status})`, { permanent: res.status >= 400 && res.status < 500 && res.status !== 429 });
    }
    const tooBig = `larger than ${Math.round(this._maxBytes / 1024 / 1024)} MB`;
    if (Number(res.headers.get('content-length')) > this._maxBytes) {
      if (res.body) await res.body.cancel().catch(() => {});
      throw new GiphyError(tooBig, { permanent: true });
    }

    fs.mkdirSync(this.dir, { recursive: true });
    const tmp = path.join(this.dir, `${item.id}.${process.pid}.tmp`);
    const fd = fs.openSync(tmp, 'w', 0o644);
    let head = Buffer.alloc(0);
    let checked = false;
    try {
      const total = await readCapped(res, this._maxBytes, (chunk) => {
        if (!checked) {
          head = Buffer.concat([head, chunk.subarray(0, 6 - head.length)]);
          if (head.length >= 6) {
            checked = true;
            if (!isGif(head)) throw new GiphyError('not a GIF', { permanent: true });
          }
        }
        fs.writeSync(fd, chunk);
      });
      if (!checked || total === 0) throw new GiphyError('not a GIF', { permanent: true });
      fs.closeSync(fd);
      fs.renameSync(tmp, this._path(item.id));
    } catch (e) {
      try {
        fs.closeSync(fd);
      } catch {}
      fs.rmSync(tmp, { force: true });
      if (res.body) await res.body.cancel().catch(() => {});
      if (e instanceof GiphyError) throw e.tooLarge ? new GiphyError(tooBig, { permanent: true }) : e;
      throw new GiphyError('could not be downloaded');
    }
  }

  _smallCopies(id) {
    try {
      return fs.readdirSync(this.dir).filter((f) => f.startsWith(`${id}.s`) && /^[A-Za-z0-9]+\.s\d+\.gif$/.test(f));
    } catch {
      return [];
    }
  }

  /** Deletes cached GIFs that are neither in the list nor in `keep`. */
  evict(keep = new Set()) {
    const listed = new Set(this._all.map((i) => i.id));
    for (const id of [...this._cached]) {
      if (listed.has(id) || keep.has(id) || this._downloads.has(id)) continue;
      fs.rmSync(this._path(id), { force: true });
      for (const f of this._smallCopies(id)) fs.rmSync(path.join(this.dir, f), { force: true });
      this._cached.delete(id);
      this.notes.delete(id);
    }
  }

  close() {
    this._closed = true;
    this._gen++;
    this._cancel();
  }
}

module.exports = {
  DEFAULT_BASE,
  Giphy,
  RATINGS,
  cleanQuery,
  isGiphyId,
  isGiphyKey,
  mediaUrlChecker,
  parseItems,
  pickRendition,
};
