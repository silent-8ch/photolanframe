'use strict';

const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { Library, sanitizeFilename } = require('./pictures');
const { PhotoIndex, PHOTO_KINDS } = require('./photoindex');
const { Slideshow, MIN_INTERVAL, MAX_INTERVAL, DEFAULT_INTERVAL } = require('./slideshow');
const { HostLink, buildImageUrl, normalizeAddress, CONTROL_PORT } = require('./hostlink');
const { createDiscovery } = require('./discovery');
const { createHandler, MAX_UPLOAD_BYTES, MAX_VIDEO_BYTES } = require('./http');
const { Giphy, RATINGS, isGiphyId, isGiphyKey } = require('./giphy');
const { readAudioState, readChimes, readDevices, readInfoState, readScreenState, readWallState, setCameras, wallAspect, TRANSITIONS, OVERLAYS, BRIGHTNESS } = require('./wall');
const net = require('node:net');

const SERVER_DIR = path.resolve(__dirname, '..');
const DEFAULT_PORT = 47900;
const CONFIRM_TIMEOUT_MS = 45000; // host download timeout is 30 s
const RETRY_AFTER_ERROR_MS = 5000;
const VIDEO_CONFIRM_TIMEOUT_MS = 10 * 60 * 1000; // the host copies and probes the whole file
const VIDEO_PAD_MS = 2000; // a video on a host that does not say when it started is kept for its length plus this
const HOST_LEAD_MS = 2000; // the host starts the change to a new picture this long after accepting it
const TRANSITION_MS = 1500; // how long the host's transitions take
const PREPARE_MS = 1000; // how long the host needs to take in a picture, until it has been measured
const MAX_PREPARE_MS = 30000;
const LOOP_FALLBACK_MS = 2000; // how long a looping seekVideo may go unanswered
const LOOP_MIN_LEFT_MS = 1000; // a short video is not started over with less than this left of its turn
const STATE_WAIT_MS = 3000; // how long to wait for the answer to getState
const SOURCES = ['folder', 'giphy', 'both', 'photos', 'folder+photos', 'all'];
const PHOTO_BATCH = 24; // how many pictures of the photo index are on offer at a time
const PHOTO_KEEP_SHOWN = 4; // the last few that were shown stay, for "previous"

/** Which of the three kinds of source a `source` setting takes pictures from. */
function sourceUses(source) {
  return {
    folder: ['folder', 'both', 'folder+photos', 'all'].includes(source),
    giphy: ['giphy', 'both', 'all'].includes(source),
    photos: ['photos', 'folder+photos', 'all'].includes(source),
  };
}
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

const DEFAULT_VIEW = Object.freeze({ zoom: 1, cx: 0.5, cy: 0.5 });
const VIEW_SAVE_MS = 500; // a pinch sends many views; the file is written once it rests

/** `{zoom, cx, cy}` within the protocol's ranges, or null. */
function cleanView(v) {
  if (!v || typeof v !== 'object') return null;
  const ok = (n, min, max) => typeof n === 'number' && Number.isFinite(n) && n >= min && n <= max;
  if (!ok(v.zoom, 1, 8) || !ok(v.cx, 0, 1) || !ok(v.cy, 0, 1)) return null;
  return { zoom: v.zoom, cx: v.cx, cy: v.cy };
}

function sameView(a, b) {
  return Math.abs(a.zoom - b.zoom) < 1e-6 && Math.abs(a.cx - b.cx) < 1e-6 && Math.abs(a.cy - b.cy) < 1e-6;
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
    if (typeof o.cameras === 'boolean') s.cameras = o.cameras;
    if (SOURCES.includes(o.source)) s.source = o.source;
    if (typeof o.giphyQuery === 'string') s.giphyQuery = o.giphyQuery.slice(0, 100);
    if (RATINGS.includes(o.giphyRating)) s.giphyRating = o.giphyRating;
    if (isGiphyKey(o.giphyKey)) s.giphyKey = o.giphyKey;
    if (PHOTO_KINDS.includes(o.photosKinds)) s.photosKinds = o.photosKinds;
    if (typeof o.photosDb === 'string' && o.photosDb) s.photosDb = o.photosDb;
    if (typeof o.photosRoot === 'string' && o.photosRoot) s.photosRoot = o.photosRoot;
    if (o.views && typeof o.views === 'object' && !Array.isArray(o.views)) {
      const views = {};
      for (const [name, v] of Object.entries(o.views)) {
        const view = cleanView(v);
        if (view && !sameView(view, DEFAULT_VIEW)) views[name] = view;
      }
      if (Object.keys(views).length) s.views = views;
    }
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
 * giphyOptions, runSips, runFfmpeg.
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
    photosKinds: saved.photosKinds || 'both',
  };
  // The photo index (a database of a photo collection and the folder it describes) is only ever
  // named when the server is started; it is remembered for the next start.
  const photosDb = opts.photosDb || saved.photosDb || null;
  const photosRoot = opts.photosRoot || saved.photosRoot || null;
  const photoIndex = new PhotoIndex({ db: photosDb, root: photosRoot, log, now, ...(opts.photoIndexOptions || {}) });
  const photoBatchSize = opts.photoBatch ?? PHOTO_BATCH;
  let photoBatch = []; // { id, name, source, title, shown, gone }
  let photoSeq = 0;
  const photoShown = []; // names, oldest first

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
  let infoPages = null; // the host's info pages (never the API key); null when not connected or it has none
  let aspect = null; // width / height of the wall
  let imagePort = null; // the host's image port, once a state has named it
  let devices = [];
  let statsTimer = null;
  let loopTimer = null; // fires when a video that should loop ends
  let loopFallback = null;
  let loopWaiting = false; // seekVideo sent, no state yet
  let videoSeenRev = null;
  let videoSeenUrl = null;
  let videoSeenAt = 0;
  let audio = null; // the host's sound settings; null when unknown or it has none
  let chimes = null; // the host's chime settings {on, volume}; null when unknown
  let awaitingState = false; // connected, getState sent, no state seen yet
  let stateTimer = null;
  let pending = null; // { url, name, retried, timer }
  let retryTimer = null;
  let lastError = null; // { message, at, picture }
  let lastSaved = null;
  // The view (zoom and position) each folder picture was left at, by file name.
  const views = new Map(Object.entries(saved.views || {}));
  let viewFor = null; // URL of the picture the wall's view belongs to
  let viewWait = null; // the view sent for that picture, until the host reports it
  let viewTimer = null;
  let emptyLogged = false;
  const videoPadMs = opts.videoPadMs ?? VIDEO_PAD_MS;
  let prepareMs = PREPARE_MS; // what the host last needed between setImage and accepting the picture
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
      enabled: sourceUses(feed.source).giphy,
      key: effectiveKey(),
      query: feed.giphyQuery,
      rating: feed.giphyRating,
    });
  }

  /** What the slideshow runs over: folder pictures by name, then GIPHY in API order. */
  function itemKeys() {
    const uses = sourceUses(feed.source);
    // Pictures of the photo index go by their own names in the library, in the order they were drawn.
    const mine = library.names.filter((n) => !library.get(n).external);
    const drawn = library.names.filter((n) => library.get(n).external);
    const folder = [...(uses.folder ? mine : []), ...(uses.photos ? drawn : [])];
    const remote = uses.giphy ? giphy.items.map((i) => giphyKey(i.id)) : [];
    // After a restart the GIPHY list is not there yet: keep the saved picture
    // in place until the first answer says whether it still exists.
    if (resumeGiphy && giphy.state !== 'loading') resumeGiphy = null;
    if (resumeGiphy && uses.giphy && !remote.includes(resumeGiphy)) remote.push(resumeGiphy);
    return [...folder, ...remote];
  }

  function titleOf(key) {
    const id = giphyIdOf(key);
    if (!id) {
      const e = library.get(key);
      return e && e.external ? e.title : key;
    }
    const item = giphy.item(id);
    return item ? item.title : `GIPHY ${id}`;
  }

  /**
   * Keeps a small, ever-changing hand of random pictures from the photo index on offer: once one
   * has been shown it is swapped for a new one (the last few stay, so "previous" still works).
   */
  function dealPhotos() {
    const before = photoBatch.map((p) => p.name).join('\n');
    if (!sourceUses(feed.source).photos || !photoIndex.configured) {
      photoBatch = [];
      photoShown.length = 0;
    } else {
      const recent = new Set(photoShown.slice(-PHOTO_KEEP_SHOWN));
      photoBatch = photoBatch.filter((p) => !p.gone && (!p.shown || p.name === slideshow.current || recent.has(p.name)));
      const fresh = photoIndex.take(photoBatchSize - photoBatch.length, feed.photosKinds, new Set(photoBatch.map((p) => p.id)));
      for (const row of fresh) {
        const safe = sanitizeFilename(row.name);
        if (!safe) continue;
        // "~" never occurs in the name of an uploaded picture; the counter keeps them in the order drawn.
        const name = `gp~${String(++photoSeq).padStart(6, '0')}~${safe}`;
        photoBatch.push({ id: row.id, name, source: row.file, title: row.album ? `${row.album} / ${row.name}` : row.name, shown: false, gone: false });
      }
      while (photoShown.length > 50) photoShown.shift();
    }
    if (photoBatch.map((p) => p.name).join('\n') !== before) library.setExtras(photoBatch);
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

  /**
   * Every folder picture keeps the view it was left at. When the host starts
   * showing the current picture its remembered view is sent (the default for a
   * picture without one); a view the host reports after that is remembered.
   */
  function syncView() {
    const view = wall && cleanView(wall.view);
    if (!view || !hostImage) return;
    const key = slideshow.current;
    const url = wantedUrl();
    if (!url || hostImage.url !== url) return;
    const shownEntry = library.get(key);
    // Only pictures of the folder keep a view: the others come and go.
    const mine = giphyIdOf(key) || (shownEntry && shownEntry.external) ? null : key;
    if (viewFor !== url) {
      viewFor = url;
      const want = (mine && views.get(mine)) || DEFAULT_VIEW;
      viewWait = null;
      if (!sameView(view, want) && link.send({ type: 'setView', zoom: want.zoom, cx: want.cx, cy: want.cy })) viewWait = want;
      return;
    }
    if (viewWait) {
      if (sameView(view, viewWait)) viewWait = null;
      return;
    }
    if (!mine || !library.get(mine)) return;
    const old = views.get(mine) || DEFAULT_VIEW;
    if (sameView(old, view)) return;
    if (sameView(view, DEFAULT_VIEW)) views.delete(mine);
    else views.set(mine, view);
    if (viewTimer === null) {
      viewTimer = timers.setTimeout(() => {
        viewTimer = null;
        persist();
      }, VIEW_SAVE_MS);
    }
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
    const mine = { url, key, video: !!(entry && entry.video), name: titleOf(key), retried, timer: null, sentAt: hostNow() };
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
      chimes = readChimes(msg);
      sharing = readScreenState(msg);
      infoPages = readInfoState(msg);
      aspect = wallAspect(msg.devices);
      devices = readDevices(msg);
      if (img && typeof img === 'object' && Number.isInteger(img.port) && img.port > 0 && img.port < 65536) imagePort = img.port;
      // The slideshow leaves the wall alone while a screen is shared.
      slideshow.suspend(!!(sharing.screen && sharing.screen.active));
      if (pending && hostImage && hostImage.url === pending.url) {
        // image.at is HOST_LEAD_MS after the host accepted the picture: the rest of the wait was its work
        if (hostImage.at) prepareMs = Math.min(MAX_PREPARE_MS, Math.max(0, hostImage.at - HOST_LEAD_MS - pending.sentAt));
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
      syncView();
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
    chimes = null;
    hostClockOffset = 0;
    sharing = { screen: null, displays: null };
    infoPages = null;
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
    // A wall is never left on its cameras: a turn in progress ends here
    // (which sends it), and otherwise the host is told so anyway.
    if (!slideshow.endCameraTurn()) link.send(setCameras(false));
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
    chimes = null;
    hostClockOffset = 0;
    sharing = { screen: null, displays: null };
    infoPages = null;
    slideshow.suspend(false);
    clearLoop();
    loopWaiting = false;
    devices = [];
    awaitingState = false;
    clearStateTimer();
    clearPending();
    clearRetry();
    if (reason !== 'stopped') log(`lost wall host (${reason}); reconnecting`);
  });
  link.on('message', onMessage);

  /** A video shorter than the interval: it stays for the interval, like a picture, and loops meanwhile. */
  function shortVideo(durationMs) {
    return durationMs > 0 && durationMs < slideshow.interval * 1000;
  }

  /**
   * A video is kept for its own length (plus a little) instead of the normal
   * interval, unless it is shorter than the interval: then it keeps the
   * interval. `fromHost` is the length the host reported for what it shows;
   * until then ffprobe's answer on this machine is used.
   */
  function holdVideo(fromState = false) {
    const key = slideshow.current;
    const entry = key === null ? null : library.get(key);
    if (!entry || !entry.video) return;
    const onWall = hostImage && hostImage.durationMs > 0 && hostImage.url === wantedUrl();
    if (fromState && onWall) {
      if (shortVideo(hostImage.durationMs)) {
        // Back to the interval if this machine had taken it for a longer one.
        if (slideshow.holdMs !== null) slideshow.setHold(null);
        return;
      }
      // The video ends at image.at + durationMs on the host's clock; `at`
      // moves when someone seeks, and the advance moves with it.
      const remaining = hostImage.at
        ? hostImage.at + hostImage.durationMs - hostNow()
        : videoSeenAt + hostImage.durationMs - now(); // an older host: from when it appeared
      slideshow.setHold(Math.max(1, Math.round(remaining) + (hostImage.at ? videoEndPad() : videoPadMs)));
      return;
    }
    if (slideshow.holdMs !== null) return; // already timed; do not restart on every re-scan
    if (!(entry.durationMs > 0) || shortVideo(entry.durationMs)) return;
    slideshow.setHold(Math.round(entry.durationMs) + videoPadMs);
  }

  /**
   * How long after a video's end the next picture is asked for: negative, so
   * that the host has it ready and its transition runs over the video's last
   * moments (or, with no transition, cuts right at the end) instead of
   * leaving the last frame standing.
   */
  function videoEndPad() {
    if (opts.videoPadMs !== undefined) return videoPadMs;
    const overlap = wall && wall.effects && wall.effects.transition === 'none' ? 0 : TRANSITION_MS;
    return -(HOST_LEAD_MS + prepareMs + overlap);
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
   * A video that nothing is going to replace when it ends (it is the only
   * item, the slideshow is paused, or it is shorter than the interval and
   * stays for the interval) starts over when it ends: seekVideo to 0 right at
   * the end, every time. A host that does not answer the seek with a new
   * state (an older build) is sent the same picture again instead.
   */
  function scheduleLoop() {
    clearLoop();
    if (!running || !link.connected || slideshow.suspended) return;
    const entry = slideshow.current === null ? null : library.get(slideshow.current);
    if (!entry || !entry.video) return;
    if (!hostImage || !(hostImage.durationMs > 0) || hostImage.url !== wantedUrl()) return;
    const moving = slideshow.names.length > 1 && !slideshow.paused;
    if (moving && !shortVideo(hostImage.durationMs)) return; // the slideshow moves on at its end
    const startedAt = hostImage.at || videoSeenAt + hostClockOffset;
    const remaining = startedAt + hostImage.durationMs - hostNow();
    // No new round when the next picture is due as this one ends.
    if (moving && slideshow.nextAt !== null && now() + remaining > slideshow.nextAt - LOOP_MIN_LEFT_MS) return;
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

  /** Sends a message about one device (`message.id`). 'ok' | 'offline' | 'unknown'. */
  function deviceSend(message) {
    if (!link.connected) return 'offline';
    if (!devices.some((d) => d.id === message.id)) return 'unknown';
    return link.send(message) ? 'ok' : 'offline';
  }

  /** Sends a wall-wide setting to the host. False when there is no connection. */
  function wallSend(message) {
    return link.connected && link.send(message);
  }

  // ------------------------------------------------------------ pictures

  function rescan() {
    const before = library.get(slideshow.current);
    dealPhotos();
    const names = library.scan();
    // One that cannot be converted is dropped at the next deal.
    for (const p of photoBatch) {
      const problem = library.unlisted.get(p.name);
      if (problem && !problem.pending) p.gone = true;
    }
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
    const drawn = photoBatch.find((p) => p.name === name);
    if (drawn) {
      // From the photo index: only taken off the list, the file itself is never touched.
      drawn.gone = true;
      library.setExtras(photoBatch.filter((p) => !p.gone));
      rescan();
      return true;
    }
    rescan();
    const entry = library.get(name) || library.unlisted.get(name);
    if (!entry) return false;
    fs.unlinkSync(entry.source);
    rescan();
    if (views.delete(name)) persist();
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
    if (feed.photosKinds !== 'both') settings.photosKinds = feed.photosKinds;
    if (photosDb) settings.photosDb = photosDb;
    if (photosRoot) settings.photosRoot = photosRoot;
    // A picture of the photo index is not there after a restart.
    if (typeof settings.current === 'string' && settings.current.startsWith('gp~')) delete settings.current;
    if (slideshow.cameras) settings.cameras = true;
    if (views.size) settings.views = Object.fromEntries(views);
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
  // A camera turn (PROTOCOL.md, "Camera turn"): every phone mirrors its own camera meanwhile.
  slideshow.on('cameras', (on) => {
    if (wallSend(setCameras(on))) log(on ? 'camera turn' : 'camera turn over');
  });
  slideshow.on('show', () => {
    const drawn = photoBatch.find((p) => p.name === slideshow.current);
    if (drawn && !drawn.shown) {
      drawn.shown = true;
      photoShown.push(drawn.name);
    }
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
    if (e && e.external) Object.assign(item, { kind: 'photos', title: e.title });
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
      // The info pages (desktop host only): null when not connected or the host has none. Never the API key.
      info: infoPages,
      wallAspect: aspect,
      // Per-device stats as the host last reported them (ages are relative to hostNow).
      devices,
      // Sound (desktop host only): null when the host reports none.
      audio,
      // Camera turns (PROTOCOL.md, "Camera turn"): the setting, and whether one is in progress.
      cameras: slideshow.cameras,
      cameraTurn: slideshow.cameraTurn,
      // The Westminster chimes (PROTOCOL.md, "Chimes (v5)"): {on, volume}; null when not connected.
      chimes,
      nextAt: slideshow.nextAt,
      now: now(),
      lastError,
      pictures: library.list().filter((e) => !e.external).map((e) => ({ name: e.name, mtime: e.mtime, size: e.size })),
      // The photo index: whether one was named at start, what is drawn from it, and why it cannot be read.
      photos: { ...photoIndex.status(), kinds: feed.photosKinds },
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
        photosKinds: PHOTO_KINDS,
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
    hasInfo: () => !link.connected || infoPages !== null,
    deviceSend,
    seek,
    screenshot,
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
    setCameras: (on) => slideshow.setCameras(on),
    /** Values must already be validated (see http.js). */
    applySettings: ({ interval, shuffle, source, giphyQuery, giphyRating, giphyKey, photosKinds } = {}) => {
      if (interval !== undefined) slideshow.setInterval(interval);
      if (shuffle !== undefined) slideshow.setShuffle(shuffle);
      let changed = false;
      for (const [k, v] of Object.entries({ source, giphyQuery, giphyRating, giphyKey, photosKinds })) {
        if (v !== undefined && feed[k] !== v) {
          feed[k] = v;
          changed = true;
        }
      }
      if (changed) {
        configureGiphy();
        // Another kind of picture: the ones on offer that are not of that kind go.
        if (photosKinds !== undefined) for (const p of photoBatch) if (p.name !== slideshow.current) p.gone = true;
        rescan();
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
    // The wall is not left on its cameras.
    link.stop(setCameras(false));
    slideshow.stop();
    giphy.close();
    clearPending();
    clearRetry();
    clearStateTimer();
    clearLoop();
    if (viewTimer !== null) {
      timers.clearTimeout(viewTimer);
      viewTimer = null;
      persist();
    }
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
    if (server) {
      const s = server;
      server = null;
      await new Promise((resolve) => {
        s.close(() => resolve());
        s.closeAllConnections();
      });
    }
  }

  return { start, stop, status, ctl, link, slideshow, library, giphy, get port() { return httpPort; } };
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
