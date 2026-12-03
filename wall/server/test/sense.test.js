'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { createApp } = require('../lib/app');
const S = require('../lib/sense');
const { SenseHub } = require('../lib/sensehub');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

const DEG = Math.PI / 180;
const near = (a, b, eps = 1e-6, what = '') => assert.ok(Math.abs(a - b) <= eps, `${what} ${a} != ${b}`);
const nearPoint = (p, q, eps = 1e-6) => {
  near(p.x, q.x, eps, 'x');
  near(p.y, q.y, eps, 'y');
  near(p.z, q.z, eps, 'z');
};

// A 60 x 120 mm screen at (100, 200), bezels 5 / 10 mm.
const dev = (extra = {}) => ({ id: 'a', x: 100, y: 200, widthMm: 60, heightMm: 120, scale: 1, bezelX: 5, bezelY: 10, rotation: 0, ...extra });

// ---------------------------------------------------------------- geometry

test('cameraPoint: mid-bezel along the natural top edge, per rotation', () => {
  assert.deepEqual(S.cameraPoint(dev()), { x: 130, y: 195 });
  assert.deepEqual(S.cameraPoint(dev({ rotation: 90 })), { x: 162.5, y: 260 });
  assert.deepEqual(S.cameraPoint(dev({ rotation: 180 })), { x: 130, y: 325 });
  assert.deepEqual(S.cameraPoint(dev({ rotation: 270 })), { x: 97.5, y: 260 });
  // Scale grows the screen; odd rotations snap to the nearest quarter turn.
  assert.deepEqual(S.cameraPoint(dev({ scale: 2 })), { x: 160, y: 195 });
  assert.deepEqual(S.cameraPoint(dev({ rotation: -90 })), S.cameraPoint(dev({ rotation: 270 })));
  assert.deepEqual(S.cameraPoint(dev({ rotation: 450 })), S.cameraPoint(dev({ rotation: 90 })));
  assert.deepEqual(S.cameraPoint(dev({ rotation: 'up' })), S.cameraPoint(dev()));
  assert.equal(S.normalRotation(181), 180);
  assert.equal(S.normalRotation(-1), 0);
});

test('screenRect, outerRect, wallBounds', () => {
  assert.deepEqual(S.screenRect(dev({ scale: 1.5 })), { x: 100, y: 200, w: 90, h: 180 });
  assert.deepEqual(S.outerRect(dev()), { x: 95, y: 190, w: 70, h: 140 });
  const b = S.wallBounds([dev(), dev({ id: 'b', x: 200 })]);
  assert.deepEqual(b, { x: 95, y: 190, w: 170, h: 140, cx: 180, cy: 260 });
  assert.equal(S.wallBounds([]), null);
});

test('readGeometry: devices of a state, tidied', () => {
  const out = S.readGeometry([
    { id: 'a', name: 'A', order: 1, online: true, x: 0, y: 0, widthMm: 50, heightMm: 100, scale: 1.1, bezelX: 4, bezelY: 9, rotation: 90, widthPx: 1080 },
    { id: 'b', x: 10, y: 20, widthMm: 50, heightMm: 100, scale: -1, bezelX: -3, bezelY: 'x', rotation: 37 },
    { id: 'c', x: 0, y: 0, widthMm: 0, heightMm: 100 },
    { id: 'd', x: 'left', y: 0, widthMm: 50, heightMm: 100 },
    { x: 0, y: 0, widthMm: 50, heightMm: 100 },
    null, 'x',
  ]);
  assert.deepEqual(out, [
    { id: 'a', name: 'A', order: 1, online: true, x: 0, y: 0, widthMm: 50, heightMm: 100, scale: 1.1, bezelX: 4, bezelY: 9, rotation: 90 },
    { id: 'b', name: '', order: null, online: false, x: 10, y: 20, widthMm: 50, heightMm: 100, scale: 1, bezelX: 0, bezelY: 0, rotation: 0 },
  ]);
  assert.deepEqual(S.readGeometry(undefined), []);
});

// ---------------------------------------------------------------- rays and the person

test('rayDirection and singleRayDistance', () => {
  nearPoint(S.rayDirection({ ax: 0, ay: 0 }), { x: 0, y: 0, z: 1 });
  const d = S.rayDirection({ ax: 45, ay: 0 });
  nearPoint(d, { x: Math.SQRT1_2, y: 0, z: Math.SQRT1_2 });
  const e = S.rayDirection({ ax: -10, ay: 20 });
  near(e.x / e.z, Math.tan(-10 * DEG));
  near(e.y / e.z, Math.tan(20 * DEG));
  near(Math.hypot(e.x, e.y, e.z), 1);
  assert.equal(S.rayDirection({ ax: 90, ay: 0 }), null);
  assert.equal(S.rayDirection({ ax: null, ay: 0 }), null);
  // A 150 mm face 1 m away spans 2 atan(75 / 1000).
  near(S.singleRayDistance((2 * Math.atan(75 / 1000)) / DEG), 1000, 1e-9);
  assert.equal(S.singleRayDistance(0), null);
  assert.equal(S.singleRayDistance(null), null);
});

test('closestPoint: least squares over the rays', () => {
  const P = { x: 300, y: -100, z: 1500 };
  const rayTo = (o) => {
    const v = { x: P.x - o.x, y: P.y - o.y, z: P.z - o.z };
    const n = Math.hypot(v.x, v.y, v.z);
    return { origin: o, dir: { x: v.x / n, y: v.y / n, z: v.z / n } };
  };
  nearPoint(S.closestPoint([rayTo({ x: 0, y: 0, z: 0 }), rayTo({ x: 500, y: 300, z: 0 })]), P, 1e-6);
  nearPoint(S.closestPoint([rayTo({ x: 0, y: 0, z: 0 }), rayTo({ x: 500, y: 300, z: 0 }), rayTo({ x: -200, y: 600, z: 0 })]), P, 1e-6);
  // Two skew lines: the midpoint of their closest approach.
  const skew = S.closestPoint([
    { origin: { x: 0, y: 0, z: 0 }, dir: { x: 1, y: 0, z: 0 } },
    { origin: { x: 0, y: 10, z: 5 }, dir: { x: 0, y: 1, z: 0 } },
  ]);
  nearPoint(skew, { x: 0, y: 0, z: 2.5 });
  // Parallel rays meet nowhere.
  const par = { x: 0, y: 0, z: 1 };
  assert.equal(S.closestPoint([{ origin: { x: 0, y: 0, z: 0 }, dir: par }, { origin: { x: 100, y: 0, z: 0 }, dir: par }]), null);
  assert.equal(S.closestPoint([{ origin: { x: 0, y: 0, z: 0 }, dir: par }]), null);
});

/** The face a camera of `d` would report for a head at P (no box needed by the maths). */
function faceToward(d, P, extra = {}) {
  const c = S.cameraPoint(d);
  const ax = Math.atan((P.x - c.x) / P.z) / DEG;
  const ay = Math.atan((P.y - c.y) / P.z) / DEG;
  const dist = Math.hypot(P.x - c.x, P.y - c.y, P.z);
  const aw = (2 * Math.atan(75 / dist)) / DEG;
  return { x: 0.4, y: 0.4, w: 0.1, h: 0.1, ax, ay, aw, yaw: null, roll: null, ...extra };
}
const report = (faces, receivedAt = 1000, status = 'ok') => ({ sense: { id: 'x', at: null, status, hfov: 60, vfov: 45, faces }, receivedAt });

test('locatePerson: triangulates fresh ok cameras, largest face per device', () => {
  const P = { x: 400, y: 150, z: 1800 };
  const a = dev({ id: 'a', x: 0, y: 0 });
  const b = dev({ id: 'b', x: 700, y: 0, rotation: 90 });
  const c = dev({ id: 'c', x: 300, y: 400, rotation: 180 });
  const decoy = { x: 0.1, y: 0.1, w: 0.02, h: 0.02, ax: -30, ay: -20, aw: 2 }; // a small face elsewhere
  const reports = new Map([
    ['a', report([decoy, faceToward(a, P)])],
    ['b', report([faceToward(b, P, { w: 0.2 })])],
    ['c', report([faceToward(c, P)])],
  ]);
  let r = S.locatePerson([a, b, c], reports, 1500);
  assert.equal(r.cameras, 3);
  nearPoint(r.point, P, 1e-6);
  assert.deepEqual(r.rays.map((x) => x.id), ['a', 'b', 'c']);

  // Stale and not-ok cameras do not count.
  reports.set('c', report([faceToward(c, P)], 1000 - 2001));
  reports.set('b', report([], 1000, 'error'));
  r = S.locatePerson([a, b, c], reports, 1000);
  assert.equal(r.cameras, 1);
  // One ray: 75 mm / tan(aw/2) along it, which is exactly P here.
  nearPoint(r.point, P, 1e-6);

  // A plain object works as well as a Map; nobody seen -> null.
  assert.equal(S.locatePerson([a], { a: report([]) }, 1000), null);
  assert.equal(S.locatePerson([a], {}, 1000), null);
  assert.equal(S.locatePerson([a], { a: report([faceToward(a, P)], 0) }, 5000), null, 'stale');
  // A single face without a usable width: no estimate.
  assert.equal(S.locatePerson([a], { a: report([{ ...faceToward(a, P), aw: null }]) }, 1000), null);
});

test('locatePerson: rays that meet behind the wall fall back to the size estimates', () => {
  const a = dev({ id: 'a', x: 0, y: 0 });
  const b = dev({ id: 'b', x: 1000, y: 0 });
  // Diverging rays: a looks left, b looks right.
  const fa = { x: 0, y: 0, w: 0.1, h: 0.1, ax: -20, ay: 0, aw: (2 * Math.atan(75 / 1000)) / DEG };
  const fb = { ...fa, ax: 20 };
  const r = S.locatePerson([a, b], { a: report([fa]), b: report([fb]) }, 1000);
  assert.equal(r.cameras, 2);
  assert.ok(r.point.z > 0);
  near(r.point.z, 1000 * Math.cos(20 * DEG), 1e-6);
  near(r.point.x, (S.cameraPoint(a).x + S.cameraPoint(b).x) / 2, 1e-6);
});

test('isStale, readouts, ease', () => {
  assert.equal(S.STALE_MS, 2000);
  assert.equal(S.isStale({}, 1000, 3000), false);
  assert.equal(S.isStale({}, 1000, 3001), true);
  assert.equal(S.isStale(null, 1000, 1000), true);
  assert.equal(S.isStale({}, null, 1000), true);
  const b = { cx: 500, cy: 0 };
  const r = S.readouts({ x: 1500, y: 0, z: 1000 }, b);
  assert.equal(r.distanceMm, 1000);
  near(r.angleDeg, 45);
  near(S.readouts({ x: 500 - 1000, y: 0, z: 1000 }, b).angleDeg, -45);
  assert.equal(S.readouts(null, b), null);
  assert.deepEqual(S.ease(null, { x: 1, y: 2, z: 3 }, 16, 100), { x: 1, y: 2, z: 3 });
  const e = S.ease({ x: 0, y: 0, z: 0 }, { x: 100, y: 0, z: 0 }, 100, 100);
  near(e.x, 100 * (1 - Math.exp(-1)));
  assert.deepEqual(S.ease({ x: 0, y: 0, z: 0 }, { x: 100, y: 0, z: 0 }, 0, 100), { x: 0, y: 0, z: 0 });
});

// ---------------------------------------------------------------- tidying

test('tidySense: validates a forwarded sense message', () => {
  const msg = {
    type: 'sense', id: 'dev-1', at: 1234, status: 'ok', hfov: 62, vfov: 48,
    faces: [{ x: 0.41, y: 0.3, w: 0.12, h: 0.16, ax: -3.6, ay: -7.9, aw: 7.6, yaw: 12, roll: -2 }],
  };
  assert.deepEqual(S.tidySense(msg), {
    id: 'dev-1', at: 1234, status: 'ok', hfov: 62, vfov: 48,
    faces: [{ x: 0.41, y: 0.3, w: 0.12, h: 0.16, ax: -3.6, ay: -7.9, aw: 7.6, yaw: 12, roll: -2 }],
    gravity: null,
  });
  // Clamping, nulls, junk faces, more than 8 faces.
  const many = Array.from({ length: 12 }, (_, i) => ({ x: i / 20, y: 0, w: 0.05, h: 0.05, ax: 0, ay: 0, aw: 1 }));
  const t = S.tidySense({
    id: 'x'.repeat(100), status: 'ok', hfov: 200, vfov: 0.5,
    faces: [
      { x: -1, y: 2, w: 3, h: -1, ax: 120, ay: -95, aw: 400, yaw: 500, roll: 'left' },
      { x: 0.5, y: 0.5, w: 0.1 },
      { x: NaN, y: 0, w: 0.1, h: 0.1 },
      null, 'face',
      ...many,
    ],
  });
  assert.equal(t.id.length, 64);
  assert.equal(t.at, null);
  assert.equal(t.hfov, null);
  assert.equal(t.vfov, null);
  assert.deepEqual(t.faces[0], { x: 0, y: 1, w: 1, h: 0, ax: 90, ay: -90, aw: 180, yaw: 180, roll: null });
  assert.equal(t.faces.length, 4, 'only the first 8 entries are looked at; junk is dropped');
  // Angles left out are worked out from the box and the field of view.
  const f = S.tidySense({ id: 'a', status: 'ok', hfov: 60, vfov: 40, faces: [{ x: 0.7, y: 0.1, w: 0.2, h: 0.2 }] }).faces[0];
  near(f.ax, Math.atan(0.6 * Math.tan(30 * DEG)) / DEG);
  near(f.ay, Math.atan(-0.6 * Math.tan(20 * DEG)) / DEG);
  near(f.aw, (2 * Math.atan(0.2 * Math.tan(30 * DEG))) / DEG);
  assert.equal(S.tidySense({ id: 'a', status: 'ok', faces: [{ x: 0.7, y: 0.1, w: 0.2, h: 0.2 }] }).faces[0].ax, null);
  // Anything but ok: no faces, no field of view; unknown status -> error.
  assert.deepEqual(S.tidySense({ id: 'a', status: 'noPermission', hfov: 60, vfov: 40, faces: [msg.faces[0]] }), {
    id: 'a', at: null, status: 'noPermission', hfov: null, vfov: null, faces: [], gravity: null,
  });
  assert.equal(S.tidySense({ id: 'a', status: 'exploded' }).status, 'error');
  // `off`: the frame's camera is switched off (state.cameras false).
  assert.ok(S.STATUSES.includes('off'));
  assert.deepEqual(S.tidySense({ id: 'a', status: 'off', hfov: 60, vfov: 40, faces: [msg.faces[0]] }), {
    id: 'a', at: null, status: 'off', hfov: null, vfov: null, faces: [], gravity: null,
  });
  assert.equal(S.tidySense({ id: 'a', status: 'ok', faces: 'none' }).faces.length, 0);
  for (const bad of [null, {}, { id: '' }, { id: 7 }, 'sense']) assert.equal(S.tidySense(bad), null);
});

// ---------------------------------------------------------------- SenseHub

function fakeRes() {
  const { EventEmitter } = require('node:events');
  const res = new EventEmitter();
  Object.assign(res, {
    chunks: [], status: null, headers: null, destroyed: false, writableEnded: false, writableLength: 0,
    writeHead(code, h) { this.status = code; this.headers = h; },
    write(c) { this.chunks.push(c); return true; },
    end() { this.writableEnded = true; },
    destroy() { this.destroyed = true; },
  });
  const req = new EventEmitter();
  return { req, res, text: () => res.chunks.join('') };
}

test('SenseHub: snapshot, live events, device changes, a cap and cleanup', () => {
  let clock = 100;
  const hub = new SenseHub({ now: () => clock, maxClients: 2, keepaliveMs: 0 });
  assert.equal(hub.update({ status: 'ok' }), null, 'no id');
  hub.setDevices([{ id: 'a' }, { id: 'b' }]);
  hub.update({ type: 'sense', id: 'a', status: 'ok', hfov: 60, vfov: 45, faces: [] });
  const one = fakeRes();
  assert.equal(hub.attach(one.req, one.res), true);
  assert.equal(one.res.status, 200);
  assert.match(one.res.headers['Content-Type'], /^text\/event-stream/);
  assert.match(one.text(), /event: snapshot\ndata: \{"now":100,"devices":\[\{"id":"a"\},\{"id":"b"\}\],"reports":\{"a":\{"sense":\{"id":"a"/);
  clock = 200;
  hub.update({ id: 'b', status: 'noCamera' });
  assert.match(one.text(), /event: sense\ndata: \{"now":200,"report":\{"sense":\{"id":"b","at":null,"status":"noCamera","hfov":null,"vfov":null,"faces":\[\],"gravity":null\},"seen":200\}\}\n\n$/);
  hub.setDevices([{ id: 'b' }]);
  assert.match(one.text(), /event: devices\ndata: \{"now":200,"devices":\[\{"id":"b"\}\]\}\n\n$/);
  assert.deepEqual(Object.keys(hub.reports()), ['b'], 'reports of devices that left are dropped');
  const before = one.text().length;
  hub.setDevices([{ id: 'b' }]);
  assert.equal(one.text().length, before, 'unchanged devices are not re-sent');

  const two = fakeRes();
  const three = fakeRes();
  assert.equal(hub.attach(two.req, two.res), true);
  assert.equal(hub.attach(three.req, three.res), false, 'at most 2');
  assert.equal(three.res.status, null, 'nothing written to the refused one');
  assert.equal(hub.clients, 2);
  one.req.emit('close');
  assert.equal(hub.clients, 1);
  assert.equal(hub.attach(three.req, three.res), true, 'room again');
  // A client that does not read is dropped.
  two.res.writableLength = 10 * 1024 * 1024;
  hub.update({ id: 'b', status: 'ok' });
  assert.equal(two.res.destroyed, true);
  assert.equal(hub.clients, 1);
  hub.clear();
  assert.deepEqual(hub.reports(), {});
  assert.match(three.text(), /event: devices\ndata: \{"now":200,"devices":\[\]\}\n\n$/);
  hub.close();
  assert.equal(three.res.writableEnded, true);
  assert.equal(hub.clients, 0);
});

// ---------------------------------------------------------------- through the server

/** Reads an event stream; `events` fills as they arrive. */
function openStream(port, headers = {}) {
  return new Promise((resolve, reject) => {
    const req = http.get({ host: '127.0.0.1', port, path: '/api/sense', headers, agent: false }, (res) => {
      const events = [];
      let buf = '';
      res.setEncoding('utf8');
      res.on('data', (c) => {
        buf += c;
        let i;
        while ((i = buf.indexOf('\n\n')) >= 0) {
          const block = buf.slice(0, i);
          buf = buf.slice(i + 2);
          const ev = /^event: (.+)$/m.exec(block);
          const data = /^data: (.+)$/m.exec(block);
          if (ev && data) events.push({ event: ev[1], data: JSON.parse(data[1]) });
        }
      });
      res.on('error', () => {});
      let body = '';
      if (res.statusCode !== 200) res.on('data', (c) => { body += c; });
      resolve({ res, events, status: res.statusCode, headers: res.headers, close: () => req.destroy(), body: () => body });
    });
    req.on('error', reject);
  });
}

async function setup(t, opts = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'a.png'), makePng());
  const host = new FakeHost();
  host.devices = [
    { id: 'p1', name: 'Left', order: 1, online: true, x: 0, y: 0, widthMm: 60, heightMm: 120, scale: 1, bezelX: 5, bezelY: 10, rotation: 0 },
    { id: 'p2', name: 'Right', order: 2, online: true, x: 80, y: 0, widthMm: 60, heightMm: 120, scale: 1, bezelX: 5, bezelY: 10, rotation: 90 },
  ];
  await host.listen();
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port,
    stateFile: path.join(root, 'state.json'), cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, rescanMs: 0, linkOptions: { backoff: () => 25 },
    senseOptions: opts.senseOptions,
  });
  const { port } = await app.start();
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  const watches = () => host.lines.filter((l) => l.type === 'watchSense');
  return { app, host, port, watches };
}

test('the feed asks for camera reports on every (re)connect', async (t) => {
  const c = await setup(t);
  await waitFor(() => c.watches().length === 1, { what: 'watchSense' });
  assert.deepEqual(c.watches()[0], { type: 'watchSense', on: true });
  c.host.dropAll();
  await waitFor(() => c.watches().length === 2 && c.host.connections === 2, { what: 'watchSense after reconnecting' });
});

test('/api/sense streams the reports live and cleans up after its viewers', async (t) => {
  const c = await setup(t, { senseOptions: { maxClients: 2 } });
  await waitFor(() => c.watches().length === 1, { what: 'watchSense' });
  // The layout arrives with the host's state.
  await waitFor(() => c.app.sense._devices.length === 2, { what: 'devices' });
  c.host.broadcast(JSON.stringify({ type: 'sense', id: 'p1', at: 5, status: 'ok', hfov: 62, vfov: 48, faces: [{ x: 0.4, y: 0.3, w: 0.1, h: 0.1, ax: 1, ay: 2, aw: 7 }] }) + '\n');
  await waitFor(() => c.app.sense.reports().p1, { what: 'first report' });

  const a = await openStream(c.port);
  assert.equal(a.status, 200);
  assert.match(a.headers['content-type'], /^text\/event-stream/);
  assert.equal(a.headers['cache-control'], 'no-store');
  await waitFor(() => a.events.length >= 1, { what: 'snapshot' });
  const snap = a.events[0];
  assert.equal(snap.event, 'snapshot');
  assert.deepEqual(snap.data.devices.map((d) => [d.id, d.rotation, d.bezelY]), [['p1', 0, 10], ['p2', 90, 10]]);
  assert.deepEqual(snap.data.reports.p1.sense, { id: 'p1', at: 5, status: 'ok', hfov: 62, vfov: 48, faces: [{ x: 0.4, y: 0.3, w: 0.1, h: 0.1, ax: 1, ay: 2, aw: 7, yaw: null, roll: null }], gravity: null });
  assert.equal(typeof snap.data.now, 'number');

  // Live: tidied on the way.
  c.host.broadcast(JSON.stringify({ type: 'sense', id: 'p2', at: 6, status: 'weird', hfov: 62, faces: [{ x: 0.5, y: 0.5, w: 0.1, h: 0.1 }] }) + '\n');
  c.host.broadcast('{"type":"sense","status":"ok"}\n'); // no id: dropped
  const live = await waitFor(() => a.events.find((e) => e.event === 'sense'), { what: 'live sense' });
  assert.deepEqual(live.data.report.sense, { id: 'p2', at: 6, status: 'error', hfov: null, vfov: null, faces: [], gravity: null });
  assert.equal(typeof live.data.report.seen, 'number');

  // A cap on viewers.
  const b = await openStream(c.port);
  assert.equal(b.status, 200);
  const refused = await openStream(c.port);
  assert.equal(refused.status, 503);
  refused.close();
  assert.equal(c.app.sense.clients, 2);
  b.close();
  await waitFor(() => c.app.sense.clients === 1, { what: 'closed viewer dropped' });
  const again = await openStream(c.port);
  assert.equal(again.status, 200);
  again.close();

  // Only GET, only from names we answer to.
  assert.equal((await request(c.port, { method: 'POST', path: '/api/sense', body: '{}' })).status, 405);
  assert.equal((await request(c.port, { path: '/api/sense', headers: { Host: 'evil.example' } })).status, 403);

  // The host goes away: the page is told there is nothing any more.
  await c.host.close();
  const gone = await waitFor(() => a.events.find((e) => e.event === 'devices' && e.data.devices.length === 0), { what: 'cleared devices' });
  assert.ok(gone);
  assert.deepEqual(c.app.sense.reports(), {});
  a.close();
  await waitFor(() => c.app.sense.clients === 0, { what: 'all viewers gone' });
});

test('the page loads the sensing maths and three.js from this server', async (t) => {
  const c = await setup(t);
  const page = await request(c.port, { path: '/' });
  const html = page.body.toString();
  assert.match(page.headers['content-security-policy'], /script-src 'self' 'unsafe-inline'/);
  for (const id of ['sensePanel', 'senseScene', 'senseCams', 'senseDist', 'senseAngle', 'senseCount']) assert.ok(html.includes(`id="${id}"`), id);
  assert.ok(html.includes('/api/sense') && html.includes('src="/sense.js"') && html.includes('"three": "/vendor/three.module.js"'));

  const lib = await request(c.port, { path: '/sense.js' });
  assert.equal(lib.status, 200);
  assert.match(lib.headers['content-type'], /^text\/javascript/);
  assert.ok(lib.body.equals(fs.readFileSync(path.join(__dirname, '..', 'lib', 'sense.js'))));
  for (const f of ['three.module.js', 'three.core.js']) {
    const r = await request(c.port, { path: `/vendor/${f}` });
    assert.equal(r.status, 200, f);
    assert.match(r.headers['content-type'], /^text\/javascript/);
    assert.ok(r.body.length > 100000, f);
  }
  // three.module.js only imports its sibling.
  const mod = fs.readFileSync(path.join(__dirname, '..', 'public', 'vendor', 'three.module.js'), 'utf8');
  const imports = new Set([...mod.matchAll(/from\s+'([^']+)'/g)].map((m) => m[1]));
  assert.deepEqual([...imports], ['./three.core.js']);
  for (const p of ['/vendor/', '/vendor/three.LICENSE', '/vendor/../lib/app.js', '/vendor/three.webgpu.js', '/sense.js/x', '/lib/sense.js', '/hostlink.js']) {
    assert.equal((await request(c.port, { path: p })).status, 404, p);
  }
});
