'use strict';

const fs = require('node:fs');
const path = require('node:path');

// What the wall host can show (see pictures.js): other formats in the index are passed over.
const PHOTO_EXTS = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'heic'];
const VIDEO_EXTS = ['mp4', 'm4v', 'mov', 'mkv'];
const PHOTO_KINDS = ['both', 'mostly-videos', 'photos', 'videos'];
/** Of every four items drawn as 'mostly-videos', three are videos. */
const MOSTLY_VIDEO_SHARE = 0.75;
/** Albums that are never shown unless the caller says otherwise. */
const DEFAULT_EXCLUDE = ['Trash', 'Locked Folder', 'Failed Videos'];
const MAX_PHOTO_BYTES = 50 * 1024 * 1024; // the host's own limit for a picture
const MAX_VIDEO_BYTES = 200 * 1024 * 1024;
const POOL = 120; // random rows fetched per query
const RETRY_MS = 30000;

function openSqlite(file) {
  // Built into Node 22.5+; loaded late so the feed still starts on an older Node.
  const { DatabaseSync } = require('node:sqlite');
  return new DatabaseSync(file, { readOnly: true, timeout: 2000 });
}

/**
 * Random photos and videos out of a photo index: an SQLite database with a
 * `files` table (path relative to `root`, album, name, ext, kind 'photo' or
 * 'video', is_motion, size). The database is only ever read, and only opened
 * for the moment of a query, so whatever maintains it is not in the way.
 */
class PhotoIndex {
  constructor({ db, root, exclude, maxVideoBytes, log, now, open } = {}) {
    this.db = db ? path.resolve(db) : null;
    this.root = root ? path.resolve(root) : null;
    this.exclude = Array.isArray(exclude) ? exclude.filter((a) => typeof a === 'string') : DEFAULT_EXCLUDE;
    this.maxVideoBytes = maxVideoBytes > 0 ? maxVideoBytes : MAX_VIDEO_BYTES;
    this.log = log || (() => {});
    this.now = now || Date.now;
    this.open = open || openSqlite;
    this.error = null; // why the last query failed
    this._retryAt = 0;
    this._pool = [];
    this._poolKinds = null;
  }

  get configured() {
    return !!(this.db && this.root);
  }

  status() {
    return { configured: this.configured, error: this.error };
  }

  _where(kinds) {
    const list = (a) => a.map((e) => `'${e}'`).join(',');
    const parts = [];
    if (kinds !== 'videos') parts.push(`(kind = 'photo' AND ext IN (${list(PHOTO_EXTS)}) AND size <= ${MAX_PHOTO_BYTES})`);
    if (kinds !== 'photos') parts.push(`(kind = 'video' AND ext IN (${list(VIDEO_EXTS)}) AND size <= ${Math.trunc(this.maxVideoBytes)})`);
    return `is_motion = 0 AND size > 0 AND (${parts.join(' OR ')})`;
  }

  _refill(kinds) {
    if (this.now() < this._retryAt) return;
    let db = null;
    try {
      db = this.open(this.db);
      const marks = this.exclude.map(() => '?').join(',');
      const draw = (k, limit) =>
        db
          .prepare(
            `SELECT id, path, album, name, kind FROM files WHERE ${this._where(k)}` +
              (marks ? ` AND (album IS NULL OR album NOT IN (${marks}))` : '') +
              ` ORDER BY random() LIMIT ${limit}`,
          )
          .all(...this.exclude);
      if (kinds === 'mostly-videos') {
        // The library is nine-tenths photos, so the two are drawn apart and mixed.
        const videos = Math.round(POOL * MOSTLY_VIDEO_SHARE);
        const rows = [...draw('videos', videos), ...draw('photos', POOL - videos)];
        for (let i = rows.length - 1; i > 0; i--) {
          const j = Math.floor(Math.random() * (i + 1));
          [rows[i], rows[j]] = [rows[j], rows[i]];
        }
        this._pool = rows;
      } else {
        this._pool = draw(kinds, POOL);
      }
      this._poolKinds = kinds;
      if (this.error) this.log('photo index: reading it again');
      this.error = this._pool.length ? null : 'The photo index has nothing that can be shown';
      if (!this._pool.length) this._retryAt = this.now() + RETRY_MS;
    } catch (e) {
      const message = `Cannot read the photo index (${String(e.message).split('\n')[0].slice(0, 120)})`;
      if (this.error !== message) this.log(`photo index: ${e.message}`);
      this.error = message;
      this._pool = [];
      this._retryAt = this.now() + RETRY_MS;
    } finally {
      try {
        if (db) db.close();
      } catch {}
    }
  }

  /**
   * Up to `n` random items `{ id, file, name, album, video }` that exist on
   * disk, none of them with an id in `skip`. May return fewer (or none: see `error`).
   */
  take(n, kinds = 'both', skip = new Set()) {
    const out = [];
    if (!this.configured || n <= 0) return out;
    if (!PHOTO_KINDS.includes(kinds)) kinds = 'both';
    if (this._poolKinds !== kinds) this._pool = [];
    let refills = 0;
    while (out.length < n) {
      if (!this._pool.length) {
        if (refills++ >= 2) break;
        this._refill(kinds);
        if (!this._pool.length) break;
      }
      const row = this._pool.pop();
      if (!row || typeof row.path !== 'string' || typeof row.name !== 'string') continue;
      if (skip.has(row.id) || out.some((o) => o.id === row.id)) continue;
      // The index is not trusted to stay inside the folder it describes.
      const file = path.resolve(this.root, row.path);
      if (!file.startsWith(this.root + path.sep)) continue;
      try {
        if (!fs.statSync(file).isFile()) continue;
      } catch {
        continue; // moved or deleted since it was indexed
      }
      out.push({ id: row.id, file, name: row.name, album: typeof row.album === 'string' ? row.album : '', video: row.kind === 'video' });
    }
    return out;
  }
}

module.exports = { PhotoIndex, PHOTO_KINDS, PHOTO_EXTS, VIDEO_EXTS, DEFAULT_EXCLUDE };
