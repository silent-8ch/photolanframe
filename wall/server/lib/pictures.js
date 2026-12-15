'use strict';

const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { execFile } = require('node:child_process');
const { gifInfo, isGif, webpInfo } = require('./imageinfo');
const {
  DEFAULT_GIF_MAX,
  GIF_LIMITS,
  animatedWebpToGif,
  exeName,
  findFfmpeg,
  sipsToFfmpegArgs,
  needsShrink,
  shrinkGif,
  sipsStillArgs,
  toolRunner,
} = require('./convert');

const CONTENT_TYPES = {
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  png: 'image/png',
  webp: 'image/webp',
  gif: 'image/gif',
  bmp: 'image/bmp',
};
const VIDEO_TYPES = {
  mp4: 'video/mp4',
  m4v: 'video/x-m4v',
  mov: 'video/quicktime',
  webm: 'video/webm',
  mkv: 'video/x-matroska',
};
Object.assign(CONTENT_TYPES, VIDEO_TYPES);
const VIDEO_EXTS = Object.keys(VIDEO_TYPES);
const DIRECT_EXTS = Object.keys(CONTENT_TYPES);
const HEIC_EXTS = ['heic', 'heif'];
const ACCEPTED_EXTS = [...DIRECT_EXTS, ...HEIC_EXTS];
const MAX_NAME_BYTES = 200;

function extOf(name) {
  const i = name.lastIndexOf('.');
  return i <= 0 ? '' : name.slice(i + 1).toLowerCase();
}

function isDirectImage(name) {
  return DIRECT_EXTS.includes(extOf(name));
}

function isVideo(name) {
  return VIDEO_EXTS.includes(extOf(name));
}

function isHeic(name) {
  return HEIC_EXTS.includes(extOf(name));
}

function contentTypeFor(name) {
  return CONTENT_TYPES[extOf(name)] || 'application/octet-stream';
}

/**
 * Turns an untrusted, client-supplied filename into a safe single path
 * component with an accepted image extension. Returns null if that is not
 * possible (no / unknown extension).
 */
function sanitizeFilename(input) {
  if (typeof input !== 'string') return null;
  let name = input.normalize('NFC');
  // Only the last path component, whichever separator the client used.
  name = name.split(/[\\/]/).pop();
  // Anything that is not a letter, digit, space or one of a few harmless
  // punctuation marks becomes "_". This removes control characters, NUL,
  // quotes, shell/HTML metacharacters and path separators.
  name = name.replace(/[^\p{L}\p{M}\p{N} ._()+,\-]/gu, '_');
  name = name.replace(/\s+/g, ' ').trim();
  const dot = name.lastIndexOf('.');
  if (dot < 0) return null;
  const ext = name.slice(dot + 1).toLowerCase();
  if (!ACCEPTED_EXTS.includes(ext)) return null;
  // No leading dots (hidden files, "..") and no trailing dots/spaces.
  let base = name.slice(0, dot).replace(/^[. ]+/, '').replace(/[. ]+$/, '');
  if (!base) base = 'picture';
  const budget = MAX_NAME_BYTES - ext.length - 1;
  if (Buffer.byteLength(base) > budget) {
    const chars = Array.from(base);
    while (chars.length && Buffer.byteLength(chars.join('')) > budget) chars.pop();
    base = chars.join('').replace(/[. ]+$/, '') || 'picture';
  }
  return `${base}.${ext}`;
}

/** A name that may be used as a single path component as-is. */
function isSafeName(name) {
  return (
    typeof name === 'string' &&
    name.length > 0 &&
    !name.startsWith('.') &&
    !/[\\/\0]/.test(name) &&
    path.basename(name) === name
  );
}

/** `name.ext`, `name-1.ext`, `name-2.ext`, ... */
function* candidateNames(name) {
  yield name;
  const dot = name.lastIndexOf('.');
  const base = name.slice(0, dot);
  const ext = name.slice(dot);
  for (let i = 1; i < 10000; i++) yield `${base}-${i}${ext}`;
}

/**
 * Moves `tmpFile` into `dir` under `name` without ever replacing an existing
 * file: on a clash the next free `name-N.ext` is used. Returns the final name.
 */
function placeUnique(dir, tmpFile, name) {
  for (const candidate of candidateNames(name)) {
    try {
      // link() fails atomically with EEXIST, unlike rename().
      fs.linkSync(tmpFile, path.join(dir, candidate));
    } catch (e) {
      if (e.code === 'EEXIST') continue;
      throw e;
    }
    fs.unlinkSync(tmpFile);
    return candidate;
  }
  throw new Error('no free filename');
}

/** Cheap magic-number check so that only real image data is stored. */
function looksLikeImage(head, name) {
  if (!Buffer.isBuffer(head) || head.length < 12) return false;
  const ext = extOf(name);
  const ascii = (from, to) => head.toString('latin1', from, to);
  switch (ext) {
    case 'jpg':
    case 'jpeg':
      return head[0] === 0xff && head[1] === 0xd8 && head[2] === 0xff;
    case 'png':
      return head.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]));
    case 'gif':
      return ascii(0, 6) === 'GIF87a' || ascii(0, 6) === 'GIF89a';
    case 'webp':
      return ascii(0, 4) === 'RIFF' && ascii(8, 12) === 'WEBP';
    case 'bmp':
      return ascii(0, 2) === 'BM';
    case 'heic':
    case 'heif':
      return ascii(4, 8) === 'ftyp';
    case 'mp4':
    case 'm4v':
    case 'mov':
      // ISO media / QuickTime: the file starts with one of these atoms.
      return ['ftyp', 'moov', 'mdat', 'free', 'skip', 'wide', 'pnot'].includes(ascii(4, 8));
    case 'webm':
    case 'mkv':
      return head[0] === 0x1a && head[1] === 0x45 && head[2] === 0xdf && head[3] === 0xa3; // EBML
    default:
      return false;
  }
}

/**
 * The picture folder: lists the pictures that can currently be shown and
 * resolves a picture name to the file that should be served for it.
 *
 * A name is only ever looked up in the listing, never joined to a path, so a
 * request can not reach anything outside of the listing.
 *
 * Some formats are not served as they are, because the wall's Android
 * decoders cannot read them; a converted copy in the cache is served under
 * the picture's own name instead:
 *
 *   HEIC / HEIF        -> JPEG           (sips)
 *   still WebP         -> JPEG, or PNG if it has transparency (sips)
 *   animated WebP      -> animated GIF   (ffmpeg)
 *   animated GIF wider or taller than `gifMax` -> a smaller GIF (ffmpeg),
 *                         because slow frames cannot keep up with big ones;
 *                         if that fails the original is served, with a note
 *
 * Such a picture is listed once its conversion exists. Until then, and if the
 * conversion fails, it is in `unlisted` with the reason.
 *
 * `onChange` (set by the owner) is called when a background conversion ends.
 */
class Library {
  constructor({ dir, cacheDir, sipsPath = '/usr/bin/sips', ffmpegPath, runSips, runFfmpeg, probeDuration, gifMax = DEFAULT_GIF_MAX, log = () => {} }) {
    const ffmpeg = ffmpegPath === undefined ? findFfmpeg() : ffmpegPath;
    this.probeDuration = probeDuration || durationProber(ffmpeg ? path.join(path.dirname(ffmpeg), exeName('ffprobe')) : null);
    this._durations = new Map(); // key -> video length in ms, or null while unknown
    this.gifMax = gifMax;
    this._gifSizes = new Map(); // key -> longest side of a .gif file (0: not a GIF)
    this._noShrink = new Set(); // keys of big GIFs with a single frame
    this.dir = path.resolve(dir);
    this.cacheDir = path.resolve(cacheDir);
    this.runFfmpeg = runFfmpeg || toolRunner(ffmpeg, 180000);
    // Windows has no sips: ffmpeg makes the stills and thumbnails there
    this.runSips =
      runSips ||
      (process.platform === 'win32' && sipsPath === '/usr/bin/sips'
        ? (args) => this.runFfmpeg(sipsToFfmpegArgs(args))
        : toolRunner(sipsPath, 60000));
    this.log = log;
    this.onChange = () => {};
    this._extras = []; // files that live elsewhere: see setExtras
    this.entries = new Map();
    this.names = [];
    this.unlisted = new Map(); // name -> { name, source, pending, reason }
    this._jobs = new Map(); // output file -> Promise<boolean>
    this._failed = new Map(); // output file -> why it could not be produced
    this._probes = new Map(); // key -> webpInfo of the file's first bytes (or null)
    this._queue = [];
    this._running = 0;
    this._closed = false;
  }

  _key(source, st) {
    return crypto
      .createHash('sha1')
      .update(`${source}\0${Math.trunc(st.mtimeMs)}\0${st.size}`)
      .digest('hex');
  }

  /** What is in a .webp file, from its first bytes; null if it is not WebP. */
  _probe(key, source) {
    if (this._probes.has(key)) return this._probes.get(key);
    let info = null;
    try {
      const fd = fs.openSync(source, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
      try {
        const head = Buffer.alloc(4096);
        const n = fs.readSync(fd, head, 0, head.length, 0);
        info = webpInfo(head.subarray(0, n));
      } finally {
        fs.closeSync(fd);
      }
    } catch {}
    this._probes.set(key, info);
    return info;
  }

  /** Length of a video in ms; null until ffprobe has answered (or if it cannot). */
  _duration(key, source) {
    if (this._durations.has(key)) return this._durations.get(key);
    this._durations.set(key, null);
    Promise.resolve()
      .then(() => this.probeDuration(source))
      .then(
        (ms) => {
          if (this._closed || !this._durations.has(key) || !(ms > 0)) return;
          this._durations.set(key, Math.round(ms));
          this.onChange();
        },
        () => {},
      );
    return null;
  }

  /** Longest side of a .gif file according to its header; 0 if it is not a GIF. */
  _gifSize(key, source) {
    if (this._gifSizes.has(key)) return this._gifSizes.get(key);
    let side = 0;
    try {
      const fd = fs.openSync(source, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
      try {
        const head = Buffer.alloc(10);
        if (fs.readSync(fd, head, 0, 10, 0) === 10 && isGif(head)) side = Math.max(head.readUInt16LE(6), head.readUInt16LE(8));
      } finally {
        fs.closeSync(fd);
      }
    } catch {}
    this._gifSizes.set(key, side);
    return side;
  }

  /** How `name` has to be converted before it can be shown, or null. */
  _conversion(name, key, source) {
    if (extOf(name) === 'gif') {
      if (this._gifSize(key, source) <= this.gifMax || this._noShrink.has(key)) return null;
      return {
        ext: `s${this.gifMax}.gif`,
        type: 'image/gif',
        optional: true,
        run: async (tmp) => {
          const info = gifInfo(fs.readFileSync(source));
          if (!needsShrink(info, this.gifMax)) {
            this._noShrink.add(key);
            throw Object.assign(new Error('not an animation'), { skip: true });
          }
          await shrinkGif({ input: source, output: tmp, info, max: this.gifMax, runFfmpeg: this.runFfmpeg });
        },
      };
    }
    if (isHeic(name)) {
      return { ext: 'jpg', type: 'image/jpeg', what: 'HEIC picture', run: (tmp) => this.runSips(sipsStillArgs(source, tmp, 'jpeg')) };
    }
    if (extOf(name) !== 'webp') return null;
    const probe = this._probe(key, source);
    if (!probe) return null; // not really WebP: served as it is, like any other broken file
    if (probe.animated) {
      return {
        ext: 'gif',
        type: 'image/gif',
        animated: true,
        run: async (tmp) => {
          const info = webpInfo(fs.readFileSync(source));
          if (!info || info.frames < 2) {
            // Flagged as an animation but with a single frame: a still.
            return this.runSips(sipsStillArgs(source, tmp, 'png'));
          }
          const limits = { ...GIF_LIMITS, side: Math.min(GIF_LIMITS.side, this.gifMax) };
          await animatedWebpToGif({ input: source, output: tmp, info, runFfmpeg: this.runFfmpeg, limits });
        },
      };
    }
    const format = probe.hasAlpha ? 'png' : 'jpeg';
    return {
      ext: format === 'png' ? 'png' : 'jpg',
      type: format === 'png' ? 'image/png' : 'image/jpeg',
      what: 'WebP picture',
      run: (tmp) => this.runSips(sipsStillArgs(source, tmp, format)),
    };
  }

  /**
   * Files outside the folder that are offered as well, as `{ name, source, title }`: `name` is the
   * (safe, unique) name each goes by here, `source` its path. Their entries carry `external: true`,
   * and nothing here ever changes or removes such a file. Takes effect at the next scan.
   */
  setExtras(list) {
    this._extras = (list || []).filter((x) => x && isSafeName(x.name) && typeof x.source === 'string');
  }

  /** Re-reads the folder. Returns the sorted list of picture names. */
  scan() {
    let dirents;
    try {
      dirents = fs.readdirSync(this.dir, { withFileTypes: true });
    } catch (e) {
      if (this._lastScanError !== e.code) this.log(`cannot read ${this.dir}: ${e.message}`);
      this._lastScanError = e.code;
      dirents = [];
    }
    if (dirents.length) this._lastScanError = null;
    const entries = new Map();
    const unlisted = new Map();
    const keep = new Set();
    const candidates = dirents.map((d) => ({ name: d.name, source: path.join(this.dir, d.name) }));
    for (const x of this._extras) candidates.push({ name: x.name, source: x.source, title: x.title, external: true });
    for (const { name, source, title, external } of candidates) {
      if (!isSafeName(name)) continue;
      if (external && (entries.has(name) || unlisted.has(name))) continue; // a file in the folder has the name
      const direct = isDirectImage(name);
      if (!direct && !isHeic(name)) continue;
      let st;
      try {
        // lstat: symlinks are not followed, so the folder can not be used to
        // publish files that live elsewhere.
        st = fs.lstatSync(source);
      } catch {
        continue;
      }
      if (!st.isFile()) continue;
      const key = this._key(source, st);
      keep.add(key);
      const base = { name, source, mtime: Math.trunc(st.mtimeMs), key };
      if (external) Object.assign(base, { external: true, title: title || name });
      const conversion = this._conversion(name, key, source);
      if (!conversion) {
        const entry = { ...base, file: source, size: st.size, type: contentTypeFor(name) };
        if (isVideo(name)) {
          entry.video = true;
          entry.durationMs = this._duration(key, source);
        }
        entries.set(name, entry);
        continue;
      }
      // Offered once a converted copy exists in the cache.
      const out = path.join(this.cacheDir, `${key}.${conversion.ext}`);
      let cst = null;
      try {
        cst = fs.statSync(out);
      } catch {}
      if (cst && cst.isFile() && cst.size > 0) {
        entries.set(name, { ...base, file: out, size: cst.size, type: conversion.type, converted: true });
        continue;
      }
      if (conversion.optional && (this._failed.has(out) || this._noShrink.has(key))) {
        // Could not be made smaller: the original is served as it is.
        const entry = { ...base, file: source, size: st.size, type: conversion.type };
        if (this._failed.has(out)) entry.note = this._failed.get(out);
        entries.set(name, entry);
        continue;
      }
      if (this._failed.has(out)) {
        unlisted.set(name, { name, source, pending: false, reason: this._failed.get(out) });
        continue;
      }
      unlisted.set(name, { name, source, pending: true, reason: 'Converting…' });
      this._convert(source, out, conversion).then(() => {
        if (!this._closed) this.onChange();
      });
    }
    this.entries = entries;
    this.unlisted = unlisted;
    this.names = [...entries.keys()].sort(compareNames);
    this._prune(keep);
    return this.names;
  }

  get(name) {
    return typeof name === 'string' ? this.entries.get(name) || null : null;
  }

  list() {
    return this.names.map((n) => this.entries.get(n));
  }

  /** Pictures that are offered, but not quite as intended. */
  notes() {
    return this.list().filter((e) => e.note).map((e) => ({ name: e.name, message: e.note }));
  }

  /** Pictures in the folder that are not offered, and why. */
  problems() {
    return [...this.unlisted.values()]
      .map((u) => ({ name: u.name, pending: u.pending, reason: u.reason }))
      .sort((a, b) => compareNames(a.name, b.name));
  }

  /**
   * Resolves to the path of a small JPEG thumbnail for `entry`, or null if
   * none can be made (the caller then falls back to the full picture).
   */
  async thumbnail(entry, size = 400) {
    const out = path.join(this.cacheDir, `${entry.key}.thumb.jpg`);
    try {
      if (fs.statSync(out).size > 0) return out;
    } catch {}
    const ok = await this._convert(entry.file, out, {
      quiet: true,
      run: (tmp) =>
        entry.video
          ? this.runFfmpeg(videoFrameArgs(entry.file, tmp, (entry.durationMs || 0) / 10000, size))
          : this.runSips(['-s', 'format', 'jpeg', '-s', 'formatOptions', '75', '-Z', String(size), entry.file, '--out', tmp]),
    });
    return ok ? out : null;
  }

  /** Produces `out` with `job.run(tmpFile)`; at most two at a time, each output once. */
  _convert(source, out, job) {
    if (this._failed.has(out) || this._closed) return Promise.resolve(false);
    const running = this._jobs.get(out);
    if (running) return running;
    const promise = new Promise((resolve) => {
      this._queue.push(async () => {
        const tmp = `${out}.${process.pid}.tmp${path.extname(out)}`;
        try {
          if (this._closed) return resolve(false);
          fs.mkdirSync(this.cacheDir, { recursive: true });
          await job.run(tmp);
          if (fs.statSync(tmp).size === 0) throw new Error('empty output');
          fs.renameSync(tmp, out);
          resolve(true);
        } catch (e) {
          fs.rmSync(tmp, { force: true });
          if (e && e.skip) return resolve(false);
          const missing = e && e.code === 'ENOENT' && (!e.syscall || String(e.syscall).startsWith('spawn'));
          const reason = job.optional
            ? `Not made smaller for slow frames (${firstLine(e.message)}); the original GIF is used`
            : job.animated
            ? firstLine(e.message)
            : `Could not convert this ${job.what || 'picture'} (${missing ? 'sips is not available' : 'sips failed'})`;
          this._failed.set(out, reason);
          if (!job.quiet || !missing) {
            this.log(`could not convert ${path.basename(source)}: ${job.animated ? reason : firstLine(e.message)}`);
          }
          resolve(false);
        }
      });
      this._pump();
    });
    this._jobs.set(out, promise);
    promise.then(() => this._jobs.delete(out));
    return promise;
  }

  _pump() {
    while (this._running < 2 && this._queue.length) {
      const run = this._queue.shift();
      this._running++;
      run().finally(() => {
        this._running--;
        this._pump();
      });
    }
  }

  /** Removes cache files that no longer belong to a picture in the folder. */
  _prune(keep) {
    let files;
    try {
      files = fs.readdirSync(this.cacheDir);
    } catch {
      files = [];
    }
    for (const f of files) {
      const m = /^([0-9a-f]{40})\.(?:thumb\.|s\d+\.)?(?:jpg|png|gif)$/.exec(f);
      if (m && !keep.has(m[1])) fs.rmSync(path.join(this.cacheDir, f), { force: true });
    }
    for (const out of this._failed.keys()) {
      if (!keep.has(path.basename(out).slice(0, 40))) this._failed.delete(out);
    }
    for (const key of this._probes.keys()) if (!keep.has(key)) this._probes.delete(key);
    for (const key of this._durations.keys()) if (!keep.has(key)) this._durations.delete(key);
    for (const key of this._gifSizes.keys()) if (!keep.has(key)) this._gifSizes.delete(key);
    for (const key of this._noShrink) if (!keep.has(key)) this._noShrink.delete(key);
  }

  /** Settles once all queued conversions are done. */
  async idle() {
    while (this._jobs.size) await Promise.all([...this._jobs.values()]);
  }

  close() {
    // Queued conversions still run, see the flag and resolve to false.
    this._closed = true;
  }
}

/** ffmpeg arguments for one JPEG frame of a video, `seconds` in, at most `size` px wide. */
function videoFrameArgs(input, output, seconds, size) {
  return [
    '-hide_banner', '-loglevel', 'error', '-nostdin', '-y',
    '-protocol_whitelist', 'file',
    '-ss', seconds.toFixed(3),
    '-i', input,
    '-frames:v', '1',
    '-vf', `scale=${size}:-2`,
    '-f', 'mjpeg', output,
  ];
}

/** Returns `probe(file)` resolving to a video's length in ms (via ffprobe), or null. */
function durationProber(ffprobePath) {
  return (file) =>
    new Promise((resolve) => {
      if (!ffprobePath) return resolve(null);
      execFile(
        ffprobePath,
        ['-v', 'error', '-protocol_whitelist', 'file', '-show_entries', 'format=duration', '-of', 'default=nw=1:nk=1', file],
        { timeout: 20000, maxBuffer: 65536 },
        (err, stdout) => {
          const seconds = err ? NaN : parseFloat(String(stdout));
          resolve(Number.isFinite(seconds) && seconds > 0 ? Math.round(seconds * 1000) : null);
        },
      );
    });
}

function firstLine(s) {
  return String(s || '').split('\n')[0].slice(0, 200);
}

function compareNames(a, b) {
  const la = a.toLowerCase();
  const lb = b.toLowerCase();
  if (la < lb) return -1;
  if (la > lb) return 1;
  return a < b ? -1 : a > b ? 1 : 0;
}

module.exports = {
  ACCEPTED_EXTS,
  Library,
  candidateNames,
  compareNames,
  contentTypeFor,
  extOf,
  isDirectImage,
  isHeic,
  isSafeName,
  isVideo,
  looksLikeImage,
  videoFrameArgs,
  placeUnique,
  sanitizeFilename,
};
