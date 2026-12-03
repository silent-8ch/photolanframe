'use strict';

// Tilt and camera calibration (PROTOCOL.md, "Tilt and calibration"): the
// maths shared with the page, the hub, and POST /api/calibrate.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { createApp } = require('../lib/app');
const S = require('../lib/sense');
const { SenseHub } = require('../lib/sensehub');
const { readCalibrationReply, validateCalibrate } = require('../lib/wall');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

const DEG = Math.PI / 180;
const near = (a, b, eps = 1e-6, what = '') => assert.ok(Math.abs(a - b) <= eps, `${what} ${a} != ${b}`);
const nearPoint = (p, q, eps = 1e-6) => {
  near(p.x, q.x, eps, 'x');
  near(p.y, q.y, eps, 'y');
  near(p.z, q.z, eps, 'z');
};
const dev = (extra = {}) => ({ id: 'a', x: 0, y: 0, widthMm: 60, heightMm: 120, scale: 1, bezelX: 5, bezelY: 10, rotation: 0, ...extra });
const report = (faces, receivedAt = 1000) => ({ sense: { id: 'x', at: null, status: 'ok', hfov: 60, vfov: 45, faces }, receivedAt });

/**
 * The face a miscalibrated camera of `d` reports for a head at P: the inverse
 * of the corrections `k` = { a, b, dy } and a face `faceScale` times as wide as assumed.
 */
function skewedFace(d, P, k = { a: 1, b: 0, dy: 0 }, faceScale = 1) {
  const c = S.cameraPoint(d);
  const tanTx = (P.x - c.x) / P.z;
  const ax = Math.atan((tanTx - k.b) / k.a) / DEG;
  const ay = Math.atan((P.y - c.y) / P.z) / DEG - k.dy;
  const dist = Math.hypot(P.x - c.x, P.y - c.y, P.z);
  const aw = (2 * Math.atan((75 * faceScale) / dist)) / DEG;
  return { x: 0.4, y: 0.4, w: 0.1, h: 0.1, ax, ay, aw, yaw: null, roll: null };
}

// ---------------------------------------------------------------- tidying

test('tidyGravity: three finite numbers with a length of 2-20', () => {
  assert.deepEqual(S.tidyGravity([0, 9.8, 0]), [0, 9.8, 0]);
  assert.deepEqual(S.tidyGravity([0, 9.8 * Math.cos(0.2), -9.8 * Math.sin(0.2)]), [0, 9.8 * Math.cos(0.2), -9.8 * Math.sin(0.2)]);
  assert.deepEqual(S.tidyGravity([2, 0, 0]), [2, 0, 0]);
  assert.deepEqual(S.tidyGravity([0, 0, -20]), [0, 0, -20]);
  for (const bad of [null, undefined, [0, 1, 0], [0, 25, 0], [0, 9.8], [0, 9.8, 0, 0], [0, NaN, 0], ['0', 9.8, 0], { x: 0, y: 9.8, z: 0 }, 'down']) {
    assert.equal(S.tidyGravity(bad), null, JSON.stringify(bad));
  }
  assert.deepEqual(S.tidySense({ id: 'a', status: 'noCamera', gravity: [0, 9.8, 0] }).gravity, [0, 9.8, 0], 'kept whatever the camera does');
  assert.equal(S.tidySense({ id: 'a', status: 'ok', gravity: [0, 1, 0] }).gravity, null);
});

test('tidyTilt: a unit down vector and the lean in degrees', () => {
  const t = S.tidyTilt({ down: [0, 2 * Math.cos(12 * DEG), -2 * Math.sin(12 * DEG)], deg: 12.3 });
  near(Math.hypot(...t.down), 1);
  near(t.down[1], Math.cos(12 * DEG));
  assert.equal(t.deg, 12.3);
  // deg worked out from down when it is missing: atan2(-down.z, down.y).
  near(S.tidyTilt({ down: [0, Math.cos(20 * DEG), -Math.sin(20 * DEG)] }).deg, 20);
  near(S.tidyTilt({ down: [0, 1, 0.1] }).deg, Math.atan2(-0.1, 1) / DEG);
  assert.equal(S.tidyTilt({ down: [0, 1, 0], deg: 500 }).deg, 180);
  for (const bad of [null, {}, { deg: 5 }, { down: [0, 0, 0] }, { down: [0, 1] }, { down: [0, 'x', 0] }, { down: 'up' }, 7]) {
    assert.equal(S.tidyTilt(bad), null, JSON.stringify(bad));
  }
});

test('tidyCalibration: clamps as the protocol says, fills in defaults', () => {
  assert.equal(S.tidyCalibration(null), null);
  assert.equal(S.tidyCalibration(undefined), null);
  assert.equal(S.tidyCalibration([]), null);
  assert.deepEqual(S.tidyCalibration({ faceScale: 1.06, cameras: { p1: { a: 0.97, b: 0.012, dy: -1.8 } }, at: 1796155079788 }), {
    faceScale: 1.06, cameras: { p1: { a: 0.97, b: 0.012, dy: -1.8 } }, at: 1796155079788,
  });
  assert.deepEqual(S.tidyCalibration({ faceScale: 9, cameras: { p1: { a: 0.1, b: 3, dy: -50 }, p2: { a: 5, b: -3, dy: 50 }, p3: {}, p4: null, p5: 'x' } }), {
    faceScale: 2,
    cameras: { p1: { a: 0.5, b: 0.5, dy: -20 }, p2: { a: 2, b: -0.5, dy: 20 }, p3: { a: 1, b: 0, dy: 0 } },
    at: null,
  });
  assert.deepEqual(S.tidyCalibration({ faceScale: 0.1, cameras: 'all' }), { faceScale: 0.5, cameras: {}, at: null });
  assert.equal(S.tidyCalibration({}).faceScale, 1);
  const many = Object.fromEntries(Array.from({ length: 100 }, (_, i) => ['d' + i, { a: 1, b: 0, dy: 0 }]));
  assert.equal(Object.keys(S.tidyCalibration({ cameras: many }).cameras).length, 64);
});

// ---------------------------------------------------------------- applying it

test('calibrateFace: tan(ax\') = a tan(ax) + b, ay\' = ay + dy, only for its own camera', () => {
  const cal = S.tidyCalibration({ cameras: { a: { a: 0.9, b: 0.05, dy: 2.5 } } });
  const f = { x: 0.5, y: 0.5, w: 0.1, h: 0.1, ax: 10, ay: -4, aw: 6 };
  const g = S.calibrateFace(f, cal, 'a');
  near(Math.tan(g.ax * DEG), 0.9 * Math.tan(10 * DEG) + 0.05);
  near(g.ay, -1.5);
  assert.equal(g.aw, 6, 'the width is left to faceScale');
  assert.equal(f.ax, 10, 'the original is not changed');
  assert.equal(S.calibrateFace(f, cal, 'b'), f, 'no entry: a = 1, b = 0, dy = 0');
  assert.equal(S.calibrateFace(f, null, 'a'), f);
  assert.equal(S.calibrateFace(null, cal, 'a'), null);
  assert.equal(S.calibrateFace({ ...f, ay: 89 }, S.tidyCalibration({ cameras: { a: { dy: 20 } } }), 'a').ay, 90, 'clamped');
  assert.equal(S.calibrateFace({ ...f, ax: null }, cal, 'a').ax, null);
  assert.equal(S.faceScaleOf(null), 1);
  assert.equal(S.faceScaleOf({ faceScale: 1.2 }), 1.2);
  near(S.singleRayDistance((2 * Math.atan(75 / 1000)) / DEG, 1.1), 1100, 1e-9);
});

test('locatePerson: the calibration turns skewed cameras back into the true point', () => {
  const P = { x: 350, y: 120, z: 1600 };
  const a = dev({ id: 'a', x: 0, y: 0 });
  const b = dev({ id: 'b', x: 700, y: 0, rotation: 90 });
  const ka = { a: 0.92, b: 0.04, dy: 3 };
  const kb = { a: 1.1, b: -0.03, dy: -2 };
  const cal = S.tidyCalibration({ faceScale: 1.15, cameras: { a: ka, b: kb } });
  const reports = new Map([['a', report([skewedFace(a, P, ka, 1.15)])], ['b', report([skewedFace(b, P, kb, 1.15)])]]);

  const fixed = S.locatePerson([a, b], reports, 1500, undefined, cal);
  assert.equal(fixed.cameras, 2);
  nearPoint(fixed.point, P, 1e-6);
  // The rays carry the corrected faces.
  near(Math.tan(fixed.rays[0].face.ax * DEG), (P.x - S.cameraPoint(a).x) / P.z);
  // Without it the estimate is off.
  const raw = S.locatePerson([a, b], reports, 1500);
  assert.ok(Math.hypot(raw.point.x - P.x, raw.point.y - P.y, raw.point.z - P.z) > 20);

  // One camera: the size estimate, times faceScale.
  const one = S.locatePerson([a], new Map([['a', report([skewedFace(a, P, ka, 1.15)])]]), 1500, undefined, cal);
  nearPoint(one.point, P, 1e-6);
  const unscaled = S.locatePerson([a], new Map([['a', report([skewedFace(a, P, ka, 1.15)])]]), 1500, undefined, { ...cal, faceScale: 1 });
  near(Math.hypot(unscaled.point.x - S.cameraPoint(a).x, unscaled.point.y - S.cameraPoint(a).y, unscaled.point.z), Math.hypot(P.x - S.cameraPoint(a).x, P.y - S.cameraPoint(a).y, P.z) / 1.15, 1e-6);
  // The stale limit still works when a calibration is given.
  assert.equal(S.locatePerson([a], new Map([['a', report([skewedFace(a, P)], 0)]]), 5000, undefined, cal), null);
});

// ---------------------------------------------------------------- hub

function fakeRes() {
  const { EventEmitter } = require('node:events');
  const res = new EventEmitter();
  Object.assign(res, {
    chunks: [], destroyed: false, writableEnded: false, writableLength: 0,
    writeHead() {},
    write(c) { this.chunks.push(c); return true; },
    end() { this.writableEnded = true; },
    destroy() { this.destroyed = true; },
  });
  return { req: new EventEmitter(), res, text: () => res.chunks.join('') };
}

test('SenseHub: tilt and calibration in the snapshot and as events when they change', () => {
  const hub = new SenseHub({ now: () => 7, keepaliveMs: 0 });
  const tilt = S.tidyTilt({ down: [0, 1, 0], deg: 0 });
  const cal = S.tidyCalibration({ faceScale: 1.1, cameras: {}, at: 5 });
  hub.setTilt(tilt);
  hub.setCalibration(cal);
  const c = fakeRes();
  hub.attach(c.req, c.res);
  assert.match(c.text(), /event: snapshot\ndata: \{"now":7,"devices":\[\],"reports":\{\},"tilt":\{"down":\[0,1,0\],"deg":0\},"calibration":\{"faceScale":1.1,"cameras":\{\},"at":5\}\}/);
  const len = c.text().length;
  hub.setTilt(S.tidyTilt({ down: [0, 1, 0], deg: 0 }));
  hub.setCalibration(S.tidyCalibration({ faceScale: 1.1, cameras: {}, at: 5 }));
  assert.equal(c.text().length, len, 'unchanged: not sent again');
  hub.setTilt(S.tidyTilt({ down: [0, 1, 0], deg: 2 }));
  assert.match(c.text(), /event: tilt\ndata: \{"now":7,"tilt":\{"down":\[0,1,0\],"deg":2\}\}\n\n$/);
  hub.setCalibration(null);
  assert.match(c.text(), /event: calibration\ndata: \{"now":7,"calibration":null\}\n\n$/);
  assert.equal(hub.calibration, null);
  hub.clear();
  assert.match(c.text(), /event: tilt\ndata: \{"now":7,"tilt":null\}\n\n$/);
  assert.equal(hub.tilt, null);
  hub.close();
});

// ---------------------------------------------------------------- validation

test('validateCalibrate: a step with a distance, or finish / reset', () => {
  assert.deepEqual(validateCalibrate({ step: 'centre', distanceMm: 1500 }), { message: { type: 'calibrate', step: 'centre', distanceMm: 1500 } });
  assert.deepEqual(validateCalibrate({ step: 'left', distanceMm: 500 }).message.distanceMm, 500);
  assert.deepEqual(validateCalibrate({ step: 'right', distanceMm: 1234.6 }).message.distanceMm, 1235);
  assert.ok(validateCalibrate({ step: 'right', distanceMm: 6000 }).message);
  assert.deepEqual(validateCalibrate({ action: 'finish' }), { message: { type: 'calibrate', action: 'finish' } });
  assert.deepEqual(validateCalibrate({ action: 'reset' }), { message: { type: 'calibrate', action: 'reset' } });
  const bad = [
    null, [], 'x', {}, { step: 'centre' }, { step: 'middle', distanceMm: 1500 }, { step: 'centre', distanceMm: 499 },
    { step: 'centre', distanceMm: 6001 }, { step: 'centre', distanceMm: '1500' }, { step: 'centre', distanceMm: NaN },
    { action: 'start' }, { action: 'finish', step: 'centre' }, { action: 'reset', distanceMm: 1500 },
    { step: 'centre', distanceMm: 1500, extra: 1 }, { type: 'setImage' },
  ];
  for (const b of bad) assert.ok(validateCalibrate(b).error, JSON.stringify(b));
});

test('readCalibrationReply: only the known fields, tidied', () => {
  assert.deepEqual(readCalibrationReply({ type: 'calibration', step: 'centre', cameras: 2, samples: 19.6 }), { step: 'centre', cameras: 2, samples: 20 });
  assert.deepEqual(readCalibrationReply({ type: 'calibration', step: 'left', error: 'no camera saw a face' }), { step: 'left', error: 'no camera saw a face' });
  assert.deepEqual(readCalibrationReply({ type: 'calibration', done: true, extra: 'x' }), { done: true });
  assert.deepEqual(readCalibrationReply({ type: 'calibration', error: 7, cameras: -1, step: 'up' }), { error: 'Calibration failed' });
  assert.equal(readCalibrationReply({ error: 'x'.repeat(500) }).error.length, 200);
});

// ---------------------------------------------------------------- through the server

async function setup(t, appOpts = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'a.png'), makePng());
  const host = new FakeHost();
  host.devices = [
    { id: 'p1', name: 'Left', order: 1, online: true, x: 0, y: 0, widthMm: 60, heightMm: 120, scale: 1, bezelX: 5, bezelY: 10, rotation: 0 },
    { id: 'p2', name: 'Right', order: 2, online: true, x: 80, y: 0, widthMm: 60, heightMm: 120, scale: 1, bezelX: 5, bezelY: 10, rotation: 0 },
  ];
  host.tilt = { down: [0, Math.cos(10 * DEG), -Math.sin(10 * DEG)], deg: 10 };
  host.calibration = null;
  await host.listen();
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port,
    stateFile: path.join(root, 'state.json'), cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, rescanMs: 0, linkOptions: { backoff: () => 25 },
    ...appOpts,
  });
  const { port } = await app.start();
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  const post = (body, headers = {}) => request(port, { method: 'POST', path: '/api/calibrate', body: JSON.stringify(body), headers: { 'Content-Type': 'application/json', ...headers } });
  const sent = () => host.lines.filter((l) => l.type === 'calibrate');
  const status = async () => (await request(port, { path: '/api/status' })).json;
  await waitFor(async () => (await status()).host.connected && app.sense.tilt, { what: 'connected with a state' });
  return { app, host, port, post, sent, status };
}

test('tilt and calibration from the host reach the status and the live view', async (t) => {
  const c = await setup(t);
  let s = await c.status();
  near(s.tilt.deg, 10);
  near(s.tilt.down[2], -Math.sin(10 * DEG));
  assert.equal(s.calibration, null);
  c.host.calibration = { faceScale: 7, cameras: { p1: { a: 0.97, b: 0.9, dy: -1.8 } }, at: 42 };
  c.host.broadcast(c.host.stateLine());
  s = await waitFor(async () => { const x = await c.status(); return x.calibration && x; }, { what: 'calibration in status' });
  assert.deepEqual(s.calibration, { faceScale: 2, cameras: { p1: { a: 0.97, b: 0.5, dy: -1.8 } }, at: 42 });

  const snap = await new Promise((resolve, reject) => {
    const req = http.get({ host: '127.0.0.1', port: c.port, path: '/api/sense', agent: false }, (res) => {
      let buf = '';
      res.setEncoding('utf8');
      res.on('data', (chunk) => {
        buf += chunk;
        const m = /event: snapshot\ndata: (.+)\n\n/.exec(buf);
        if (m) {
          req.destroy();
          resolve(JSON.parse(m[1]));
        }
      });
    });
    req.on('error', reject);
  });
  assert.deepEqual(snap.calibration, s.calibration);
  near(snap.tilt.deg, 10);
});

test('POST /api/calibrate: steps, finish and reset with the host\'s answers', async (t) => {
  const c = await setup(t);
  let r = await c.post({ step: 'centre', distanceMm: 1500 });
  assert.equal(r.status, 200);
  assert.deepEqual(r.json, { step: 'centre', cameras: 2, samples: 20 });
  r = await c.post({ step: 'left', distanceMm: 1499.6 });
  assert.deepEqual(r.json, { step: 'left', cameras: 2, samples: 20 });
  r = await c.post({ action: 'finish' });
  assert.equal(r.status, 200);
  assert.deepEqual(r.json, { done: true });
  const s = await waitFor(async () => { const x = await c.status(); return x.calibration && x; }, { what: 'calibration after finish' });
  assert.equal(s.calibration.faceScale, 1.06);
  r = await c.post({ action: 'reset' });
  assert.equal(r.status, 200);
  assert.deepEqual(r.json, { reset: true });
  assert.equal((await c.status()).calibration, null);
  assert.deepEqual(c.sent(), [
    { type: 'calibrate', step: 'centre', distanceMm: 1500 },
    { type: 'calibrate', step: 'left', distanceMm: 1500 },
    { type: 'calibrate', action: 'finish' },
    { type: 'calibrate', action: 'reset' },
  ]);

  // The host's own errors come back as 422.
  c.host.calibrate = 'noFace';
  r = await c.post({ step: 'right', distanceMm: 2000 });
  assert.equal(r.status, 422);
  assert.deepEqual(r.json, { step: 'right', error: 'no camera saw a face' });
  r = await c.post({ action: 'finish' });
  assert.equal(r.status, 422);
  assert.equal(r.json.error, 'capture the centre step first');
});

test('POST /api/calibrate: one at a time, answers matched to the step, invalid input never sent', async (t) => {
  const c = await setup(t);
  c.host.calibrateDelayMs = 300;
  const first = c.post({ step: 'centre', distanceMm: 1500 });
  await waitFor(() => c.sent().length === 1, { what: 'first sent' });
  const busy = await c.post({ step: 'left', distanceMm: 1500 });
  assert.equal(busy.status, 409);
  // An answer to another step does not end the wait.
  c.host.broadcast(JSON.stringify({ type: 'calibration', step: 'right', cameras: 9, samples: 9 }) + '\n');
  c.host.broadcast(JSON.stringify({ type: 'calibration', done: true }) + '\n');
  assert.deepEqual((await first).json, { step: 'centre', cameras: 2, samples: 20 });
  assert.equal(c.sent().length, 1);

  for (const body of [{}, { step: 'centre' }, { step: 'up', distanceMm: 1500 }, { step: 'centre', distanceMm: 100 }, { action: 'go' }, { action: 'reset', step: 'left' }]) {
    const r = await c.post(body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
  }
  assert.equal(c.sent().length, 1, 'nothing invalid reached the host');
  assert.equal((await request(c.port, { path: '/api/calibrate' })).status, 405);
  assert.equal((await c.post({ action: 'reset' }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal(c.sent().length, 1);
});

test('POST /api/calibrate: a silent host times out, a lost host is reported', async (t) => {
  const c = await setup(t, { calibrateTimeoutMs: 200 });
  c.host.calibrate = 'silent';
  let r = await c.post({ step: 'centre', distanceMm: 1500 });
  assert.equal(r.status, 504);
  assert.match(r.json.error, /did not answer/);
  // Free again after the timeout.
  const pending = c.post({ action: 'finish' });
  await waitFor(() => c.sent().length === 2, { what: 'finish sent' });
  c.host.dropAll();
  r = await pending;
  assert.equal(r.status, 503);
  await c.host.close();
  await waitFor(async () => !(await c.status()).host.connected, { what: 'disconnected' });
  r = await c.post({ action: 'reset' });
  assert.equal(r.status, 503);
});

test('the page has the 3D window switch, the tilt readout and the calibration wizard', async (t) => {
  const c = await setup(t);
  const html = (await request(c.port, { path: '/' })).body.toString();
  assert.ok(html.includes('data-fx="window"'));
  assert.ok(!html.includes('data-fx="mood"'));
  for (const id of ['senseTilt', 'calib', 'calDist', 'calUnit', 'calFinish', 'calReset', 'calCurrent']) assert.ok(html.includes(`id="${id}"`), id);
  for (const step of ['centre', 'left', 'right']) assert.ok(html.includes(`data-step="${step}"`), step);
  assert.ok(html.includes('/api/calibrate'));
});
