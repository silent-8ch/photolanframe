'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { readChimes, readDevices, setChimes, setDeviceChimes, chimeNow, validateChimes, validateChimeNow, validateDeviceChimes } = require('../lib/wall');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

test('readChimes: defaults and sanitizing', () => {
  const def = { on: false, volume: 0.6 };
  assert.deepEqual(readChimes({}), def);
  assert.deepEqual(readChimes(null), def);
  assert.deepEqual(readChimes(undefined), def);
  for (const v of [null, true, 'on', 1, []]) assert.deepEqual(readChimes({ chimes: v }), def, JSON.stringify(v));
  assert.deepEqual(readChimes({ chimes: { on: true, volume: 0.25 } }), { on: true, volume: 0.25 });
  assert.deepEqual(readChimes({ chimes: { on: 'true', volume: '0.3' } }), def);
  assert.deepEqual(readChimes({ chimes: { on: 1 } }), def);
  assert.deepEqual(readChimes({ chimes: { on: true, volume: 2 } }), { on: true, volume: 1 });
  assert.deepEqual(readChimes({ chimes: { volume: -1 } }), { on: false, volume: 0 });
  assert.deepEqual(readChimes({ chimes: { volume: NaN } }), def);
  assert.deepEqual(readChimes({ chimes: { volume: Infinity } }), def);
  assert.deepEqual(readChimes({ chimes: { on: false, volume: 0 } }), { on: false, volume: 0 });
  const a = readChimes({});
  a.on = true;
  assert.deepEqual(readChimes({}), def, 'defaults are not shared');
});

test('setChimes and chimeNow', () => {
  assert.deepEqual(setChimes({ on: true }), { type: 'setChimes', on: true });
  assert.deepEqual(setChimes({ volume: 0.4 }), { type: 'setChimes', volume: 0.4 });
  assert.deepEqual(setChimes({ on: false, volume: 1 }), { type: 'setChimes', on: false, volume: 1 });
  assert.deepEqual(setChimes({ volume: 3 }), { type: 'setChimes', volume: 1 });
  assert.deepEqual(setChimes({ volume: -3 }), { type: 'setChimes', volume: 0 });
  assert.deepEqual(setChimes({ on: 'yes', volume: NaN }), { type: 'setChimes' });
  assert.deepEqual(setChimes(), { type: 'setChimes' });
  assert.deepEqual(chimeNow(), { type: 'chimeNow' });
});

test('validateChimes and validateChimeNow', () => {
  assert.deepEqual(validateChimes({ on: true }), { message: { type: 'setChimes', on: true } });
  assert.deepEqual(validateChimes({ on: false }), { message: { type: 'setChimes', on: false } });
  assert.deepEqual(validateChimes({ volume: 0 }), { message: { type: 'setChimes', volume: 0 } });
  assert.deepEqual(validateChimes({ volume: 1 }), { message: { type: 'setChimes', volume: 1 } });
  assert.deepEqual(validateChimes({ on: true, volume: 0.5 }), { message: { type: 'setChimes', on: true, volume: 0.5 } });
  const bad = [
    {}, null, [], 'on', true, 1,
    { on: 'true' }, { on: 1 }, { on: null },
    { volume: '0.5' }, { volume: -0.01 }, { volume: 1.01 }, { volume: null }, { volume: true },
    { on: true, extra: 1 }, { type: 'setImage' }, { on: true, volume: 2 },
  ];
  for (const b of bad) assert.equal(typeof validateChimes(b).error, 'string', JSON.stringify(b));
  // JSON cannot carry NaN or Infinity, but the validator still refuses them.
  assert.equal(typeof validateChimes({ volume: NaN }).error, 'string');
  assert.equal(typeof validateChimes({ volume: Infinity }).error, 'string');

  assert.deepEqual(validateChimeNow({}), { message: { type: 'chimeNow' } });
  assert.deepEqual(validateChimeNow(undefined), { message: { type: 'chimeNow' } });
  for (const b of [null, [], 'x', { on: true }, { type: 'chimeNow' }]) {
    assert.equal(typeof validateChimeNow(b).error, 'string', JSON.stringify(b));
  }
});

async function setup(t, hostSetup) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'a.png'), makePng());
  const host = new FakeHost();
  if (hostSetup) hostSetup(host);
  await host.listen();
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port,
    stateFile: path.join(root, 'state.json'), cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, rescanMs: 0, linkOptions: { backoff: () => 25 },
  });
  const { port } = await app.start();
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  const post = (p, body, headers = {}) =>
    request(port, {
      method: 'POST', path: p, headers: { 'Content-Type': 'application/json', ...headers },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  const status = async () => (await request(port, { path: '/api/status' })).json;
  const until = (fn, what) => waitFor(async () => fn(await status()), { what });
  return { host, port, post, status, until };
}

test('/api/chimes sends setChimes and the status reflects the host', async (t) => {
  const c = await setup(t, (h) => { h.chimes = { on: false, volume: 0.6 }; });
  let s = await c.until((st) => st.host.connected && st.chimes && st, 'chimes in status');
  assert.deepEqual(s.chimes, { on: false, volume: 0.6 });

  assert.equal((await c.post('/api/chimes', { on: true })).status, 200);
  s = await c.until((st) => st.chimes.on === true && st, 'chimes on');
  assert.equal((await c.post('/api/chimes', { volume: 0.25 })).status, 200);
  s = await c.until((st) => st.chimes.volume === 0.25 && st, 'chime volume');
  assert.deepEqual(s.chimes, { on: true, volume: 0.25 });
  assert.equal((await c.post('/api/chimes', { on: false, volume: 1 })).status, 200);
  s = await c.until((st) => st.chimes.on === false && st.chimes.volume === 1 && st, 'both');
  const sent = () => c.host.lines.filter((l) => l.type === 'setChimes');
  assert.deepEqual(sent(), [
    { type: 'setChimes', on: true },
    { type: 'setChimes', volume: 0.25 },
    { type: 'setChimes', on: false, volume: 1 },
  ]);

  for (const body of [{}, { on: 'true' }, { on: 1 }, { volume: 1.5 }, { volume: -1 }, { volume: '0.5' }, { on: true, extra: 1 }, [true]]) {
    const r = await c.post('/api/chimes', body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
  }
  assert.equal((await c.post('/api/chimes')).status, 400, 'empty body');
  assert.equal((await request(c.port, { path: '/api/chimes' })).status, 405);
  assert.equal((await c.post('/api/chimes', { on: true }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/chimes', { on: true }, { 'Sec-Fetch-Site': 'cross-site' })).status, 403);
  assert.equal((await c.post('/api/chimes', { on: true }, { Host: 'evil.example' })).status, 403);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(sent().length, 3, 'nothing invalid or foreign reached the host');

  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  assert.equal((await c.post('/api/chimes', { on: true })).status, 503);
  assert.equal((await c.status()).chimes, null);
});

test('/api/chime sends chimeNow', async (t) => {
  const c = await setup(t, (h) => { h.chimes = { on: false, volume: 0.6 }; });
  await c.until((st) => st.host.connected && st.chimes && st, 'connected');
  const sent = () => c.host.lines.filter((l) => l.type === 'chimeNow');

  const r = await c.post('/api/chime');
  assert.equal(r.status, 200);
  assert.ok(r.json.chimes, 'answered with the status');
  assert.equal((await c.post('/api/chime', {})).status, 200);
  await waitFor(() => sent().length === 2, { what: 'chimeNow x2' });
  assert.deepEqual(sent(), [{ type: 'chimeNow' }, { type: 'chimeNow' }]);
  assert.equal(c.host.chimeNows, 2);

  for (const body of [{ on: true }, { type: 'chimeNow' }, [1]]) {
    assert.equal((await c.post('/api/chime', body)).status, 400, JSON.stringify(body));
  }
  assert.equal((await request(c.port, { path: '/api/chime' })).status, 405);
  assert.equal((await c.post('/api/chime', {}, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/chime', {}, { 'Sec-Fetch-Site': 'cross-site' })).status, 403);
  assert.equal((await c.post('/api/chime', {}, { Host: 'evil.example' })).status, 403);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(sent().length, 2, 'nothing invalid or foreign reached the host');

  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  assert.equal((await c.post('/api/chime', {})).status, 503);
});

test('a host that does not report chimes: off at 0.6', async (t) => {
  const c = await setup(t);
  const s = await c.until((st) => st.host.connected && st.wall && st, 'state');
  assert.deepEqual(s.chimes, { on: false, volume: 0.6 });
});

test('a host with odd chimes is sanitized', async (t) => {
  const c = await setup(t, (h) => { h.chimes = { on: 'yes', volume: 7 }; });
  const s = await c.until((st) => st.host.connected && st.wall && st, 'state');
  assert.deepEqual(s.chimes, { on: false, volume: 1 });
});

test('the page has the chimes panel', async (t) => {
  const c = await setup(t);
  const html = (await request(c.port, { path: '/' })).body.toString();
  assert.ok(html.includes('<details class="panel" id="chimesPanel"'));
  assert.ok(html.includes('<input id="chimesOn" type="checkbox" disabled>'));
  assert.match(html, /<label class="switch"[^>]*><input id="chimesOn"/);
  assert.match(html, /<input id="chimesVolume" type="range" min="0" max="100"[^>]* disabled>/);
  assert.match(html, /<button id="chimeNow" type="button"[^>]* disabled>Chime now<\/button>/);
  assert.ok(html.includes('Westminster quarters every 15 minutes, day and night; each phone plays its own bells.'));
  assert.ok(html.includes("'/api/chimes'"));
  assert.ok(html.includes("'/api/chime'"));
  assert.match(html, /\$\('chimesVolume'\)\.addEventListener\('change'/);
});

test('readDevices: chimes defaults to true and is sanitized', () => {
  const read = (chimes) => readDevices({ devices: [{ id: 'p1', chimes }] })[0].chimes;
  assert.equal(readDevices({ devices: [{ id: 'p1' }] })[0].chimes, true, 'missing');
  assert.equal(read(true), true);
  assert.equal(read(false), false);
  for (const v of [null, 0, 1, 'false', 'no', [], {}]) assert.equal(read(v), true, JSON.stringify(v));
});

test('setDeviceChimes and validateDeviceChimes', () => {
  assert.deepEqual(setDeviceChimes('p1', false), { type: 'setDevice', id: 'p1', chimes: false });
  assert.deepEqual(setDeviceChimes('p1', true), { type: 'setDevice', id: 'p1', chimes: true });
  assert.deepEqual(setDeviceChimes('p1', 'yes'), { type: 'setDevice', id: 'p1', chimes: false });

  assert.deepEqual(validateDeviceChimes({ id: 'p1', on: false }), { message: { type: 'setDevice', id: 'p1', chimes: false } });
  assert.deepEqual(validateDeviceChimes({ id: 'x'.repeat(64), on: true }), { message: { type: 'setDevice', id: 'x'.repeat(64), chimes: true } });
  const bad = [
    {}, null, [], 'p1', true, 1,
    { id: 'p1' }, { on: true }, { id: '', on: true }, { id: 'x'.repeat(65), on: true }, { id: 5, on: true },
    { id: 'p1', on: 'false' }, { id: 'p1', on: 0 }, { id: 'p1', on: null },
    { id: 'p1', on: true, name: 'x' }, { id: 'p1', on: true, type: 'setImage' },
  ];
  for (const b of bad) assert.equal(typeof validateDeviceChimes(b).error, 'string', JSON.stringify(b));
});

test('/api/device-chimes sends setDevice and the status reflects the host', async (t) => {
  const c = await setup(t, (h) => {
    h.devices = [
      { id: 'p1', name: 'Pixel', platform: 'android', order: 1, online: true },
      { id: 'i1', name: 'iPhone', platform: 'ios', order: 2, online: true, chimes: true },
    ];
  });
  let s = await c.until((st) => st.host.connected && st.devices.length === 2 && st, 'devices in status');
  assert.deepEqual(s.devices.map((d) => [d.id, d.chimes]), [['p1', true], ['i1', true]]);

  assert.equal((await c.post('/api/device-chimes', { id: 'p1', on: false })).status, 200);
  s = await c.until((st) => st.devices.find((d) => d.id === 'p1').chimes === false && st, 'p1 muted');
  assert.equal(s.devices.find((d) => d.id === 'i1').chimes, true);
  assert.equal((await c.post('/api/device-chimes', { id: 'p1', on: true })).status, 200);
  await c.until((st) => st.devices.find((d) => d.id === 'p1').chimes === true, 'p1 unmuted');
  const sent = () => c.host.lines.filter((l) => l.type === 'setDevice');
  assert.deepEqual(sent(), [
    { type: 'setDevice', id: 'p1', chimes: false },
    { type: 'setDevice', id: 'p1', chimes: true },
  ]);

  const unknown = await c.post('/api/device-chimes', { id: 'nope', on: false });
  assert.equal(unknown.status, 404);
  assert.equal(typeof unknown.json.error, 'string');
  for (const body of [{}, { id: 'p1' }, { on: true }, { id: 'p1', on: 'false' }, { id: '', on: true }, { id: 'x'.repeat(65), on: true }, { id: 'p1', on: true, extra: 1 }, [1]]) {
    const r = await c.post('/api/device-chimes', body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
  }
  assert.equal((await c.post('/api/device-chimes')).status, 400, 'empty body');
  assert.equal((await request(c.port, { path: '/api/device-chimes' })).status, 405);
  assert.equal((await c.post('/api/device-chimes', { id: 'p1', on: false }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/device-chimes', { id: 'p1', on: false }, { 'Sec-Fetch-Site': 'cross-site' })).status, 403);
  assert.equal((await c.post('/api/device-chimes', { id: 'p1', on: false }, { Host: 'evil.example' })).status, 403);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(sent().length, 2, 'nothing invalid, unknown or foreign reached the host');

  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  assert.equal((await c.post('/api/device-chimes', { id: 'p1', on: false })).status, 503);
});

test('the page has the per-device chime switch', async (t) => {
  const c = await setup(t);
  const html = (await request(c.port, { path: '/' })).body.toString();
  assert.ok(html.includes('<th>Stats age</th><th>Chime</th></tr></thead>'));
  assert.ok(html.includes("'/api/device-chimes'"));
  assert.ok(html.includes("d.platform === 'android' || d.platform === 'ios'"));
  assert.ok(html.includes("label.className = 'switch'"));
  assert.ok(html.includes('box.checked = d.chimes !== false'));
  // Network-supplied names are never rendered as HTML.
  const render = html.slice(html.indexOf('function renderDevices()'), html.indexOf('// ---- screen sharing'));
  assert.ok(render.length > 0);
  assert.ok(!render.includes('innerHTML'));
});
