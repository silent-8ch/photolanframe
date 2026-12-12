'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { Slideshow } = require('../lib/slideshow');
const { readScreenState, regionToDisplay, validateScreen, wallAspect } = require('../lib/wall');
const { FakeHost, fakeTimers, makePng, request, tmpDir, waitFor } = require('../support/fakes');

const DISPLAYS = [{ index: 0, w: 3440, h: 1440, name: 'Ultrawide' }, { index: 1, w: 1920, h: 1080, name: 'Side' }];

test('regionToDisplay: fractions of the screenshot become display pixels', () => {
  const d = DISPLAYS[0];
  assert.deepEqual(regionToDisplay({ x: 0, y: 0, w: 1, h: 1 }, d), { x: 0, y: 0, w: 3440, h: 1440 });
  assert.deepEqual(regionToDisplay({ x: 0.25, y: 0.5, w: 0.5, h: 0.25 }, d), { x: 860, y: 720, w: 1720, h: 360 });
  // A 1600 px wide screenshot of a 3440 px display: a box at (400, 100) sized 800 x 450.
  const shot = { w: 1600, h: 1600 * (1440 / 3440) };
  assert.deepEqual(regionToDisplay({ x: 400 / shot.w, y: 100 / shot.h, w: 800 / shot.w, h: 450 / shot.h }, d), { x: 860, y: 215, w: 1720, h: 968 });
  // Tiny boxes grow to 64 x 64 and stay inside the display.
  assert.deepEqual(regionToDisplay({ x: 0.999, y: 0.999, w: 0.001, h: 0.001 }, d), { x: 3376, y: 1376, w: 64, h: 64 });
  assert.deepEqual(regionToDisplay({ x: 0.9, y: 0.9, w: 0.5, h: 0.5 }, d), { x: 1720, y: 720, w: 1720, h: 720 });
  for (const r of [{ x: 0.3, y: 0.7, w: 0.69, h: 0.29 }, { x: 0, y: 0, w: 0.01, h: 1 }]) {
    const p = regionToDisplay(r, DISPLAYS[1]);
    assert.ok(p.x >= 0 && p.y >= 0 && p.x + p.w <= 1920 && p.y + p.h <= 1080 && p.w >= 64 && p.h >= 64, JSON.stringify(p));
  }
});

test('validateScreen', () => {
  assert.deepEqual(validateScreen({ active: false }), { message: { type: 'setScreen', active: false } });
  assert.deepEqual(validateScreen({ fps: 60 }), { message: { type: 'setScreen', fps: 60 } });
  assert.deepEqual(validateScreen({ display: 1, x: 10, y: 20, w: 640, h: 360, fps: 15, active: true }, DISPLAYS), {
    message: { type: 'setScreen', active: true, display: 1, fps: 15, x: 10, y: 20, w: 640, h: 360 },
  });
  assert.deepEqual(validateScreen({ active: true, display: 0, fps: 30, region: { x: 0.25, y: 0.5, w: 0.5, h: 0.25 } }, DISPLAYS), {
    message: { type: 'setScreen', active: true, display: 0, fps: 30, x: 860, y: 720, w: 1720, h: 360 },
  });
  const bad = [
    [{}], [null], [[]], [{ active: 'yes' }], [{ fps: 4 }], [{ fps: 61 }], [{ fps: 29.97 }], [{ fps: '30' }],
    [{ display: -1 }], [{ display: 1.5 }], [{ display: 99 }], [{ display: 5 }, DISPLAYS],
    [{ x: -1 }], [{ w: 63 }], [{ h: 10 }], [{ w: 1e9 }], [{ x: 1.5 }], [{ y: '0' }],
    [{ display: 0, region: { x: 0, y: 0, w: 1.2, h: 1 } }, DISPLAYS],
    [{ display: 0, region: { x: -0.1, y: 0, w: 1, h: 1 } }, DISPLAYS],
    [{ display: 0, region: { x: 0, y: 0, w: 0, h: 1 } }, DISPLAYS],
    [{ display: 0, region: { x: 0, y: 0, w: 1 } }, DISPLAYS],
    [{ display: 0, region: 'all' }, DISPLAYS],
    [{ region: { x: 0, y: 0, w: 1, h: 1 } }, DISPLAYS], // no display
    [{ display: 0, region: { x: 0, y: 0, w: 1, h: 1 } }], // display sizes unknown
    [{ display: 0, x: 5, region: { x: 0, y: 0, w: 1, h: 1 } }, DISPLAYS],
    [{ active: true, url: 'http://x' }], [{ type: 'setImage' }],
  ];
  for (const [body, displays] of bad) assert.equal(typeof validateScreen(body, displays).error, 'string', JSON.stringify(body));
});

test('readScreenState and wallAspect', () => {
  assert.deepEqual(readScreenState({}), { screen: null, displays: null });
  assert.deepEqual(readScreenState({ screen: { active: true, display: 1, x: 5, y: 6, w: 800, h: 600, fps: 60 }, displays: [...DISPLAYS, { index: 'x' }, null] }), {
    screen: { active: true, display: 1, x: 5, y: 6, w: 800, h: 600, fps: 60 },
    displays: DISPLAYS,
  });
  assert.equal(readScreenState({ screen: {} }).screen.active, false);
  const dev = (x, y) => ({ x, y, widthMm: 50, heightMm: 100, scale: 1, bezelX: 5, bezelY: 10 });
  assert.equal(wallAspect([dev(0, 0)]), 60 / 120);
  assert.equal(wallAspect([dev(0, 0), dev(65, 0), dev(130, 0)]), 190 / 120);
  assert.equal(wallAspect([]), null);
  assert.equal(wallAspect(undefined), null);
  assert.equal(wallAspect([{ x: 'a' }, null]), null);
});

test('slideshow: suspended while something else owns the wall, without changing the pause setting', () => {
  const timers = fakeTimers(1000);
  const shown = [];
  const show = new Slideshow({ shuffle: false, interval: 60, timers, now: timers.now });
  show.on('show', (n) => shown.push(n));
  show.setPictures(['a.png', 'b.png', 'c.png']);
  show.start();
  timers.advance(30000);
  show.suspend(true);
  assert.equal(show.nextAt, null);
  assert.equal(show.paused, false);
  assert.equal(show.settings().paused, false, 'what is persisted does not change');
  timers.advance(10 * 60000);
  assert.deepEqual(shown, ['a.png'], 'no advance while suspended');
  show.next(); // manual control still works, but starts no timer
  assert.deepEqual(shown, ['a.png', 'b.png']);
  assert.equal(timers.pending(), 0);
  show.suspend(false);
  timers.advance(59999);
  assert.deepEqual(shown, ['a.png', 'b.png']);
  timers.advance(1);
  assert.deepEqual(shown, ['a.png', 'b.png', 'c.png'], 'a full interval after sharing stops');
  // A user pause survives a share.
  show.pause();
  show.suspend(true);
  show.suspend(false);
  timers.advance(600000);
  assert.deepEqual(shown, ['a.png', 'b.png', 'c.png']);
  assert.equal(show.paused, true);
});

async function setup(t, { desktop = true } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  for (const n of ['a.png', 'b.png']) fs.writeFileSync(path.join(dir, n), makePng());
  fs.writeFileSync(path.join(root, 'state.json'), JSON.stringify({ shuffle: false, interval: 3 }));
  const host = new FakeHost();
  if (desktop) {
    host.screen = { active: false, display: 0, x: 0, y: 0, w: 1280, h: 720, fps: 30 };
    host.displays = DISPLAYS;
    host.devices = [{ id: 'a', x: 0, y: 0, widthMm: 50, heightMm: 100, scale: 1, bezelX: 5, bezelY: 10 }];
  }
  await host.listen();
  // The host's image port, serving screenshots.
  const jpeg = Buffer.concat([Buffer.from([0xff, 0xd8, 0xff, 0xe0]), Buffer.from('screenshot-bytes')]);
  const shots = [];
  const images = http.createServer((req, res) => {
    shots.push(req.url);
    if (req.url === '/screen/0.jpg') {
      res.writeHead(200, { 'Content-Type': 'image/jpeg' });
      return res.end(jpeg);
    }
    if (req.url === '/screen/1.jpg') {
      res.writeHead(200, { 'Content-Type': 'image/jpeg' });
      return res.end('<html>not a jpeg</html>');
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => images.listen(0, '127.0.0.1', r));
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port, hostImagePort: images.address().port,
    stateFile: path.join(root, 'state.json'), cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, rescanMs: 0, linkOptions: { backoff: () => 25 },
  });
  const { port } = await app.start();
  t.after(async () => {
    await app.stop();
    await host.close();
    await new Promise((r) => images.close(r));
    fs.rmSync(root, { recursive: true, force: true });
  });
  const post = (p, body, headers = {}) =>
    request(port, { method: 'POST', path: p, headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) });
  const status = async () => (await request(port, { path: '/api/status' })).json;
  const until = (fn, what) => waitFor(async () => fn(await status()), { what });
  return { host, port, post, status, until, jpeg, shots, images };
}

test('/api/screen sends setScreen in display pixels; the slideshow waits while sharing', async (t) => {
  const c = await setup(t);
  let s = await c.until((st) => st.screen && st.showing && st, 'screen state');
  assert.deepEqual(s.screen, { active: false, display: 0, x: 0, y: 0, w: 1280, h: 720, fps: 30 });
  assert.deepEqual(s.displays, DISPLAYS);
  assert.equal(s.sharing, false);
  assert.equal(s.wallAspect, 0.5);
  assert.ok(s.nextAt > s.now);

  let r = await c.post('/api/screen', { active: true, display: 0, fps: 60, region: { x: 0.25, y: 0.5, w: 0.5, h: 0.25 } });
  assert.equal(r.status, 200);
  s = await c.until((st) => st.sharing && st, 'sharing');
  assert.deepEqual(c.host.lines.filter((l) => l.type === 'setScreen'), [
    { type: 'setScreen', active: true, display: 0, fps: 60, x: 860, y: 720, w: 1720, h: 360 },
  ]);
  assert.deepEqual(s.screen, { active: true, display: 0, x: 860, y: 720, w: 1720, h: 360, fps: 60 });
  assert.equal(s.nextAt, null, 'the timer is stopped');
  assert.equal(s.settings.paused, false, "the user's pause setting is untouched");
  const current = s.current;
  await new Promise((res) => setTimeout(res, 3400)); // longer than the 3 s interval
  s = await c.status();
  assert.equal(s.current, current, 'no advance while sharing');
  assert.equal(c.host.setImages.length, 1);

  r = await c.post('/api/screen', { active: false });
  assert.equal(r.status, 200);
  s = await c.until((st) => !st.sharing && st.nextAt && st, 'resumed');
  assert.ok(s.nextAt - s.now > 2000, 'a fresh interval');
  await c.until((st) => st.current !== current && st.showing, 'advances again');

  for (const body of [{}, { fps: 500 }, { display: 7 }, { w: 10 }, { active: 'on' }, { display: 0, region: { x: 0, y: 0, w: 2, h: 1 } }, { region: { x: 0, y: 0, w: 1, h: 1 } }, { active: true, cmd: 'rm' }]) {
    r = await c.post('/api/screen', body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
  }
  assert.equal((await request(c.port, { path: '/api/screen' })).status, 405);
  assert.equal((await c.post('/api/screen', { active: true }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/screen', { active: true }, { 'Sec-Fetch-Site': 'cross-site' })).status, 403);
  assert.equal((await c.post('/api/screen', { active: true }, { Host: 'evil.example' })).status, 403);
  assert.equal(c.host.lines.filter((l) => l.type === 'setScreen').length, 2);
});

test('/screen/<n>.jpg is fetched from the host for the page', async (t) => {
  const c = await setup(t);
  await c.until((st) => st.screen, 'screen state');
  let r = await request(c.port, { path: '/screen/0.jpg?t=123' });
  assert.equal(r.status, 200);
  assert.equal(r.headers['content-type'], 'image/jpeg');
  assert.equal(r.headers['cache-control'], 'no-store');
  assert.ok(r.body.equals(c.jpeg));
  assert.deepEqual(c.shots, ['/screen/0.jpg']);
  assert.equal((await request(c.port, { path: '/screen/1.jpg' })).status, 502, 'only real JPEG data is passed on');
  assert.equal((await request(c.port, { path: '/screen/2.jpg' })).status, 502);
  for (const p of ['/screen/', '/screen/0', '/screen/0.png', '/screen/..%2Fimage%2F1', '/screen/0.jpg/x', '/screen/-1.jpg', '/screen/999.jpg', '/screen/a.jpg', '/screen/0.jpg%3Fx']) {
    assert.equal((await request(c.port, { path: p })).status, 404, p);
  }
  assert.equal((await request(c.port, { path: '/screen/50.jpg' })).status, 502, 'out of range: not even asked for');
  assert.equal(c.shots.length, 3, 'nothing else reached the host');
  assert.equal((await request(c.port, { method: 'POST', path: '/screen/0.jpg' })).status, 405);
  assert.equal((await request(c.port, { path: '/screen/0.jpg', headers: { Host: 'evil.example' } })).status, 403);

  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  assert.equal((await request(c.port, { path: '/screen/0.jpg' })).status, 502);
  assert.equal((await c.post('/api/screen', { active: false })).status, 503);
});

test('a host without screen sharing: nothing in status, the page has the panel', async (t) => {
  const c = await setup(t, { desktop: false });
  const s = await c.until((st) => st.wall && st, 'state');
  assert.equal(s.screen, null);
  assert.equal(s.displays, null);
  assert.equal(s.sharing, false);
  assert.equal((await c.post('/api/screen', { display: 0, region: { x: 0, y: 0, w: 1, h: 1 } })).status, 400);
  const html = (await request(c.port, { path: '/' })).body.toString();
  for (const id of ['sharePanel', 'shareDisplay', 'shareFps', 'shotImg', 'region', 'shareStart', 'shareStop', 'shareMatch', 'shareNote']) {
    assert.ok(html.includes(`id="${id}"`), id);
  }
  assert.ok(html.includes('/api/screen') && html.includes("'/screen/'"));
});

// ---------------------------------------------------------------- device stats

const { readDevices } = require('../lib/wall');

test('status.devices: stats and stream numbers per device, tidied', async (t) => {
  const full = {
    id: 'dev-1', name: 'Jelly-Pro', platform: 'android', order: 1, online: true, x: 0, y: 0, widthMm: 30, heightMm: 55, ip: '192.168.1.18', mac: 'B8:FF:61:55:72:21',
    stats: { battery: 0.82, charging: true, tempC: 46.5, thermal: 'fair', fps: 28.7, mode: 'STREAM', uptimeS: 5400, at: 1796155079788 },
    stream: { level: 2, fps: 30, shown: 29, late: 1, dropped: 0 },
  };
  const expected = {
    id: 'dev-1', name: 'Jelly-Pro', platform: 'android', order: 1, online: true, ip: '192.168.1.18', mac: 'b8:ff:61:55:72:21', chimes: true,
    stats: { battery: 0.82, charging: true, tempC: 46.5, thermal: 'fair', fps: 28.7, mode: 'STREAM', uptimeS: 5400, at: 1796155079788 },
    stream: { level: 2, fps: 30, shown: 29, late: 1, dropped: 0 },
  };
  assert.deepEqual(readDevices({ devices: [full] }), [expected]);
  // iOS-style nulls, no stream, junk values, a device without stats, and non-devices.
  const out = readDevices({ devices: [
    { id: 'ipod', name: 'iPod', platform: 'ios', order: 2, online: true, stats: { battery: null, charging: null, tempC: null, thermal: 'melting', fps: 'fast', mode: 'OTHER', uptimeS: 12, at: 5, stream: null } },
    { id: 'old', name: 'Old', order: 3, online: false, ip: '<b>1.2.3.4</b>', mac: 'not-a-mac' },
    { id: 'nested', online: true, stats: { battery: 7, stream: { level: 1, shown: 20 } } },
    null, 'x', { name: 'no id' },
  ] });
  assert.deepEqual(out[0].stats, { battery: null, charging: null, tempC: null, thermal: null, fps: null, mode: null, uptimeS: 12, at: 5 });
  assert.equal(out[0].stream, null);
  assert.deepEqual(out[1], { id: 'old', name: 'Old', platform: '', order: 3, online: false, ip: null, mac: null, chimes: true, stats: null, stream: null });
  assert.equal(out[2].stats.battery, 1);
  assert.deepEqual(out[2].stream, { level: 1, fps: null, shown: 20, late: null, dropped: null });
  assert.equal(out.length, 3);
  assert.deepEqual(readDevices({}), []);

  // Through the server: asked for with getState, refreshed on a timer, cleared when the host goes.
  const root = tmpDir();
  fs.mkdirSync(path.join(root, 'pictures'));
  fs.writeFileSync(path.join(root, 'pictures', 'a.png'), makePng());
  const host = new FakeHost();
  host.devices = [full];
  await host.listen();
  const app = createApp({
    dir: path.join(root, 'pictures'), port: 0, host: '127.0.0.1', hostPort: host.port, statsMs: 80,
    stateFile: path.join(root, 'state.json'), cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, rescanMs: 0, linkOptions: { backoff: () => 25 },
  });
  const { port } = await app.start();
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  const status = async () => (await request(port, { path: '/api/status' })).json;
  let s = await waitFor(async () => { const v = await status(); return v.devices.length ? v : null; }, { what: 'devices' });
  assert.deepEqual(s.devices, [expected]);
  host.devices = [{ ...full, stats: { ...full.stats, tempC: 51 } }];
  s = await waitFor(async () => { const v = await status(); return v.devices[0] && v.devices[0].stats.tempC === 51 ? v : null; }, { what: 'refreshed stats' });
  assert.ok(host.lines.filter((l) => l.type === 'getState').length >= 2, 'the feed keeps asking');
  assert.equal(host.setImages.length, 1, 'refreshing stats never re-sends the picture');
  const html = (await request(port, { path: '/' })).body.toString();
  assert.ok(html.includes('id="devicesBody"'));
  await host.close();
  s = await waitFor(async () => { const v = await status(); return v.host.connected ? null : v; }, { what: 'host down' });
  assert.deepEqual(s.devices, []);
});
