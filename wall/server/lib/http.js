'use strict';

const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const crypto = require('node:crypto');
const { pipeline } = require('node:stream');
const { sanitizeFilename, looksLikeImage, placeUnique, isVideo } = require('./pictures');
const { RATINGS, cleanQuery, isGiphyKey } = require('./giphy');
const { validateAudio, validateBrightness, validateCameras, validateChimeNow, validateChimes, validateDeviceChimes, validateEffects, validateInfo, validateInfoShow, validateScreen, validateSeek, validateView } = require('./wall');

const SOURCES = ['folder', 'giphy', 'both', 'photos', 'folder+photos', 'all'];
const PHOTO_KINDS = ['both', 'mostly-videos', 'photos', 'videos'];
const REMOTE_GIPHY = /^\/remote\/giphy\/([A-Za-z0-9]{1,64})\.gif$/;

const MAX_UPLOAD_BYTES = 50 * 1024 * 1024;
const MAX_VIDEO_BYTES = 2 * 1024 * 1024 * 1024;
const MAX_JSON_BYTES = 64 * 1024;

/** `imageOrigins`: where else the page may load pictures from (GIPHY's thumbnails). */
function contentSecurityPolicy(imageOrigins = []) {
  const img = ["'self'", 'blob:', 'data:', ...imageOrigins.filter((o) => /^https?:\/\/[A-Za-z0-9.*:\-\[\]]+$/.test(o))];
  return (
    `default-src 'none'; img-src ${img.join(' ')}; style-src 'unsafe-inline'; ` +
    "script-src 'self' 'unsafe-inline'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
  );
}

/** `host[:port]` from a Host header, lower-cased and normalised; null if malformed. */
function parseHostHeader(value) {
  if (typeof value !== 'string' || !value || /[\s/@?#\\]/.test(value)) return null;
  try {
    const u = new URL(`http://${value}`);
    return { host: u.host.toLowerCase(), hostname: u.hostname.toLowerCase().replace(/^\[|\]$/g, '') };
  } catch {
    return null;
  }
}

/**
 * The page is reached by IP address, `localhost` or an mDNS name. Any other
 * Host header means a foreign DNS name was pointed at us (DNS rebinding).
 */
function isAllowedHost(hostHeader, extraNames = []) {
  const h = parseHostHeader(hostHeader);
  if (!h) return false;
  if (net.isIP(h.hostname)) return true;
  if (h.hostname === 'localhost' || h.hostname.endsWith('.local')) return true;
  return extraNames.some((n) => n && n.toLowerCase() === h.hostname);
}

/**
 * State-changing requests must come from our own page (or from a non-browser
 * client, which sends neither Origin nor Sec-Fetch-Site).
 */
function isSameOrigin(headers) {
  const host = parseHostHeader(headers.host);
  if (!host) return false;
  const origin = headers.origin;
  if (origin !== undefined) {
    try {
      const u = new URL(origin);
      return u.protocol === 'http:' && u.host.toLowerCase() === host.host;
    } catch {
      return false; // includes "null"
    }
  }
  const site = headers['sec-fetch-site'];
  if (site !== undefined && site !== 'same-origin' && site !== 'none') return false;
  return true;
}

/** Decodes one URL path segment into a name; null if it is not exactly one. */
function decodeSegment(raw) {
  if (!raw || raw.includes('/')) return null;
  let name;
  try {
    name = decodeURIComponent(raw);
  } catch {
    return null;
  }
  if (!name || /[\\/\0]/.test(name)) return null;
  return name;
}

function sendJson(res, code, body) {
  const data = Buffer.from(JSON.stringify(body));
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': data.length,
    'Cache-Control': 'no-store',
  });
  res.end(data);
}

function sendError(res, code, message) {
  sendJson(res, code, { error: message });
}

/** Answers and then closes the connection without reading the rest of the body. */
function rejectBody(req, res, code, message) {
  if (res.headersSent) return req.destroy();
  res.setHeader('Connection', 'close');
  res.on('finish', () => req.destroy());
  sendError(res, code, message);
}

/**
 * A `Range` header against a file of `size` bytes:
 *   null                 no (usable) range: send everything
 *   { start, end }       one satisfiable range, inclusive
 *   'unsatisfiable'      answer 416
 * Only a single `bytes=` range is honoured; anything else is ignored, as the
 * HTTP specification allows.
 */
function parseRange(header, size) {
  if (typeof header !== 'string') return null;
  const m = /^bytes=(\d*)-(\d*)$/.exec(header.trim());
  if (!m || (m[1] === '' && m[2] === '')) return null;
  if (m[1] === '') {
    // Suffix: the last N bytes.
    const n = Number(m[2]);
    if (!Number.isSafeInteger(n)) return null;
    if (n === 0 || size === 0) return 'unsatisfiable';
    return { start: Math.max(0, size - n), end: size - 1 };
  }
  const start = Number(m[1]);
  const end = m[2] === '' ? size - 1 : Number(m[2]);
  if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end)) return null;
  if (m[2] !== '' && end < start) return null;
  if (start >= size) return 'unsatisfiable';
  return { start, end: Math.min(end, size - 1) };
}

function sendFile(req, res, file, type, cacheControl) {
  const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
  fs.open(file, flags, (err, fd) => {
    if (err) return sendError(res, 404, 'Not found');
    fs.fstat(fd, (err2, st) => {
      if (err2 || !st.isFile()) {
        fs.close(fd, () => {});
        return sendError(res, 404, 'Not found');
      }
      const range = parseRange(req.headers.range, st.size);
      if (range === 'unsatisfiable') {
        fs.close(fd, () => {});
        res.writeHead(416, { 'Content-Range': `bytes */${st.size}`, 'Accept-Ranges': 'bytes', 'Content-Length': 0 });
        return res.end();
      }
      const start = range ? range.start : 0;
      const end = range ? range.end : st.size - 1;
      const headers = {
        'Content-Type': type,
        'Content-Length': st.size === 0 ? 0 : end - start + 1,
        'Accept-Ranges': 'bytes',
        'Cache-Control': cacheControl,
        'Cross-Origin-Resource-Policy': 'same-origin',
      };
      if (range) headers['Content-Range'] = `bytes ${start}-${end}/${st.size}`;
      res.writeHead(range ? 206 : 200, headers);
      if (req.method === 'HEAD' || st.size === 0) {
        fs.close(fd, () => {});
        return res.end();
      }
      // Exactly the bytes promised in Content-Length, even if the file grows.
      const stream = fs.createReadStream(null, { fd, start, end, autoClose: true });
      pipeline(stream, res, () => {});
    });
  });
}

function readJson(req, cb) {
  const chunks = [];
  let size = 0;
  let done = false;
  const finish = (err, value) => {
    if (done) return;
    done = true;
    cb(err, value);
  };
  req.on('data', (c) => {
    size += c.length;
    if (size > MAX_JSON_BYTES) return finish(Object.assign(new Error('Body too large'), { status: 413 }));
    chunks.push(c);
  });
  req.on('error', (e) => finish(e));
  req.on('end', () => {
    const text = Buffer.concat(chunks).toString('utf8').trim();
    if (!text) return finish(null, {});
    try {
      const v = JSON.parse(text);
      if (!v || typeof v !== 'object' || Array.isArray(v)) throw new Error('not an object');
      finish(null, v);
    } catch {
      finish(Object.assign(new Error('Invalid JSON'), { status: 400 }));
    }
  });
}

/** This machine's own name, with and without its domain. */
function ownHostNames() {
  const name = os.hostname();
  return [name, name.split('.')[0]];
}

/**
 * Builds the request handler. `ctl` is the application:
 *   status(), library, dir, rescan(), show(name), next(), prev(), pause(),
 *   resume(), applySettings({interval, shuffle}), setCameras(on), deletePicture(name)
 */
function createHandler(ctl, { pagePath, maxUploadBytes: maxImageBytes = MAX_UPLOAD_BYTES, maxVideoBytes = MAX_VIDEO_BYTES, hostNames = ownHostNames(), imageOrigins = [] } = {}) {
  const page = fs.readFileSync(pagePath);
  const CSP = contentSecurityPolicy(imageOrigins);

  function upload(req, res, query) {
    const name = sanitizeFilename(query.get('name') || '');
    if (!name) {
      return rejectBody(req, res, 400, 'Not an accepted type (jpg, png, webp, gif, bmp, heic, mp4, mov, m4v, webm, mkv)');
    }
    const video = isVideo(name);
    const maxUploadBytes = video ? maxVideoBytes : maxImageBytes;
    const tooBig = `${video ? 'Video' : 'Picture'} is larger than ${Math.round(maxUploadBytes / 1024 / 1024)} MB`;
    const declared = Number(req.headers['content-length']);
    if (declared > maxUploadBytes) return rejectBody(req, res, 413, tooBig);

    const tmp = path.join(ctl.dir, `.upload-${crypto.randomBytes(8).toString('hex')}.tmp`);
    const out = fs.createWriteStream(tmp, { flags: 'wx', mode: 0o644 });
    let size = 0;
    let head = Buffer.alloc(0);
    let failed = false;
    let finished = false;
    const fail = (code, message) => {
      if (failed || finished) return;
      failed = true;
      req.pause();
      // Remove the partial file only once the stream has let go of it, and
      // answer after that so nothing is left behind when the client hears.
      const cleanup = () => {
        try {
          fs.rmSync(tmp, { force: true });
        } catch {}
        rejectBody(req, res, code, message);
      };
      if (out.closed) return cleanup();
      out.once('close', cleanup);
      out.destroy();
    };
    out.on('error', () => fail(500, 'Could not store the picture'));
    req.on('data', (chunk) => {
      if (failed) return;
      size += chunk.length;
      if (size > maxUploadBytes) return fail(413, tooBig);
      if (head.length < 16) head = Buffer.concat([head, chunk.subarray(0, 16 - head.length)]);
      if (!out.write(chunk)) {
        req.pause();
        out.once('drain', () => req.resume());
      }
    });
    req.on('error', () => fail(400, 'Upload interrupted'));
    req.on('close', () => {
      if (!req.complete) fail(400, 'Upload interrupted');
    });
    req.on('end', () => {
      if (failed) return;
      out.end(() => {
        if (failed) return;
        if (!looksLikeImage(head, name)) return fail(400, video ? 'That file is not a valid video' : 'That file is not a valid picture');
        let finalName;
        try {
          finalName = placeUnique(ctl.dir, tmp, name);
        } catch {
          return fail(500, 'Could not store the picture');
        }
        finished = true;
        // A picture that needs converting is only accepted if that works.
        ctl.settleUpload(finalName).then(
          (result) => {
            if (result.error) sendError(res, 415, result.error);
            else sendJson(res, 201, { name: finalName, listed: !!result.listed });
          },
          () => sendError(res, 500, 'Could not store the picture'),
        );
      });
    });
  }

  function picture(req, res, raw, thumb) {
    const name = decodeSegment(raw);
    if (name === null) return sendError(res, 404, 'Not found');
    let entry = ctl.library.get(name);
    if (!entry) {
      ctl.rescan();
      entry = ctl.library.get(name);
    }
    if (!entry) return sendError(res, 404, 'Not found');
    const cache = 'private, max-age=86400';
    if (!thumb) return sendFile(req, res, entry.file, entry.type, cache);
    // No thumbnail: a picture stands in for itself, a video cannot.
    const fallback = () => (entry.video ? sendError(res, 404, 'No thumbnail') : sendFile(req, res, entry.file, entry.type, cache));
    ctl.library.thumbnail(entry).then((file) => (file ? sendFile(req, res, file, 'image/jpeg', cache) : fallback()), fallback);
  }

  /** A GIPHY item, served from our cache (downloaded first if need be). */
  function remote(req, res, pathname) {
    const m = REMOTE_GIPHY.exec(pathname);
    if (!m || !ctl.giphy.known(m[1])) return sendError(res, 404, 'Not found');
    const id = m[1];
    const serve = () => {
      const file = ctl.giphy.cached(id);
      if (!file) return sendError(res, 404, 'Not found');
      sendFile(req, res, file.file, 'image/gif', 'private, max-age=86400');
    };
    if (ctl.giphy.cached(id)) return serve();
    ctl.giphy.ensure(id).then(serve, () => sendError(res, 404, 'Not found'));
  }

  /** Validates a settings change; returns `{ patch }` or `{ error }`. */
  function settingsPatch(body) {
    const patch = {};
    if (body.interval !== undefined) {
      if (typeof body.interval !== 'number' || !Number.isFinite(body.interval) || body.interval <= 0) {
        return { error: 'interval must be a number of seconds' };
      }
      patch.interval = body.interval;
    }
    if (body.shuffle !== undefined) {
      if (typeof body.shuffle !== 'boolean') return { error: 'shuffle must be true or false' };
      patch.shuffle = body.shuffle;
    }
    if (body.source !== undefined) {
      if (!SOURCES.includes(body.source)) return { error: `source must be one of: ${SOURCES.join(', ')}` };
      patch.source = body.source;
    }
    if (body.photosKinds !== undefined) {
      if (!PHOTO_KINDS.includes(body.photosKinds)) return { error: `photosKinds must be one of: ${PHOTO_KINDS.join(', ')}` };
      patch.photosKinds = body.photosKinds;
    }
    if (body.giphyQuery !== undefined) {
      const q = cleanQuery(body.giphyQuery);
      if (q === null) return { error: 'giphyQuery must be text' };
      patch.giphyQuery = q;
    }
    if (body.giphyRating !== undefined) {
      if (!RATINGS.includes(body.giphyRating)) return { error: `giphyRating must be one of: ${RATINGS.join(', ')}` };
      patch.giphyRating = body.giphyRating;
    }
    if (body.giphyKey !== undefined) {
      // An empty string forgets the saved key.
      if (body.giphyKey !== '' && !isGiphyKey(body.giphyKey)) return { error: 'That does not look like a GIPHY API key' };
      patch.giphyKey = body.giphyKey;
    }
    return { patch };
  }

  const WALL = {
    '/api/effects': validateEffects,
    '/api/view': validateView,
    '/api/brightness': validateBrightness,
    '/api/audio': validateAudio,
    '/api/chimes': validateChimes,
    '/api/chime': validateChimeNow,
    '/api/device-chimes': validateDeviceChimes,
  };

  function api(req, res, pathname, query) {
    const method = req.method;
    if (pathname === '/api/status') {
      if (method !== 'GET' && method !== 'HEAD') return methodNotAllowed(res, 'GET');
      return sendJson(res, 200, ctl.status());
    }

    const isDelete = pathname.startsWith('/api/pictures/');
    const posts = ['/api/show', '/api/next', '/api/prev', '/api/pause', '/api/resume', '/api/settings', '/api/upload', '/api/seek', '/api/screen', '/api/info', '/api/info/show', '/api/cameras', ...Object.keys(WALL)];
    if (!isDelete && !posts.includes(pathname)) return sendError(res, 404, 'Not found');
    const want = isDelete ? 'DELETE' : 'POST';
    if (method !== want) return methodNotAllowed(res, want);
    if (!isSameOrigin(req.headers)) return rejectBody(req, res, 403, 'Cross-origin request refused');

    if (isDelete) {
      const name = decodeSegment(pathname.slice('/api/pictures/'.length));
      if (name === null) return sendError(res, 404, 'Not found');
      let ok;
      try {
        ok = ctl.deletePicture(name);
      } catch {
        return sendError(res, 500, 'Could not delete the picture');
      }
      return ok ? sendJson(res, 200, ctl.status()) : sendError(res, 404, 'No such picture');
    }
    if (pathname === '/api/upload') return upload(req, res, query);

    readJson(req, (err, body) => {
      if (err) return rejectBody(req, res, err.status || 400, err.message);
      switch (pathname) {
        case '/api/cameras': {
          // A setting of the feed's slideshow, not a message to the wall.
          const checked = validateCameras(body);
          if (checked.error) return sendError(res, 400, checked.error);
          ctl.setCameras(checked.on);
          break;
        }
        case '/api/screen': {
          const checked = validateScreen(body, ctl.displays());
          if (checked.error) return sendError(res, 400, checked.error);
          if (!ctl.wallSend(checked.message)) return sendError(res, 503, 'Not connected to the wall');
          break;
        }
        case '/api/info': {
          // The info pages of the desktop host; a Google Maps key in it is passed on, never kept or logged here.
          const checked = validateInfo(body);
          if (checked.error) return sendError(res, 400, checked.error);
          if (!ctl.wallSend(checked.message)) return sendError(res, 503, 'Not connected to the wall');
          break;
        }
        case '/api/info/show': {
          const checked = validateInfoShow(body);
          if (checked.error) return sendError(res, 400, checked.error);
          if (!ctl.hasInfo()) return sendError(res, 409, 'This wall host has no info pages');
          if (!ctl.wallSend(checked.message)) return sendError(res, 503, 'Not connected to the wall');
          break;
        }
        case '/api/seek': {
          const checked = validateSeek(body);
          if (checked.error) return sendError(res, 400, checked.error);
          const result = ctl.seek(checked.message);
          if (result === 'offline') return sendError(res, 503, 'Not connected to the wall');
          if (result === 'novideo') return sendError(res, 409, 'The wall is not showing a video');
          break;
        }
        case '/api/show': {
          const key = body.key !== undefined ? body.key : body.name;
          if (typeof key !== 'string') return sendError(res, 400, 'name is required');
          if (!ctl.show(key)) return sendError(res, 404, 'No such picture');
          break;
        }
        case '/api/device-chimes': {
          const checked = WALL[pathname](body);
          if (checked.error) return sendError(res, 400, checked.error);
          const result = ctl.deviceSend(checked.message);
          if (result === 'offline') return sendError(res, 503, 'Not connected to the wall');
          if (result === 'unknown') return sendError(res, 404, 'No such device');
          break;
        }
        case '/api/effects':
        case '/api/view':
        case '/api/audio':
        case '/api/chimes':
        case '/api/chime':
        case '/api/brightness': {
          const checked = WALL[pathname](body);
          if (checked.error) return sendError(res, 400, checked.error);
          if (!ctl.wallSend(checked.message)) return sendError(res, 503, 'Not connected to the wall');
          break;
        }
        case '/api/next':
          ctl.next();
          break;
        case '/api/prev':
          ctl.prev();
          break;
        case '/api/pause':
          ctl.pause();
          break;
        case '/api/resume':
          ctl.resume();
          break;
        case '/api/settings': {
          const checked = settingsPatch(body);
          if (checked.error) return sendError(res, 400, checked.error);
          ctl.applySettings(checked.patch);
          break;
        }
      }
      sendJson(res, 200, ctl.status());
    });
  }

  function methodNotAllowed(res, allow) {
    res.setHeader('Allow', allow);
    sendError(res, 405, 'Method not allowed');
  }

  return function handler(req, res) {
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Referrer-Policy', 'no-referrer');
    try {
      if (!isAllowedHost(req.headers.host, hostNames)) return rejectBody(req, res, 403, 'Unknown host name');
      const url = req.url || '';
      if (!url.startsWith('/')) return rejectBody(req, res, 400, 'Bad request');
      const q = url.indexOf('?');
      const pathname = q < 0 ? url : url.slice(0, q);
      const query = new URLSearchParams(q < 0 ? '' : url.slice(q + 1));
      const readOnly = req.method === 'GET' || req.method === 'HEAD';

      if (pathname.startsWith('/api/')) return api(req, res, pathname, query);
      if (!readOnly) return rejectBody(req, res, 405, 'Method not allowed');
      if (pathname === '/' || pathname === '/index.html') {
        res.writeHead(200, {
          'Content-Type': 'text/html; charset=utf-8',
          'Content-Length': page.length,
          'Cache-Control': 'no-cache',
          'Content-Security-Policy': CSP,
          'X-Frame-Options': 'DENY',
        });
        return res.end(req.method === 'HEAD' ? undefined : page);
      }
      if (pathname.startsWith('/img/')) return picture(req, res, pathname.slice(5), false);
      if (pathname.startsWith('/thumb/')) return picture(req, res, pathname.slice(7), true);
      if (pathname.startsWith('/remote/')) return remote(req, res, pathname);
      if (pathname.startsWith('/screen/')) {
        // A screenshot of one of the host's displays, fetched from the host for the page.
        const m = /^\/screen\/(\d{1,2})\.jpg$/.exec(pathname);
        if (!m) return sendError(res, 404, 'Not found');
        return void ctl.screenshot(Number(m[1])).then(
          (jpeg) => {
            if (!jpeg) return sendError(res, 502, 'No screenshot from the wall host');
            res.writeHead(200, { 'Content-Type': 'image/jpeg', 'Content-Length': jpeg.length, 'Cache-Control': 'no-store' });
            res.end(req.method === 'HEAD' ? undefined : jpeg);
          },
          () => sendError(res, 502, 'No screenshot from the wall host'),
        );
      }
      if (pathname === '/favicon.ico') {
        res.writeHead(204);
        return res.end();
      }
      return sendError(res, 404, 'Not found');
    } catch (e) {
      if (!res.headersSent) sendError(res, 500, 'Internal error');
      else res.destroy();
    }
  };
}

module.exports = {
  MAX_UPLOAD_BYTES,
  MAX_VIDEO_BYTES,
  createHandler,
  parseRange,
  decodeSegment,
  isAllowedHost,
  isSameOrigin,
  parseHostHeader,
};
