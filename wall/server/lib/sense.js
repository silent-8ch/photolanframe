// Camera sensing (PROTOCOL.md, "Camera sensing" and "Tilt and calibration"):
// tidying of `sense` messages and of the host's `tilt` / `calibration`, where
// each camera sits on the wall, the rays toward the faces it sees (corrected
// by the calibration), and where the person is. Pure functions, no I/O.
//
// Used by the server (CommonJS) and served as is to the page at /sense.js,
// where it sets `window.PhotoWallSense`.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.PhotoWallSense = factory();
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const STATUSES = ['ok', 'noPermission', 'noCamera', 'error', 'off'];
  const MAX_FACES = 8;
  const STALE_MS = 2000; // a camera that has not reported for this long is stale
  const FACE_HALF_WIDTH_MM = 75; // a face is about 150 mm wide
  const DEG = Math.PI / 180;
  const GRAVITY = { min: 2, max: 20 }; // m/s², the length a usable gravity vector has
  const CALIBRATION = { a: [0.5, 2], b: [-0.5, 0.5], dy: [-20, 20], faceScale: [0.5, 2], maxCameras: 64 };

  const isNumber = (v) => typeof v === 'number' && Number.isFinite(v);
  const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
  const num = (v, fallback) => (isNumber(v) ? v : fallback);

  /** A face of a `sense` message, tidied; null if it has no usable box. */
  function tidyFace(f, hfov, vfov) {
    if (!f || typeof f !== 'object') return null;
    if (![f.x, f.y, f.w, f.h].every(isNumber)) return null;
    const x = clamp(f.x, 0, 1);
    const y = clamp(f.y, 0, 1);
    const w = clamp(f.w, 0, 1);
    const h = clamp(f.h, 0, 1);
    // The angles the frame worked out; from the box when it left them out.
    const fromBox = (centre, fov) => (fov === null ? null : Math.atan((centre - 0.5) * 2 * Math.tan((fov / 2) * DEG)) / DEG);
    const ax = isNumber(f.ax) ? clamp(f.ax, -90, 90) : fromBox(x + w / 2, hfov);
    const ay = isNumber(f.ay) ? clamp(f.ay, -90, 90) : fromBox(y + h / 2, vfov);
    const aw = isNumber(f.aw) ? clamp(f.aw, 0, 180) : hfov === null ? null : (2 * Math.atan(w * Math.tan((hfov / 2) * DEG))) / DEG;
    const head = (v) => (isNumber(v) ? clamp(v, -180, 180) : null);
    return { x, y, w, h, ax, ay, aw, yaw: head(f.yaw), roll: head(f.roll) };
  }

  /**
   * A `sense` message as the host forwards it, tidied for the page; null if
   * it names no device.
   */
  function tidySense(msg) {
    if (!msg || typeof msg !== 'object' || typeof msg.id !== 'string' || !msg.id) return null;
    const status = STATUSES.includes(msg.status) ? msg.status : 'error';
    const fov = (v) => (status === 'ok' && isNumber(v) && v >= 1 && v <= 179 ? v : null);
    const hfov = fov(msg.hfov);
    const vfov = fov(msg.vfov);
    const faces = [];
    if (status === 'ok' && Array.isArray(msg.faces)) {
      for (const f of msg.faces.slice(0, MAX_FACES)) {
        const face = tidyFace(f, hfov, vfov);
        if (face) faces.push(face);
      }
    }
    return { id: msg.id.slice(0, 64), at: isNumber(msg.at) ? msg.at : null, status, hfov, vfov, faces, gravity: tidyGravity(msg.gravity) };
  }

  /** `[gx, gy, gz]` in m/s² with a length of 2-20, else null. */
  function tidyGravity(g) {
    if (!Array.isArray(g) || g.length !== 3 || !g.every(isNumber)) return null;
    const n = Math.hypot(g[0], g[1], g[2]);
    return n >= GRAVITY.min && n <= GRAVITY.max ? [g[0], g[1], g[2]] : null;
  }

  /**
   * The host's `tilt` (`{ down: [x, y, z], deg }`), tidied: `down` a unit
   * vector in the wall's frame, `deg` how far it leans back (worked out from
   * `down` when missing). Null when unusable.
   */
  function tidyTilt(t) {
    if (!t || typeof t !== 'object' || !Array.isArray(t.down) || t.down.length !== 3 || !t.down.every(isNumber)) return null;
    const n = Math.hypot(t.down[0], t.down[1], t.down[2]);
    if (!(n > 1e-6)) return null;
    const down = t.down.map((v) => v / n);
    const deg = isNumber(t.deg) ? clamp(t.deg, -180, 180) : Math.atan2(-down[2], down[1]) / DEG;
    return { down, deg };
  }

  /**
   * The host's `calibration`, tidied and clamped as the protocol says; null
   * when there is none. `cameras`: device id -> { a, b, dy }.
   */
  function tidyCalibration(c) {
    if (!c || typeof c !== 'object' || Array.isArray(c)) return null;
    const range = (v, [lo, hi], fallback) => (isNumber(v) ? clamp(v, lo, hi) : fallback);
    const cameras = {};
    if (c.cameras && typeof c.cameras === 'object' && !Array.isArray(c.cameras)) {
      for (const [id, k] of Object.entries(c.cameras).slice(0, CALIBRATION.maxCameras)) {
        if (!id || !k || typeof k !== 'object') continue;
        cameras[id.slice(0, 64)] = { a: range(k.a, CALIBRATION.a, 1), b: range(k.b, CALIBRATION.b, 0), dy: range(k.dy, CALIBRATION.dy, 0) };
      }
    }
    return { faceScale: range(c.faceScale, CALIBRATION.faceScale, 1), cameras, at: isNumber(c.at) ? c.at : null };
  }

  /**
   * A face as the calibration corrects it for camera `id`:
   * tan(ax') = a tan(ax) + b, ay' = ay + dy. The same face without one.
   */
  function calibrateFace(face, calibration, id) {
    const k = calibration && calibration.cameras && Object.hasOwn(calibration.cameras, id) ? calibration.cameras[id] : null;
    if (!face || !k) return face;
    const out = { ...face };
    if (isNumber(face.ax) && Math.abs(face.ax) < 90) out.ax = Math.atan(k.a * Math.tan(face.ax * DEG) + k.b) / DEG;
    if (isNumber(face.ay)) out.ay = clamp(face.ay + k.dy, -90, 90);
    return out;
  }

  /** The calibration's faceScale (1 without one). */
  function faceScaleOf(calibration) {
    return calibration && isNumber(calibration.faceScale) && calibration.faceScale > 0 ? calibration.faceScale : 1;
  }

  /** Where each device is on the wall, from a `state` message's devices. */
  function readGeometry(devices) {
    if (!Array.isArray(devices)) return [];
    const out = [];
    for (const d of devices.slice(0, 64)) {
      if (!d || typeof d !== 'object' || typeof d.id !== 'string' || !d.id) continue;
      if (![d.x, d.y, d.widthMm, d.heightMm].every(isNumber) || d.widthMm <= 0 || d.heightMm <= 0) continue;
      const scale = isNumber(d.scale) && d.scale > 0 ? d.scale : 1;
      out.push({
        id: d.id.slice(0, 64),
        name: typeof d.name === 'string' ? d.name.slice(0, 80) : '',
        order: isNumber(d.order) ? d.order : null,
        online: d.online === true,
        x: d.x,
        y: d.y,
        widthMm: d.widthMm,
        heightMm: d.heightMm,
        scale,
        bezelX: isNumber(d.bezelX) && d.bezelX >= 0 ? d.bezelX : 0,
        bezelY: isNumber(d.bezelY) && d.bezelY >= 0 ? d.bezelY : 0,
        rotation: normalRotation(d.rotation),
      });
    }
    return out;
  }

  /** 0, 90, 180 or 270: the nearest quarter turn. */
  function normalRotation(r) {
    if (!isNumber(r)) return 0;
    return ((Math.round(r / 90) % 4) + 4) % 4 * 90;
  }

  /** The screen rect in world mm (PROTOCOL.md, Geometry). */
  function screenRect(d) {
    return { x: d.x, y: d.y, w: d.widthMm * num(d.scale, 1), h: d.heightMm * num(d.scale, 1) };
  }

  /** The device's outer rect (screen plus bezels) in world mm. */
  function outerRect(d) {
    const s = screenRect(d);
    const bx = num(d.bezelX, 0);
    const by = num(d.bezelY, 0);
    return { x: s.x - bx, y: s.y - by, w: s.w + 2 * bx, h: s.h + 2 * by };
  }

  /** Union of the outer rects, with its centre; null without devices. */
  function wallBounds(devices) {
    let left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
    for (const d of devices || []) {
      const o = outerRect(d);
      left = Math.min(left, o.x);
      top = Math.min(top, o.y);
      right = Math.max(right, o.x + o.w);
      bottom = Math.max(bottom, o.y + o.h);
    }
    if (!(right > left && bottom > top)) return null;
    return { x: left, y: top, w: right - left, h: bottom - top, cx: (left + right) / 2, cy: (top + bottom) / 2 };
  }

  /** The camera of a device: mid-bezel along its natural top edge, world mm. */
  function cameraPoint(d) {
    const s = screenRect(d);
    const bx = num(d.bezelX, 0);
    const by = num(d.bezelY, 0);
    switch (normalRotation(d.rotation)) {
      case 90: return { x: s.x + s.w + bx / 2, y: s.y + s.h / 2 };
      case 180: return { x: s.x + s.w / 2, y: s.y + s.h + by / 2 };
      case 270: return { x: s.x - bx / 2, y: s.y + s.h / 2 };
      default: return { x: s.x + s.w / 2, y: s.y - by / 2 };
    }
  }

  function normalize(v) {
    const n = Math.hypot(v.x, v.y, v.z);
    return n > 0 ? { x: v.x / n, y: v.y / n, z: v.z / n } : null;
  }

  /** Unit direction toward a face: (tan ax, tan ay, 1) in world x, y (down), z (into the room). */
  function rayDirection(face) {
    if (!face || !isNumber(face.ax) || !isNumber(face.ay) || Math.abs(face.ax) >= 89 || Math.abs(face.ay) >= 89) return null;
    return normalize({ x: Math.tan(face.ax * DEG), y: Math.tan(face.ay * DEG), z: 1 });
  }

  /** The ray from a device's camera toward a face: `{ origin, dir }` (dir unit), or null. */
  function faceRay(device, face) {
    const dir = rayDirection(face);
    if (!dir) return null;
    const c = cameraPoint(device);
    return { origin: { x: c.x, y: c.y, z: 0 }, dir };
  }

  /** How far along its ray a face of angular width `aw` degrees is (a 150 mm face, times `faceScale`). */
  function singleRayDistance(aw, faceScale = 1) {
    if (!isNumber(aw) || aw <= 0 || aw >= 180) return null;
    return (FACE_HALF_WIDTH_MM / Math.tan((aw / 2) * DEG)) * faceScale;
  }

  function along(ray, t) {
    return { x: ray.origin.x + ray.dir.x * t, y: ray.origin.y + ray.dir.y * t, z: ray.origin.z + ray.dir.z * t };
  }

  /** Solves a 3x3 system (Cramer); null when (nearly) singular. */
  function solve3(m, b) {
    const det = (a) =>
      a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) -
      a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) +
      a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0]);
    const d = det(m);
    const scale = Math.max(1e-12, ...m.flat().map(Math.abs)) ** 3;
    if (!isNumber(d) || Math.abs(d) < 1e-9 * scale) return null;
    const out = [];
    for (let c = 0; c < 3; c++) {
      const mc = m.map((row, r) => row.map((v, k) => (k === c ? b[r] : v)));
      out.push(det(mc) / d);
    }
    return { x: out[0], y: out[1], z: out[2] };
  }

  /**
   * The point closest to all rays (least squares on the distance to each
   * line): sum(I - d d^T) p = sum(I - d d^T) o. Null when the rays are
   * (nearly) parallel.
   */
  function closestPoint(rays) {
    if (!rays || rays.length < 2) return null;
    const m = [[0, 0, 0], [0, 0, 0], [0, 0, 0]];
    const b = [0, 0, 0];
    for (const r of rays) {
      const d = [r.dir.x, r.dir.y, r.dir.z];
      const o = [r.origin.x, r.origin.y, r.origin.z];
      for (let i = 0; i < 3; i++) {
        for (let j = 0; j < 3; j++) {
          const p = (i === j ? 1 : 0) - d[i] * d[j];
          m[i][j] += p;
          b[i] += p * o[j];
        }
      }
    }
    return solve3(m, b);
  }

  function isStale(sense, receivedAt, now, staleMs = STALE_MS) {
    return !sense || !isNumber(receivedAt) || now - receivedAt > staleMs;
  }

  /** The largest face of a sense report (by box area), or null. */
  function largestFace(sense) {
    let best = null;
    for (const f of (sense && sense.faces) || []) if (!best || f.w * f.h > best.w * best.h) best = f;
    return best;
  }

  /**
   * Where the person is, from the latest report per camera.
   * `devices`: from readGeometry. `reports`: Map or object id -> { sense, receivedAt }.
   * `calibration`: from tidyCalibration, or null.
   * Returns `{ point, cameras, rays }` (point in world mm, z out of the wall;
   * each ray's `face` is the calibrated one) or null when no camera that is
   * fresh and ok sees a face.
   */
  function locatePerson(devices, reports, now, staleMs = STALE_MS, calibration = null) {
    const get = (id) => (reports instanceof Map ? reports.get(id) : reports && reports[id]);
    const rays = [];
    for (const d of devices || []) {
      const r = get(d.id);
      if (!r || r.sense.status !== 'ok' || isStale(r.sense, r.receivedAt, now, staleMs)) continue;
      const face = calibrateFace(largestFace(r.sense), calibration, d.id);
      const ray = face && faceRay(d, face);
      if (ray) rays.push({ id: d.id, face, ...ray });
    }
    if (!rays.length) return null;
    let point = null;
    if (rays.length >= 2) {
      point = closestPoint(rays);
      // Rays that meet behind the wall (or not at all) say nothing useful.
      if (point && !(point.z > 0)) point = null;
    }
    if (!point) {
      // Each ray's own distance estimate from the face's size, averaged.
      const guesses = rays.map((r) => {
        const t = singleRayDistance(r.face.aw, faceScaleOf(calibration));
        return t === null ? null : along(r, t);
      }).filter(Boolean);
      if (!guesses.length) return null;
      point = {
        x: guesses.reduce((s, p) => s + p.x, 0) / guesses.length,
        y: guesses.reduce((s, p) => s + p.y, 0) / guesses.length,
        z: guesses.reduce((s, p) => s + p.z, 0) / guesses.length,
      };
    }
    return { point, cameras: rays.length, rays };
  }

  /** Distance from the wall (mm) and horizontal angle (degrees, + to the right) from the wall's centre. */
  function readouts(point, bounds) {
    if (!point || !bounds) return null;
    return { distanceMm: point.z, angleDeg: Math.atan2(point.x - bounds.cx, point.z) / DEG };
  }

  /** Exponential easing toward `target` over `dtMs` with time constant `tauMs`. */
  function ease(current, target, dtMs, tauMs) {
    if (!current) return { ...target };
    const k = 1 - Math.exp(-Math.max(0, dtMs) / Math.max(1, tauMs));
    return {
      x: current.x + (target.x - current.x) * k,
      y: current.y + (target.y - current.y) * k,
      z: current.z + (target.z - current.z) * k,
    };
  }

  return {
    CALIBRATION,
    FACE_HALF_WIDTH_MM,
    MAX_FACES,
    STALE_MS,
    STATUSES,
    calibrateFace,
    cameraPoint,
    closestPoint,
    ease,
    faceRay,
    faceScaleOf,
    isStale,
    largestFace,
    locatePerson,
    normalRotation,
    outerRect,
    rayDirection,
    readGeometry,
    readouts,
    screenRect,
    singleRayDistance,
    tidyCalibration,
    tidyGravity,
    tidySense,
    tidyTilt,
    wallBounds,
  };
});
