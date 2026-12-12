'use strict';

// The wall-wide settings the control page can change (PROTOCOL.md, "Effects
// (v2)" and `setBrightness`): validation of what we send, and reading of
// what the host reports.

const TRANSITIONS = ['fade', 'wipe', 'wipe-left', 'wipe-down', 'wipe-up', 'slide', 'zoom', 'circle', 'random', 'none'];
const OVERLAYS = ['none', 'snow', 'rain', 'fireflies', 'sweep'];
const EFFECT_FIELDS = {
  drift: 'boolean',
  transition: TRANSITIONS,
  overlay: OVERLAYS,
  ball: 'boolean',
  clock: 'boolean',
  window: 'boolean',
};
const BRIGHTNESS = { min: 0.05, max: 1 };
const ZOOM = { min: 1, max: 8 };

const fail = (error) => ({ error });
const isNumber = (v) => typeof v === 'number' && Number.isFinite(v);

/** `{drift?, transition?, overlay?, ball?, clock?, window?}` -> a `setEffects` message. */
function validateEffects(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const message = { type: 'setEffects' };
  let count = 0;
  for (const [field, value] of Object.entries(body)) {
    const rule = Object.hasOwn(EFFECT_FIELDS, field) ? EFFECT_FIELDS[field] : null;
    if (!rule) return fail(`unknown effect "${String(field).slice(0, 40)}"`);
    if (rule === 'boolean') {
      if (typeof value !== 'boolean') return fail(`${field} must be true or false`);
    } else if (typeof value !== 'string' || !rule.includes(value)) {
      return fail(`${field} must be one of: ${rule.join(', ')}`);
    }
    message[field] = value;
    count++;
  }
  if (!count) return fail('nothing to change');
  return { message };
}

/** `{zoom, cx, cy}` -> a `setView` message. */
function validateView(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const { zoom, cx, cy } = body;
  if (!isNumber(zoom) || zoom < ZOOM.min || zoom > ZOOM.max) return fail(`zoom must be a number from ${ZOOM.min} to ${ZOOM.max}`);
  for (const [name, v] of [['cx', cx], ['cy', cy]]) {
    if (!isNumber(v) || v < 0 || v > 1) return fail(`${name} must be a number from 0 to 1`);
  }
  return { message: { type: 'setView', zoom, cx, cy } };
}

/** `{value}` -> a `setBrightness` message. */
function validateBrightness(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const { value } = body;
  if (!isNumber(value) || value < BRIGHTNESS.min || value > BRIGHTNESS.max) {
    return fail(`value must be a number from ${BRIGHTNESS.min} to ${BRIGHTNESS.max}`);
  }
  return { message: { type: 'setBrightness', value } };
}

/** `{on}` -> `{ on }`: whether the slideshow takes camera turns (PROTOCOL.md, "Camera turn"). */
function validateCameras(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  for (const field of Object.keys(body)) {
    if (field !== 'on') return fail(`unknown camera setting "${String(field).slice(0, 40)}"`);
  }
  if (typeof body.on !== 'boolean') return fail('on must be true or false');
  return { on: body.on };
}

/** The `setCameras` message that begins (true) or ends (false) a camera turn. */
function setCameras(on) {
  return { type: 'setCameras', on: on === true };
}

const CHIMES_DEFAULT = { on: false, volume: 0.6 };

/** `{on?, volume?}` -> a `setChimes` message (PROTOCOL.md, "Chimes (v5)"). */
function validateChimes(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  for (const field of Object.keys(body)) {
    if (field !== 'on' && field !== 'volume') return fail(`unknown chime setting "${String(field).slice(0, 40)}"`);
  }
  if (body.on !== undefined && typeof body.on !== 'boolean') return fail('on must be true or false');
  if (body.volume !== undefined && (!isNumber(body.volume) || body.volume < 0 || body.volume > 1)) {
    return fail('volume must be a number from 0 to 1');
  }
  if (body.on === undefined && body.volume === undefined) return fail('nothing to change');
  return { message: setChimes(body) };
}

/** The `setChimes` message itself: only the fields given, `volume` clamped 0–1. */
function setChimes({ on, volume } = {}) {
  const message = { type: 'setChimes' };
  if (typeof on === 'boolean') message.on = on;
  if (isNumber(volume)) message.volume = Math.min(1, Math.max(0, volume));
  return message;
}

/** An empty body (or `{}`) -> a `chimeNow` message. */
function validateChimeNow(body) {
  if (body === undefined) return { message: chimeNow() };
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const extra = Object.keys(body)[0];
  if (extra !== undefined) return fail(`unexpected field "${String(extra).slice(0, 40)}"`);
  return { message: chimeNow() };
}

/** The `chimeNow` message itself. */
function chimeNow() {
  return { type: 'chimeNow' };
}

/** `{id, on}` -> a `setDevice` message muting or unmuting one device's chimes (PROTOCOL.md, "Muting one device"). */
function validateDeviceChimes(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  for (const field of Object.keys(body)) {
    if (field !== 'id' && field !== 'on') return fail(`unknown device chime setting "${String(field).slice(0, 40)}"`);
  }
  if (typeof body.id !== 'string' || body.id.length < 1 || body.id.length > 64) return fail('id must be text of 1 to 64 characters');
  if (typeof body.on !== 'boolean') return fail('on must be true or false');
  return { message: setDeviceChimes(body.id, body.on) };
}

/** The `setDevice` message carrying only `chimes`. */
function setDeviceChimes(id, on) {
  return { type: 'setDevice', id: String(id), chimes: on === true };
}

/** The chime settings (`state.chimes`; missing -> off at 0.6, volume clamped 0–1). */
function readChimes(msg) {
  const c = msg && msg.chimes;
  if (!c || typeof c !== 'object' || Array.isArray(c)) return { ...CHIMES_DEFAULT };
  return {
    on: c.on === true,
    volume: isNumber(c.volume) ? Math.min(1, Math.max(0, c.volume)) : CHIMES_DEFAULT.volume,
  };
}

/**
 * What a `state` message says about the wall-wide settings. `effects` and
 * `view` are null when the host does not report them (an older app).
 */
function readWallState(msg) {
  const out = { brightness: null, effects: null, view: null };
  if (isNumber(msg.brightness)) out.brightness = Math.min(1, Math.max(0, msg.brightness));
  const e = msg.effects;
  if (e && typeof e === 'object' && !Array.isArray(e)) {
    out.effects = {
      drift: typeof e.drift === 'boolean' ? e.drift : true,
      transition: TRANSITIONS.includes(e.transition) ? e.transition : 'fade',
      overlay: OVERLAYS.includes(e.overlay) ? e.overlay : 'none',
      ball: typeof e.ball === 'boolean' ? e.ball : false,
      clock: typeof e.clock === 'boolean' ? e.clock : false,
      window: typeof e.window === 'boolean' ? e.window : false,
    };
  }
  const v = msg.view;
  if (v && typeof v === 'object' && !Array.isArray(v)) {
    out.view = {
      zoom: isNumber(v.zoom) ? v.zoom : 1,
      cx: isNumber(v.cx) ? v.cx : 0.5,
      cy: isNumber(v.cy) ? v.cy : 0.5,
    };
  }
  return out;
}

/** `{enabled?, volume?}` -> a `setAudio` message (PROTOCOL.md, "Audio controls"). */
function validateAudio(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const message = { type: 'setAudio' };
  for (const [field, value] of Object.entries(body)) {
    if (field === 'enabled') {
      if (typeof value !== 'boolean') return fail('enabled must be true or false');
      message.enabled = value;
    } else if (field === 'volume') {
      if (!isNumber(value) || value < 0 || value > 1) return fail('volume must be a number from 0 to 1');
      message.volume = value;
    } else {
      return fail(`unknown audio setting "${String(field).slice(0, 40)}"`);
    }
  }
  if (Object.keys(message).length === 1) return fail('nothing to change');
  return { message };
}

const SCREEN = { minSide: 64, maxSide: 32768, minFps: 5, maxFps: 60, maxDisplays: 16 };
const isInt = (v) => Number.isInteger(v);

/**
 * A region picked on a screenshot, as fractions of it (0-1), -> pixels of the
 * display it shows. Clamped into the display, at least 64 x 64.
 */
function regionToDisplay(region, display) {
  const dw = display.w;
  const dh = display.h;
  const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
  let w = clamp(Math.round(region.w * dw), Math.min(SCREEN.minSide, dw), dw);
  let h = clamp(Math.round(region.h * dh), Math.min(SCREEN.minSide, dh), dh);
  const x = clamp(Math.round(region.x * dw), 0, dw - w);
  const y = clamp(Math.round(region.y * dh), 0, dh - h);
  return { x, y, w, h };
}

/**
 * `{active?, display?, fps?, x?, y?, w?, h?, region?}` -> a `setScreen`
 * message. `region` is `{x, y, w, h}` in fractions of the display and is
 * converted to its pixels, which needs `displays` (from the host's state).
 */
function validateScreen(body, displays = null) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const message = { type: 'setScreen' };
  const allowed = ['active', 'display', 'fps', 'x', 'y', 'w', 'h', 'region'];
  for (const field of Object.keys(body)) {
    if (!allowed.includes(field)) return fail(`unknown screen setting "${String(field).slice(0, 40)}"`);
  }
  if (body.active !== undefined) {
    if (typeof body.active !== 'boolean') return fail('active must be true or false');
    message.active = body.active;
  }
  if (body.display !== undefined) {
    if (!isInt(body.display) || body.display < 0 || body.display >= SCREEN.maxDisplays) return fail('display must be a screen number');
    if (displays && !displays.some((d) => d.index === body.display)) return fail('there is no such display');
    message.display = body.display;
  }
  if (body.fps !== undefined) {
    if (!isInt(body.fps) || body.fps < SCREEN.minFps || body.fps > SCREEN.maxFps) {
      return fail(`fps must be a whole number from ${SCREEN.minFps} to ${SCREEN.maxFps}`);
    }
    message.fps = body.fps;
  }
  if (body.region !== undefined) {
    const r = body.region;
    if (['x', 'y', 'w', 'h'].some((k) => body[k] !== undefined)) return fail('give either region or x, y, w, h');
    if (!r || typeof r !== 'object' || Array.isArray(r)) return fail('region must be an object');
    for (const k of ['x', 'y', 'w', 'h']) {
      if (!isNumber(r[k]) || r[k] < 0 || r[k] > 1) return fail(`region.${k} must be a number from 0 to 1`);
    }
    if (r.w <= 0 || r.h <= 0) return fail('the region is empty');
    if (body.display === undefined) return fail('region needs the display it was picked on');
    const display = displays && displays.find((d) => d.index === body.display);
    if (!display) return fail('the size of that display is not known');
    Object.assign(message, regionToDisplay(r, display));
  } else {
    for (const k of ['x', 'y']) {
      if (body[k] === undefined) continue;
      if (!isInt(body[k]) || body[k] < 0 || body[k] > SCREEN.maxSide) return fail(`${k} must be a whole number of pixels`);
      message[k] = body[k];
    }
    for (const k of ['w', 'h']) {
      if (body[k] === undefined) continue;
      if (!isInt(body[k]) || body[k] < SCREEN.minSide || body[k] > SCREEN.maxSide) return fail(`${k} must be at least ${SCREEN.minSide} pixels`);
      message[k] = body[k];
    }
  }
  if (Object.keys(message).length === 1) return fail('nothing to change');
  return { message };
}

/** The screen-sharing part of a `state`: `{ screen, displays }`, each null when the host has none. */
function readScreenState(msg) {
  const out = { screen: null, displays: null };
  if (Array.isArray(msg.displays)) {
    out.displays = msg.displays
      .filter((d) => d && typeof d === 'object' && isInt(d.index) && d.index >= 0 && d.w > 0 && d.h > 0)
      .slice(0, SCREEN.maxDisplays)
      .map((d) => ({ index: d.index, w: Math.round(d.w), h: Math.round(d.h), name: typeof d.name === 'string' ? d.name.slice(0, 80) : `Screen ${d.index}` }));
  }
  const s = msg.screen;
  if (s && typeof s === 'object' && !Array.isArray(s)) {
    const n = (v, fallback) => (isNumber(v) ? Math.round(v) : fallback);
    out.screen = { active: s.active === true, display: n(s.display, 0), x: n(s.x, 0), y: n(s.y, 0), w: n(s.w, 1280), h: n(s.h, 720), fps: n(s.fps, 30) };
  }
  return out;
}

const INFO = { minEvery: 60, maxEvery: 86400, minPage: 5, maxPage: 300, minZoom: 3, maxZoom: 18, maxKey: 128 };
const INFO_FETCH = ['off', 'waiting', 'ok', 'failed'];
const INFO_KEY = /^[A-Za-z0-9_-]*$/;

/**
 * `{on?, everySec?, pageSec?, mapEverySec?, lat?, lon?, zoom?, key?}` -> a `setInfo` message
 * (PROTOCOL.md, "Info pages (v7, desktop host)"). The Google Maps API key is
 * only passed on to the host: no error message ever repeats it.
 */
function validateInfo(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const message = { type: 'setInfo' };
  const allowed = ['on', 'everySec', 'pageSec', 'mapEverySec', 'lat', 'lon', 'zoom', 'key'];
  for (const field of Object.keys(body)) {
    if (!allowed.includes(field)) return fail(`unknown info setting "${String(field).slice(0, 40)}"`);
  }
  if (body.on !== undefined) {
    if (typeof body.on !== 'boolean') return fail('on must be true or false');
    message.on = body.on;
  }
  const whole = [
    ['everySec', INFO.minEvery, INFO.maxEvery, 'seconds'],
    ['pageSec', INFO.minPage, INFO.maxPage, 'seconds'],
    ['mapEverySec', INFO.minEvery, INFO.maxEvery, 'seconds'],
    ['zoom', INFO.minZoom, INFO.maxZoom, ''],
  ];
  for (const [k, lo, hi, unit] of whole) {
    if (body[k] === undefined) continue;
    if (!isInt(body[k]) || body[k] < lo || body[k] > hi) return fail(`${k} must be a whole number${unit ? ' of ' + unit : ''} from ${lo} to ${hi}`);
    message[k] = body[k];
  }
  for (const [k, limit] of [['lat', 90], ['lon', 180]]) {
    if (body[k] === undefined) continue;
    if (body[k] !== null && (!isNumber(body[k]) || body[k] < -limit || body[k] > limit)) return fail(`${k} must be a number from -${limit} to ${limit}, or null`);
    message[k] = body[k];
  }
  if (body.key !== undefined) {
    if (typeof body.key !== 'string' || body.key.length > INFO.maxKey || !INFO_KEY.test(body.key)) {
      return fail('That does not look like a Google Maps API key');
    }
    message.key = body.key;
  }
  if (Object.keys(message).length === 1) return fail('nothing to change');
  return { message };
}

const INFO_PAGES = ['clock', 'weather', 'traffic'];

/** `{page}` -> a `showInfo` message: show that info page now. */
function validateInfoShow(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  if (typeof body.page !== 'string' || !INFO_PAGES.includes(body.page)) return fail(`page must be one of: ${INFO_PAGES.join(', ')}`);
  return { message: { type: 'showInfo', page: body.page } };
}

/** The `info` part of a `state` (the info pages), tidied; null when the host has none. Never carries the key. */
function readInfoState(msg) {
  const i = msg && msg.info;
  if (!i || typeof i !== 'object' || Array.isArray(i)) return null;
  const clamp = (v, lo, hi, fallback) => (isNumber(v) ? Math.min(hi, Math.max(lo, Math.round(v))) : fallback);
  const coord = (v, limit) => (isNumber(v) && v >= -limit && v <= limit ? v : null);
  const fetched = (v) => (INFO_FETCH.includes(v) ? v : 'off');
  return {
    on: i.on === true,
    everySec: clamp(i.everySec, INFO.minEvery, INFO.maxEvery, 300),
    pageSec: clamp(i.pageSec, INFO.minPage, INFO.maxPage, 20),
    mapEverySec: clamp(i.mapEverySec, INFO.minEvery, INFO.maxEvery, 1200),
    lat: coord(i.lat, 90),
    lon: coord(i.lon, 180),
    zoom: clamp(i.zoom, INFO.minZoom, INFO.maxZoom, 12),
    hasKey: i.hasKey === true,
    weather: fetched(i.weather),
    traffic: fetched(i.traffic),
  };
}

/** Width / height of the wall's bounding box (PROTOCOL.md, Geometry), or null without devices. */
function wallAspect(devices) {
  if (!Array.isArray(devices)) return null;
  let left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
  for (const d of devices) {
    if (!d || typeof d !== 'object') continue;
    const scale = isNumber(d.scale) ? d.scale : 1;
    const bx = isNumber(d.bezelX) ? d.bezelX : 0;
    const by = isNumber(d.bezelY) ? d.bezelY : 0;
    if (![d.x, d.y, d.widthMm, d.heightMm].every(isNumber)) continue;
    left = Math.min(left, d.x - bx);
    top = Math.min(top, d.y - by);
    right = Math.max(right, d.x + d.widthMm * scale + bx);
    bottom = Math.max(bottom, d.y + d.heightMm * scale + by);
  }
  const w = right - left;
  const h = bottom - top;
  return w > 0 && h > 0 ? w / h : null;
}

const THERMAL = ['nominal', 'fair', 'serious', 'critical'];

/** The devices of a `state`, with their stats (PROTOCOL.md, "Device stats") tidied for the page. */
const IPV4 = /^\d{1,3}(\.\d{1,3}){3}$/;
const MAC = /^[0-9a-f]{2}(:[0-9a-f]{2}){5}$/i;

function readDevices(msg) {
  if (!Array.isArray(msg.devices)) return [];
  const num = (v) => (isNumber(v) ? v : null);
  const out = [];
  for (const d of msg.devices.slice(0, 64)) {
    if (!d || typeof d !== 'object' || typeof d.id !== 'string') continue;
    const s = d.stats && typeof d.stats === 'object' ? d.stats : null;
    // The host's stream numbers, next to the stats or inside them.
    const st = [d.stream, s && s.stream].find((v) => v && typeof v === 'object') || null;
    out.push({
      id: d.id.slice(0, 64),
      name: typeof d.name === 'string' ? d.name.slice(0, 80) : '',
      platform: typeof d.platform === 'string' ? d.platform.slice(0, 20) : '',
      order: num(d.order),
      online: d.online === true,
      // Where the host last saw the device, for reserving its address in the router.
      ip: typeof d.ip === 'string' && IPV4.test(d.ip) ? d.ip : null,
      mac: typeof d.mac === 'string' && MAC.test(d.mac) ? d.mac.toLowerCase() : null,
      chimes: d.chimes !== false, // missing or not a boolean -> true (PROTOCOL.md, "Muting one device")
      stats: s && {
        battery: isNumber(s.battery) ? Math.min(1, Math.max(0, s.battery)) : null,
        charging: typeof s.charging === 'boolean' ? s.charging : null,
        tempC: num(s.tempC),
        thermal: THERMAL.includes(s.thermal) ? s.thermal : null,
        fps: num(s.fps),
        mode: s.mode === 'STREAM' || s.mode === 'LOCAL' ? s.mode : null,
        uptimeS: num(s.uptimeS),
        at: num(s.at),
      },
      stream: st && { level: num(st.level), fps: num(st.fps), shown: num(st.shown), late: num(st.late), dropped: num(st.dropped) },
    });
  }
  return out;
}

const MAX_SEEK_MS = 24 * 60 * 60 * 1000;

/** `{positionMs}` -> a `seekVideo` message (the host clamps to the video's length). */
function validateSeek(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return fail('expected an object');
  const { positionMs } = body;
  if (!isNumber(positionMs) || positionMs < 0 || positionMs > MAX_SEEK_MS) return fail('positionMs must be a number of milliseconds, 0 or more');
  return { message: { type: 'seekVideo', positionMs: Math.round(positionMs) } };
}

/** The `audio` part of a `state` message; null when the host has none (a phone host). */
function readAudioState(msg) {
  const a = msg.audio;
  if (!a || typeof a !== 'object' || Array.isArray(a)) return null;
  return {
    enabled: typeof a.enabled === 'boolean' ? a.enabled : true,
    volume: isNumber(a.volume) ? Math.min(1, Math.max(0, a.volume)) : 1,
  };
}

module.exports = {
  BRIGHTNESS,
  OVERLAYS,
  TRANSITIONS,
  ZOOM,
  readAudioState,
  readChimes,
  readDevices,
  readInfoState,
  readScreenState,
  regionToDisplay,
  validateInfo,
  validateInfoShow,
  INFO_PAGES,
  validateScreen,
  wallAspect,
  readWallState,
  validateAudio,
  validateSeek,
  setCameras,
  setChimes,
  setDeviceChimes,
  chimeNow,
  validateBrightness,
  validateCameras,
  validateChimeNow,
  validateChimes,
  validateDeviceChimes,
  validateEffects,
  validateView,
};
