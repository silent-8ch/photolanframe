'use strict';

const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { Library } = require('./pictures');
const { Slideshow, MIN_INTERVAL, MAX_INTERVAL, DEFAULT_INTERVAL } = require('./slideshow');
const { HostLink, buildImageUrl, normalizeAddress, CONTROL_PORT } = require('./hostlink');
const { createDiscovery } = require('./discovery');
const { createHandler, MAX_UPLOAD_BYTES, MAX_VIDEO_BYTES } = require('./http');
const { Giphy, RATINGS, isGiphyId, isGiphyKey } = require('./giphy');
const { readAudioState, readCalibrationReply, readCameras, readDevices, readScreenState, readWallState, wallAspect, TRANSITIONS, OVERLAYS, BRIGHTNESS } = require('./wall');
const { readGeometry, tidyCalibration, tidyTilt } = require('./sense');
const { SenseHub } = require('./sensehub');
const net = require('node:net');

const SERVER_DIR = path.resolve(__dirname, '..');
const DEFAULT_PORT = 47900;
const CONFIRM_TIMEOUT_MS = 45000; // host download timeout is 30 s
const RETRY_AFTER_ERROR_MS = 5000;
const VIDEO_CONFIRM_TIMEOUT_MS = 10 * 60 * 1000; // the host copies and probes the whole file
const VIDEO_PAD_MS = 2000; // a video is kept for its length plus this
const LOOP_FALLBACK_MS = 2000; // how long a looping seekVideo may go unanswered
const STATE_WAIT_MS = 3000; // how long to wait for the answer to getState
const CALIBRATE_TIMEOUT_MS = 5000; // a capture takes the host 2 s
const SOURCES = ['folder', 'giphy', 'both'];
const GIPHY_PREFIX = 'giphy:';

/** Slideshow key of a GIPHY item. Folder pictures use their file name, which always has an extension. */
function giphyKey(id) {
  return GIPHY_PREFIX + id;
}

/** The GIPHY id in a slideshow key, or null if it is a folder picture. */
function giphyIdOf(key) {
  if (typeof key !== 'string' || !key.startsWith(GIPHY_PREFIX)) return null;
  const id = key.slice(GIPHY_PREFIX.length);
  return isGiphyId(id) ? id : null;
}

function loadSettings(file) {
  try {
    const o = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (!o || typeof o !== 'object' || Array.isArray(o)) return {};
    const s = {};
    if (typeof o.interval === 'number') s.interval = o.interval;
    if (typeof o.paused === 'boolean') s.paused = o.paused;
    if (typeof o.shuffle === 'boolean') s.shuffle = o.shuffle;
    if (typeof o.current === 'string') s.current = o.current;
    if (SOURCES.includes(o.source)) s.source = o.source;
    if (typeof o.giphyQuery === 'string') s.giphyQuery = o.giphyQuery.slice(0, 100);
    if (RATINGS.includes(o.giphyRating)) s.giphyRating = o.giphyRating;
    if (isGiphyKey(o.giphyKey)) s.giphyKey = o.giphyKey;
    return s;
  } catch {
    return {};
  }
}

function saveSettings(file, settings) {
  const tmp = `${file}.tmp`;
  // Owner-only: the file may hold the GIPHY API key.
  fs.writeFileSync(tmp, JSON.stringify(settings, null, 2) + '\n', { mode: 0o600 });
  fs.renameSync(tmp, file);
}

function remoteGiphyUrl(localAddress, port, id, version) {
  const addr = normalizeAddress(localAddress);
  const host = net.isIPv6(addr) ? `[${addr}]` : addr;
  return `http://${host}:${port}/remote/giphy/${id}.gif?v=${Math.trunc(version)}`;
}

/**
 * Wires the picture folder, GIPHY, the slideshow, the link to the wall host
 * and the HTTP server together.
 *
 * Options: dir, port, host, hostPort, stateFile, cacheDir, sipsPath,
 * ffmpegPath, giphyKey, giphyBase, log, and for tests: timers, now, random,
 * discovery, linkOptions, rescanMs, maxUploadBytes, watch, stateWaitMs,
 * giphyOptions, runSips, runFfmpeg, calibrateTimeoutMs.
 */
function createApp(opts = {}) {
  const dir = path.resolve(opts.dir || path.join(SERVER_DIR, 'pictures'));
  const stateFile = path.resolve(opts.stateFile || path.join(SERVER_DIR, 'state.json'));
  const cacheDir = path.resolve(opts.cacheDir || path.join(SERVER_DIR, '.cache'));
  const log = opts.log || (() => {});
  const timers = opts.timers || { setTimeout, clearTimeout };
  const now = opts.now || Date.now;
  const manualHost = opts.host || null;
  const hostPort = opts.hostPort || CONTROL_PORT;
  const rescanMs = opts.rescanMs ?? 15000;
  const stateWaitMs = opts.stateWaitMs ?? STATE_WAIT_MS;
  const calibrateTimeoutMs = opts.calibrateTimeoutMs ?? CALIBRATE_TIMEOUT_MS;
  // A key given when starting the server wins over one saved from the page.
  const startKey = isGiphyKey(opts.giphyKey) ? opts.giphyKey : null;

  fs.mkdirSync(dir, { recursive: true });
  // Leftovers of uploads that were cut short by a crash.
  for (const f of fs.readdirSync(dir)) {
    if (/^\.upload-[0-9a-f]{16}\.tmp$/.test(f)) fs.rmSync(path.join(dir, f), { force: true });
  }

  const saved = loadSettings(stateFile);
  const feed = {
    source: saved.source || 'folder',
    giphyQuery: saved.giphyQuery || '',
    giphyRating: saved.giphyRating || 'g',
    giphyKey: saved.giphyKey || '',
  };

  const library = new Library({
    dir,
    cacheDir,
    sipsPath: opts.sipsPath,
    ffmpegPath: opts.ffmpegPath,
    runSips: opts.runSips,
    runFfmpeg: opts.runFfmpeg,
    probeDuration: opts.probeDuration,
    gifMax: opts.gifMax,
    log,
  });
  const giphy = new Giphy({
    cacheDir,
    baseUrl: opts.giphyBase,
    timers,
    now,
    log,
    gifMax: opts.gifMax,
    runFfmpeg: opts.runFfmpeg,
    ...(opts.giphyOptions || {}),
  });
  const slideshow = new Slideshow({ ...saved, timers, now, random: opts.random });
  const discovery = manualHost ? null : opts.discovery || createDiscovery();

  let httpPort = null;
  let server = null;
  let watcher = null;
  let watchDebounce = null;
  let rescanTimer = null;
  let running = false;
  let lastFound = null; // last host found by discovery
  let hostName = null;
  let hostImage = null; // image of the last `state`, or null when unknown / none
  let wall = null; // wall-wide settings of the last `state`, null when unknown
  let hostClockOffset = 0; // host clock minus ours, from its pongs (0 until known)
  let sharing = { screen: null, displays: null }; // the host's screen sharing; nulls when it has none
  let aspect = null; // width / height of the wall
  let imagePort = null; // the host's image port, once a state has named it
  let devices = [];
  // The cameras' latest reports, sent live to the page (PROTOCOL.md, "Camera sensing").
  const sense = new SenseHub({ now, ...(opts.senseOptions || {}) });
  let statsTimer = null;
  let calibrating = null; // { message, resolve, timer }: a calibrate sent, its answer not yet in
  let loopTimer = null; // fires when a video that should loop ends
  let loopFallback = null;
  let loopWaiting = false; // seekVideo sent, no state yet
  let videoSeenRev = null;
  let videoSeenUrl = null;
  let videoSeenAt = 0;
  let audio = null; // the host's sound settings; null when unknown or it has none
  let cameras = null; // whether the frames' cameras are on; null when unknown
  let awaitingState = false; // connected, getState sent, no state seen yet
  let stateTimer = null;
  let pending = null; // { url, name, retried, timer }
  let retryTimer = null;
  let lastError = null; // { message, at, picture }
  let lastSaved = null;
  let emptyLogged = false;
  const videoPadMs = opts.videoPadMs ?? VIDEO_PAD_MS;
  const failedVideos = new Set(); // videos the host refused since the last picture it accepted
  let resumeGiphy = giphyIdOf(saved.current) ? saved.current : null;

  const link = new HostLink({
    resolveHost: async () => {
      if (manualHost) return { host: manualHost, port: hostPort };
      const found = await discovery.discover();
      if (found) {
        if (!lastFound || lastFound.host !== found.host) log(`found wall host "${found.name}" at ${found.host}:${found.port}`);
        lastFound = found;
      }
      // An address that worked before is still worth a try when mDNS is quiet.
      return found || lastFound;
    },
    timers,
    ...(opts.linkOptions || {}),
  });

  // ------------------------------------------------------------ items

  function effectiveKey() {
    return startKey || feed.giphyKey || '';
  }

  function configureGiphy() {
    giphy.configure({
      enabled: feed.source !== 'folder',
      key: effectiveKey(),
      query: feed.giphyQuery,
      rating: feed.giphyRating,
    });
  }

  /** What the slideshow runs over: folder pictures by name, then GIPHY in API order. */
  function itemKeys() {
    const folder = feed.source !== 'giphy' ? library.names : [];
    const remote = feed.source !== 'folder' ? giphy.items.map((i) => giphyKey(i.id)) : [];
    // After a restart the GIPHY list is not there yet: keep the saved picture
    // in place until the first answer says whether it still exists.
    if (resumeGiphy && giphy.state !== 'loading') resumeGiphy = null;
    if (resumeGiphy && feed.source !== 'folder' && !remote.includes(resumeGiphy)) remote.push(resumeGiphy);
    return [...folder, ...remote];
  }

  function titleOf(key) {
    const id = giphyIdOf(key);
    if (!id) return key;
    const item = giphy.item(id);
    return item ? item.title : `GIPHY ${id}`;
  }

  function refreshItems() {
    slideshow.setPictures(itemKeys());
    evictGiphy();
  }

  /** Drops cached GIFs that left the list (not while a new list is on its way). */
  function evictGiphy() {
    if (giphy.state === 'loading') return;
    const keep = new Set();
    const current = giphyIdOf(slideshow.current);
    if (current) keep.add(current);
    giphy.evict(keep);
  }

  // ------------------------------------------------------------ host link

  /** The URL the host should be showing, or null if there is none (yet). */
  function wantedUrl() {
    const key = slideshow.current;
    if (key === null || !link.connected || !link.localAddress || !httpPort) return null;
    const id = giphyIdOf(key);
    if (id) {
      const file = giphy.cached(id);
      return file ? remoteGiphyUrl(link.localAddress, httpPort, id, file.mtime) : null;
    }
    const entry = library.get(key);
    return entry ? buildImageUrl(link.localAddress, httpPort, entry.name, entry.mtime) : null;
  }

  function clearPending() {
    if (pending && pending.timer !== null) timers.clearTimeout(pending.timer);
    pending = null;
  }

  function clearRetry() {
    if (retryTimer !== null) timers.clearTimeout(retryTimer);
    retryTimer = null;
  }

  function clearStateTimer() {
    if (stateTimer !== null) timers.clearTimeout(stateTimer);
    stateTimer = null;
  }

  function setError(message, picture) {
    lastError = { message: String(message).slice(0, 300), at: now(), picture: picture || null };
    log(`error: ${lastError.message}${picture ? ` (${picture})` : ''}`);
  }

  /** Downloads the current GIPHY item, then shows it. */
  function fetchCurrent(key, id) {
    giphy.ensure(id).then((ok) => {
      if (!running) return;
      if (ok) {
        if (slideshow.current === key) push();
      } else {
        // If it can never work it was dropped from the list, which moves the
        // slideshow on; otherwise the next tick tries the next one.
        setError(`GIPHY picture ${giphy.problem(id) || 'could not be downloaded'}`, null);
      }
    });
  }

  /** Tells the host to show the current picture, unless it already does. */
  function push({ retried = false, force = false } = {}) {
    const key = slideshow.current;
    const id = giphyIdOf(key);
    if (id && !giphy.cached(id)) {
      fetchCurrent(key, id);
      return false;
    }
    // A video this host has just refused is not offered again right away.
    if (failedVideos.has(key)) return false;
    const url = wantedUrl();
    if (!url) return false;
    if (!force && hostImage && hostImage.url === url) return false;
    if (pending && pending.url === url) return false;
    clearPending();
    clearRetry();
    if (!link.send({ type: 'setImage', url })) return false;
    const entry = library.get(key);
    const mine = { url, key, video: !!(entry && entry.video), name: titleOf(key), retried, timer: null };
    mine.timer = timers.setTimeout(() => {
      mine.timer = null;
      if (pending !== mine) return;
      pending = null;
      setError('The wall host did not confirm the picture', mine.name);
    }, mine.video ? VIDEO_CONFIRM_TIMEOUT_MS : CONFIRM_TIMEOUT_MS);
    pending = mine;
    log(`showing ${mine.name}`);
    return true;
  }

  function onMessage(msg) {
    if (msg.type === 'state') {
      const img = msg.image;
      hostImage =
        img && typeof img === 'object' && typeof img.url === 'string'
          ? { url: img.url, rev: typeof img.rev === 'number' ? img.rev : null }
          : null;
      if (hostImage && img.kind === 'video') hostImage.kind = 'video';
      if (hostImage && typeof img.durationMs === 'number' && img.durationMs > 0) hostImage.durationMs = img.durationMs;
      if (hostImage && typeof img.at === 'number' && img.at > 0) hostImage.at = img.at;
      wall = readWallState(msg);
      audio = readAudioState(msg);
      cameras = readCameras(msg);
      sharing = readScreenState(msg);
      aspect = wallAspect(msg.devices);
      devices = readDevices(msg);
      sense.setDevices(readGeometry(msg.devices));
      sense.setTilt(tidyTilt(msg.tilt));
      sense.setCalibration(tidyCalibration(msg.calibration));
      // A reset is not answered by itself: its state says it is done.
      if (calibrating && calibrating.message.action === 'reset' && sense.calibration === null) endCalibrate(200, { reset: true });
      if (img && typeof img === 'object' && Number.isInteger(img.port) && img.port > 0 && img.port < 65536) imagePort = img.port;
      // The slideshow leaves the wall alone while a screen is shared.
      slideshow.suspend(!!(sharing.screen && sharing.screen.active));
      if (pending && hostImage && hostImage.url === pending.url) {
        clearPending();
        // The error of a skipped video stays up; anything else is over now.
        if (!(lastError && lastError.video)) lastError = null;
        failedVideos.clear();
      }
      // For a host without image.at: when this picture was first seen.
      if (hostImage && (hostImage.rev !== videoSeenRev || hostImage.url !== videoSeenUrl)) {
        videoSeenRev = hostImage.rev;
        videoSeenUrl = hostImage.url;
        videoSeenAt = now();
      }
      loopWaiting = false;
      holdVideo(true);
      scheduleLoop();
      if (awaitingState) {
        // The answer to getState (or any state): now we know what is showing.
        awaitingState = false;
        clearStateTimer();
        push();
      }
    } else if (msg.type === 'error') {
      if (loopWaiting && !pending) {
        // The host refused the seek that should have looped the video.
        loopWaiting = false;
        clearLoop();
        push({ force: true });
        return;
      }
      // Of what we send, only setImage is answered with an error.
      const failed = pending;
      clearPending();
      setError(typeof msg.message === 'string' ? msg.message : 'Error', failed && failed.name);
      if (failed && failed.video) {
        // This host cannot play it (a phone host, or a broken file): move on.
        lastError.video = true;
        failedVideos.add(failed.key);
        // Unless everything left is a refused video (then there is nothing to move on to).
        if (slideshow.current === failed.key && slideshow.names.some((n) => !failedVideos.has(n))) {
          for (let i = 0; i <= slideshow.names.length; i++) {
            if (!failedVideos.has(slideshow.next())) break;
          }
        }
      } else if (failed && !failed.retried) {
        // The host refuses a picture while it is busy with another one.
        clearRetry();
        retryTimer = timers.setTimeout(() => {
          retryTimer = null;
          if (wantedUrl() === failed.url) push({ retried: true });
        }, RETRY_AFTER_ERROR_MS);
      }
    } else if (msg.type === 'pong') {
      // The host's clock, for anything timed from `image.at`.
      if (typeof msg.host === 'number' && Number.isFinite(msg.host)) {
        const sent = typeof msg.t === 'number' && Number.isFinite(msg.t) ? msg.t : null;
        const local = sent !== null && sent <= now() ? (sent + now()) / 2 : now();
        hostClockOffset = msg.host - local;
      }
    } else if (msg.type === 'sense') {
      sense.update(msg);
    } else if (msg.type === 'calibration') {
      // The answer to our calibrate: a step names itself, finish and reset do not.
      if (!calibrating) return;
      const reply = readCalibrationReply(msg);
      const step = calibrating.message.step;
      if (step ? reply.step !== step : msg.step !== undefined) return;
      endCalibrate(reply.error ? 422 : 200, reply);
    } else if (msg.type === 'nav') {
      // Someone swiped on a frame.
      if (msg.dir === 1) ctl.next();
      else if (msg.dir === -1) ctl.prev();
    }
  }

  link.on('connect', (info) => {
    hostImage = null;
    wall = null;
    audio = null;
    cameras = null;
    hostClockOffset = 0;
    sharing = { screen: null, displays: null };
    slideshow.suspend(false);
    clearLoop();
    loopWaiting = false;
    devices = [];
    hostName = lastFound && lastFound.host === info.remoteAddress ? lastFound.name : null;
    log(`connected to wall host ${info.remoteAddress}:${info.remotePort} (we are ${info.localAddress})`);
    // Ask what the wall is showing. A host that predates getState ignores
    // it; then the current picture is simply sent after a short wait.
    awaitingState = true;
    link.send({ type: 'getState' });
    // Every frame's camera reports, forwarded to us from now on.
    link.send({ type: 'watchSense', on: true });
    clearStateTimer();
    stateTimer = timers.setTimeout(() => {
      stateTimer = null;
      if (!awaitingState) return;
      awaitingState = false;
      push();
    }, stateWaitMs);
  });
  link.on('disconnect', (reason) => {
    hostImage = null;
    wall = null;
    audio = null;
    cameras = null;
    hostClockOffset = 0;
    sharing = { screen: null, displays: null };
    slideshow.suspend(false);
    clearLoop();
    loopWaiting = false;
    devices = [];
    sense.clear();
    endCalibrate(503, { error: 'Lost the connection to the wall' });
    awaitingState = false;
    clearStateTimer();
    clearPending();
    clearRetry();
    if (reason !== 'stopped') log(`lost wall host (${reason}); reconnecting`);
  });
  link.on('message', onMessage);

  /**
   * A video is kept for its own length (plus a little) instead of the normal
   * interval. `fromHost` is the length the host reported for what it shows;
   * until then ffprobe's answer on this machine is used.
   */
  function holdVideo(fromState = false) {
    const key = slideshow.current;
    const entry = key === null ? null : library.get(key);
    if (!entry || !entry.video) return;
    const onWall = hostImage && hostImage.durationMs > 0 && hostImage.url === wantedUrl();
    if (fromState && onWall) {
      // The video ends at image.at + durationMs on the host's clock; `at`
      // moves when someone seeks, and the advance moves with it.
      const remaining = hostImage.at
        ? hostImage.at + hostImage.durationMs - hostNow()
        : videoSeenAt + hostImage.durationMs - now(); // an older host: from when it appeared
      slideshow.setHold(Math.max(1, Math.round(remaining) + videoPadMs));
      return;
    }
    if (slideshow.holdMs !== null) return; // already timed; do not restart on every re-scan
    if (!(entry.durationMs > 0)) return;
    slideshow.setHold(Math.round(entry.durationMs) + videoPadMs);
  }

  function hostNow() {
    return now() + hostClockOffset;
  }

  function clearLoop() {
    if (loopTimer !== null) timers.clearTimeout(loopTimer);
    if (loopFallback !== null) timers.clearTimeout(loopFallback);
    loopTimer = null;
    loopFallback = null;
  }

  /**
   * A video that nothing is going to replace (it is the only item, or the
   * slideshow is paused) starts over when it ends: seekVideo to 0 right at
   * the end, every time. A host that does not answer the seek with a new
   * state (an older build) is sent the same picture again instead.
   */
  function scheduleLoop() {
    clearLoop();
    if (!running || !link.connected || slideshow.suspended) return;
    const entry = slideshow.current === null ? null : library.get(slideshow.current);
    if (!entry || !entry.video) return;
    if (!hostImage || !(hostImage.durationMs > 0) || hostImage.url !== wantedUrl()) return;
    const replaced = slideshow.names.length > 1 && !slideshow.paused;
    if (replaced) return; // the slideshow moves on by itself
    const startedAt = hostImage.at || videoSeenAt + hostClockOffset;
    const remaining = startedAt + hostImage.durationMs - hostNow();
    loopTimer = timers.setTimeout(() => {
      loopTimer = null;
      const before = hostImage;
      if (!before || !link.send({ type: 'seekVideo', positionMs: 0 })) return;
      loopWaiting = true;
      loopFallback = timers.setTimeout(() => {
        loopFallback = null;
        if (!loopWaiting) return;
        loopWaiting = false;
        // No new state: this host does not know seekVideo.
        if (hostImage === before) push({ force: true });
      }, LOOP_FALLBACK_MS);
    }, Math.max(0, Math.round(remaining)));
  }

  /** A JPEG screenshot of one of the host's displays (for the region picker), or null. */
  function screenshot(display) {
    return new Promise((resolve) => {
      if (!link.connected || !link.target || !Number.isInteger(display) || display < 0 || display > 15) return resolve(null);
      const port = opts.hostImagePort || imagePort || link.target.port + 1;
      let done = false;
      const finish = (value) => {
        if (done) return;
        done = true;
        resolve(value);
      };
      const req = http.get({ host: link.target.host, port, path: `/screen/${display}.jpg`, agent: false, timeout: 8000 }, (res) => {
        if (res.statusCode !== 200) {
          res.resume();
          return finish(null);
        }
        const chunks = [];
        let size = 0;
        res.on('data', (c) => {
          size += c.length;
          if (size > 16 * 1024 * 1024) {
            req.destroy();
            return finish(null);
          }
          chunks.push(c);
        });
        res.on('end', () => {
          const jpeg = Buffer.concat(chunks);
          finish(jpeg.length > 3 && jpeg[0] === 0xff && jpeg[1] === 0xd8 ? jpeg : null);
        });
        res.on('error', () => finish(null));
      });
      req.on('timeout', () => req.destroy());
      req.on('error', () => finish(null));
    });
  }

  /** Jumps within the video on the wall. 'ok' | 'offline' | 'novideo'. */
  function seek(message) {
    if (!link.connected) return 'offline';
    if (!hostImage || hostImage.kind !== 'video') return 'novideo';
    return link.send(message) ? 'ok' : 'offline';
  }

  /**
   * Sends a validated `calibrate` message and waits for the host's answer.
   * Resolves to `{ code, body }` for the page: 200 with the reply, 422 when
   * the host says it failed, 409 while another one is under way, 503 without
   * a host, 504 when it does not answer.
   */
  function calibrate(message) {
    return new Promise((resolve) => {
      if (!link.connected) return resolve({ code: 503, body: { error: 'Not connected to the wall' } });
      if (calibrating) return resolve({ code: 409, body: { error: 'A calibration step is already under way' } });
      if (!link.send(message)) return resolve({ code: 503, body: { error: 'Not connected to the wall' } });
      const mine = { message, resolve, timer: null };
      mine.timer = timers.setTimeout(() => {
        mine.timer = null;
        if (calibrating === mine) endCalibrate(504, { error: 'The wall host did not answer (it may need an update)' });
      }, calibrateTimeoutMs);
      calibrating = mine;
    });
  }

  function endCalibrate(code, body) {
    const c = calibrating;
    if (!c) return;
    calibrating = null;
    if (c.timer !== null) timers.clearTimeout(c.timer);
    c.resolve({ code, body });
  }

  /** Sends a wall-wide setting to the host. False when there is no connection. */
  function wallSend(message) {
    return link.connected && link.send(message);
  }

  // ------------------------------------------------------------ pictures

  function rescan() {
    const before = library.get(slideshow.current);
    const names = library.scan();
    refreshItems();
    if (!slideshow.names.length) {
      if (!emptyLogged) log(feed.source === 'folder' ? `no pictures in ${dir} yet` : 'nothing to show yet');
      emptyLogged = true;
    } else {
      emptyLogged = false;
    }
    // Same name, new contents: the URL changed, so show it again.
    const after = library.get(slideshow.current);
    if (running && before && after && before.name === after.name && before.mtime !== after.mtime) push();
    if (running) holdVideo();
    return names;
  }

  function deletePicture(name) {
    rescan();
    const entry = library.get(name) || library.unlisted.get(name);
    if (!entry) return false;
    fs.unlinkSync(entry.source);
    rescan();
    return true;
  }

  /**
   * After an upload: waits for a conversion the picture may need. A picture
   * that cannot be converted is removed again; resolves to `{ error }` then.
   */
  async function settleUpload(name) {
    rescan();
    if (library.get(name)) return { listed: true };
    if (!library.unlisted.has(name)) return { listed: false };
    await library.idle();
    if (!running) return { listed: false };
    rescan();
    if (library.get(name)) return { listed: true };
    const problem = library.unlisted.get(name);
    if (problem && !problem.pending) {
      fs.rmSync(problem.source, { force: true });
      rescan();
      return { error: problem.reason };
    }
    return { listed: false };
  }

  library.onChange = () => {
    if (running) rescan();
  };
  giphy.onChange = () => {
    if (running) refreshItems();
  };

  // ------------------------------------------------------------ slideshow

  function persist() {
    const settings = slideshow.settings();
    // Only what differs from the defaults, so a folder-only setup stays as it was.
    if (feed.source !== 'folder') settings.source = feed.source;
    if (feed.giphyQuery) settings.giphyQuery = feed.giphyQuery;
    if (feed.giphyRating !== 'g') settings.giphyRating = feed.giphyRating;
    if (feed.giphyKey) settings.giphyKey = feed.giphyKey;
    const text = JSON.stringify(settings);
    if (text === lastSaved) return;
    try {
      saveSettings(stateFile, settings);
      lastSaved = text;
    } catch (e) {
      log(`could not save ${stateFile}: ${e.message}`);
    }
  }

  slideshow.on('tick', rescan);
  slideshow.on('show', () => {
    holdVideo();
    push();
    evictGiphy();
  });
  slideshow.on('change', persist);
  // Paused or not, alone or not: whether the video loops depends on it.
  slideshow.on('change', scheduleLoop);

  function describe(key) {
    const id = giphyIdOf(key);
    if (id) {
      const item = giphy.item(id);
      const full = `/remote/giphy/${id}.gif`;
      return { key, kind: 'giphy', id, title: item ? item.title : `GIPHY ${id}`, thumb: (item && item.thumb) || full, full };
    }
    const e = library.get(key);
    const q = `${encodeURIComponent(key)}?v=${e ? e.mtime : 0}`;
    const item = { key, kind: 'folder', name: key, title: key, thumb: `/thumb/${q}`, full: `/img/${q}` };
    if (e && e.video) Object.assign(item, { video: true, durationMs: e.durationMs });
    return item;
  }

  function status() {
    const url = wantedUrl();
    const g = giphy.status();
    return {
      host: {
        connected: link.connected,
        address: link.target ? link.target.host : manualHost,
        port: link.target ? link.target.port : manualHost ? hostPort : null,
        name: hostName,
        discovery: !manualHost,
        localAddress: link.localAddress,
      },
      current: slideshow.current,
      currentItem: slideshow.current === null ? null : describe(slideshow.current),
      showing: !!(url && hostImage && hostImage.url === url),
      pending: !!pending,
      hostImage,
      settings: { interval: slideshow.interval, paused: slideshow.paused, shuffle: slideshow.shuffle },
      source: feed.source,
      giphy: {
        // Never the key itself: only whether there is one, and where from.
        keySet: !!effectiveKey(),
        keyFrom: startKey ? 'startup' : feed.giphyKey ? 'page' : null,
        query: feed.giphyQuery,
        rating: feed.giphyRating,
        state: g.state,
        error: g.error,
        count: g.count,
        fetchedAt: g.fetchedAt,
      },
      wall: wall && {
        brightness: wall.brightness,
        effects: wall.effects,
        view: wall.view,
      },
      // The host's clock now (ms), for positions timed from hostImage.at; null when not connected.
      hostNow: link.connected ? Math.round(hostNow()) : null,
      // Screen sharing (desktop host only): nulls when the host reports none.
      screen: sharing.screen,
      displays: sharing.displays,
      sharing: !!(sharing.screen && sharing.screen.active),
      wallAspect: aspect,
      // Per-device stats as the host last reported them (ages are relative to hostNow).
      devices,
      // Sound (desktop host only): null when the host reports none.
      audio,
      // Whether the frames' cameras are on (PROTOCOL.md, "Turning the cameras on and off"); null when not connected.
      cameras,
      // How far the wall leans back and the camera calibration (PROTOCOL.md, "Tilt and calibration"); null when unknown / none.
      tilt: sense.tilt,
      calibration: sense.calibration,
      nextAt: slideshow.nextAt,
      now: now(),
      lastError,
      pictures: library.list().map((e) => ({ name: e.name, mtime: e.mtime, size: e.size })),
      items: slideshow.names.map(describe),
      skipped: library.problems(),
      // Pictures that are shown, but not as intended (for instance a GIF that could not be shrunk).
      notices: [
        ...library.notes(),
        ...[...giphy.notes].map(([id, message]) => ({ name: titleOf(giphyKey(id)), message })),
      ],
      limits: {
        maxUploadBytes: opts.maxUploadBytes || MAX_UPLOAD_BYTES,
        maxVideoBytes: opts.maxVideoBytes || MAX_VIDEO_BYTES,
        minInterval: MIN_INTERVAL,
        maxInterval: MAX_INTERVAL,
        gifMax: library.gifMax,
        sources: SOURCES,
        ratings: RATINGS,
        transitions: TRANSITIONS,
        overlays: OVERLAYS,
        brightness: BRIGHTNESS,
      },
    };
  }

  const ctl = {
    dir,
    library,
    giphy,
    status,
    rescan,
    deletePicture,
    settleUpload,
    wallSend,
    seek,
    calibrate,
    screenshot,
    sense,
    displays: () => sharing.displays,
    show: (name) => {
      rescan();
      return slideshow.show(name);
    },
    next: () => {
      rescan();
      return slideshow.next();
    },
    prev: () => {
      rescan();
      return slideshow.prev();
    },
    pause: () => slideshow.pause(),
    resume: () => slideshow.resume(),
    /** Values must already be validated (see http.js). */
    applySettings: ({ interval, shuffle, source, giphyQuery, giphyRating, giphyKey } = {}) => {
      if (interval !== undefined) slideshow.setInterval(interval);
      if (shuffle !== undefined) slideshow.setShuffle(shuffle);
      let changed = false;
      for (const [k, v] of Object.entries({ source, giphyQuery, giphyRating, giphyKey })) {
        if (v !== undefined && feed[k] !== v) {
          feed[k] = v;
          changed = true;
        }
      }
      if (changed) {
        configureGiphy();
        refreshItems();
        persist();
      }
    },
  };

  // ------------------------------------------------------------ lifecycle

  async function start() {
    const handler = createHandler(ctl, {
      pagePath: path.join(SERVER_DIR, 'public', 'index.html'),
      maxUploadBytes: opts.maxUploadBytes,
      maxVideoBytes: opts.maxVideoBytes,
      imageOrigins: giphy.imageOrigins(),
    });
    server = http.createServer(handler);
    server.on('clientError', (err, socket) => {
      if (socket.writable) socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      else socket.destroy();
    });
    await new Promise((resolve, reject) => {
      server.once('error', reject);
      // No address: all interfaces, so the wall host can fetch the pictures.
      server.listen(opts.port ?? DEFAULT_PORT, () => {
        server.removeListener('error', reject);
        resolve();
      });
    });
    httpPort = server.address().port;
    running = true;

    configureGiphy();
    rescan();
    slideshow.start();
    persist();

    if (opts.watch !== false) {
      try {
        watcher = fs.watch(dir, () => {
          if (watchDebounce) clearTimeout(watchDebounce);
          watchDebounce = setTimeout(() => {
            watchDebounce = null;
            if (running) rescan();
          }, 250);
        });
        watcher.on('error', () => {});
      } catch {
        watcher = null; // the periodic re-scan still picks changes up
      }
    }
    if (rescanMs > 0) {
      rescanTimer = setInterval(() => running && rescan(), rescanMs);
      rescanTimer.unref();
    }
    // Device stats ride along with state, which the host does not broadcast
    // for them alone: ask regularly.
    const statsMs = opts.statsMs ?? 5000;
    if (statsMs > 0) {
      statsTimer = setInterval(() => link.connected && link.send({ type: 'getState' }), statsMs);
      statsTimer.unref();
    }
    link.start();
    return { port: httpPort };
  }

  async function stop() {
    running = false;
    link.stop();
    slideshow.stop();
    giphy.close();
    clearPending();
    clearRetry();
    clearStateTimer();
    clearLoop();
    endCalibrate(503, { error: 'The feed is stopping' });
    if (statsTimer) clearInterval(statsTimer);
    statsTimer = null;
    if (watcher) watcher.close();
    watcher = null;
    if (watchDebounce) clearTimeout(watchDebounce);
    watchDebounce = null;
    if (rescanTimer) clearInterval(rescanTimer);
    rescanTimer = null;
    if (discovery) discovery.close();
    library.close();
    sense.close();
    if (server) {
      const s = server;
      server = null;
      await new Promise((resolve) => {
        s.close(() => resolve());
        s.closeAllConnections();
      });
    }
  }

  return { start, stop, status, ctl, link, sense, slideshow, library, giphy, get port() { return httpPort; } };
}

module.exports = {
  createApp,
  giphyIdOf,
  giphyKey,
  loadSettings,
  saveSettings,
  DEFAULT_PORT,
  DEFAULT_INTERVAL,
  SERVER_DIR,
  SOURCES,
};
