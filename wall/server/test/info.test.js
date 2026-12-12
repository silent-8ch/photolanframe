'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { readInfoState, validateInfo, validateInfoShow } = require('../lib/wall');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

const DEFAULTS = { on: false, everySec: 300, pageSec: 20, mapEverySec: 1200, lat: null, lon: null, zoom: 12, hasKey: false, weather: 'off', traffic: 'off' };
const KEY = 'AIzaSyD-ExampleKey_0123456789abcdefghijk';

test('validateInfo: every field alone and all together', () => {
  assert.deepEqual(validateInfo({ on: true }), { message: { type: 'setInfo', on: true } });
  assert.deepEqual(validateInfo({ on: false }), { message: { type: 'setInfo', on: false } });
  assert.deepEqual(validateInfo({ on: true, everySec: 600, pageSec: 15, lat: 40.7128, lon: -74.006, zoom: 11, key: KEY }), {
    message: { type: 'setInfo', on: true, everySec: 600, pageSec: 15, lat: 40.7128, lon: -74.006, zoom: 11, key: KEY },
  });
  for (const body of [null, undefined, [], 'on', 5, {}]) assert.equal(typeof validateInfo(body).error, 'string', JSON.stringify(body));
  for (const v of ['true', 1, 0, null]) assert.match(validateInfo({ on: v }).error, /^on must be/);
});

test('validateInfo: the limits of everySec, pageSec and zoom', () => {
  const limits = { everySec: [60, 86400], pageSec: [5, 300], mapEverySec: [60, 86400], zoom: [3, 18] };
  for (const [field, [lo, hi]] of Object.entries(limits)) {
    for (const v of [lo, hi, lo + 1]) assert.deepEqual(validateInfo({ [field]: v }), { message: { type: 'setInfo', [field]: v } }, `${field} ${v}`);
    for (const v of [lo - 1, hi + 1, lo + 0.5, -lo, String(lo), null, NaN, Infinity, true, [lo]]) {
      const r = validateInfo({ [field]: v });
      assert.ok(r.error && r.error.startsWith(`${field} must be a whole number`) && r.error.includes(`${lo} to ${hi}`), `${field} ${String(v)}: ${r.error}`);
    }
  }
});

test('validateInfo: lat and lon are numbers in range, or null', () => {
  for (const [field, limit] of [['lat', 90], ['lon', 180]]) {
    for (const v of [-limit, limit, 0, 12.345678, null]) {
      assert.deepEqual(validateInfo({ [field]: v }), { message: { type: 'setInfo', [field]: v } }, `${field} ${v}`);
    }
    for (const v of [-limit - 0.001, limit + 0.001, '12', NaN, Infinity, true, [1], {}]) {
      const r = validateInfo({ [field]: v });
      assert.ok(r.error && r.error.startsWith(`${field} must be a number`), `${field} ${String(v)}: ${r.error}`);
    }
  }
  assert.deepEqual(validateInfo({ lat: null, lon: null }), { message: { type: 'setInfo', lat: null, lon: null } });
  assert.equal(typeof validateInfo({ lat: 91, lon: 0 }).error, 'string');
});

test('validateInfo: the key is letters, digits, _ and -, at most 128, or "" to remove it', () => {
  assert.deepEqual(validateInfo({ key: KEY }), { message: { type: 'setInfo', key: KEY } });
  assert.deepEqual(validateInfo({ key: '' }), { message: { type: 'setInfo', key: '' } });
  assert.deepEqual(validateInfo({ key: 'a'.repeat(128) }).message.key, 'a'.repeat(128));
  const bad = ['a'.repeat(129), 'has space', 'semi;colon', 'q?key=1', 'new\nline', 'pct%20', 'dot.dot', 'ünï', ' ' + KEY, 12345, null, true, [KEY], { k: KEY }];
  for (const key of bad) assert.equal(typeof validateInfo({ key }).error, 'string', JSON.stringify(key));
});

test('validateInfo: unknown fields are refused, and no error ever repeats the key', () => {
  for (const field of ['hasKey', 'weather', 'traffic', 'type', 'url', 'apiKey', '__proto__x']) {
    assert.match(validateInfo({ on: true, [field]: 1 }).error, /^unknown info setting/, field);
  }
  assert.ok(validateInfo({ ['x'.repeat(500)]: 1 }).error.length < 80, 'a long field name is cut');
  const secret = 'S3cretKey_abc-DEF';
  const attempts = [
    { key: secret + ' ' }, { key: secret + '!' }, { key: secret.repeat(10) }, { key: [secret] }, { key: { secret } },
    { key: secret, on: 'yes' }, { key: secret, everySec: 1 }, { key: secret, pageSec: 1 }, { key: secret, zoom: 99 },
    { key: secret, lat: 999 }, { key: secret, lon: 'x' }, { key: secret, nope: 1 }, { on: 'yes', key: secret },
    { key: secret, everySec: secret }, { key: secret, lat: secret },
  ];
  for (const body of attempts) {
    const r = validateInfo(body);
    assert.equal(typeof r.error, 'string', JSON.stringify(Object.keys(body)));
    assert.ok(!r.error.includes('S3cret'), r.error);
  }
});

test('readInfoState: tidied, null when the host has none, never a key', () => {
  for (const msg of [{}, { info: null }, { info: 'on' }, { info: [] }, { info: 5 }, null, undefined]) assert.equal(readInfoState(msg), null);
  assert.deepEqual(readInfoState({ info: {} }), DEFAULTS);
  const full = { on: true, everySec: 900, pageSec: 30, mapEverySec: 600, lat: 47.6062, lon: -122.3321, zoom: 13, hasKey: true, weather: 'ok', traffic: 'waiting' };
  assert.deepEqual(readInfoState({ info: full }), full);
  assert.deepEqual(readInfoState({ info: { ...full, traffic: 'failed', weather: 'failed' } }), { ...full, traffic: 'failed', weather: 'failed' });
  // Junk from a host: defaults, clamps, and nothing it did not ask for (a key least of all).
  assert.deepEqual(
    readInfoState({ info: { on: 'yes', everySec: 5, pageSec: 1e6, lat: 200, lon: '3', zoom: 12.4, hasKey: 1, weather: 'sunny', traffic: null, key: 'leaked', extra: 1 } }),
    { ...DEFAULTS, everySec: 60, pageSec: 300, zoom: 12 },
  );
  assert.deepEqual(readInfoState({ info: { everySec: '300', pageSec: null, zoom: 99 } }), { ...DEFAULTS, zoom: 18 });
});

async function setup(t, { desktop = true } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'a.png'), makePng());
  const host = new FakeHost();
  if (desktop) host.info = { ...DEFAULTS };
  await host.listen();
  const logs = [];
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port, log: (line) => logs.push(String(line)),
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
    request(port, { method: 'POST', path: p, headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) });
  const status = async () => (await request(port, { path: '/api/status' })).json;
  const until = (fn, what) => waitFor(async () => fn(await status()), { what });
  return { host, port, post, status, until, root, logs };
}

test('/api/info sends setInfo to the host; status has info without the key; cleared on disconnect', async (t) => {
  const c = await setup(t);
  let s = await c.until((st) => st.info && st, 'info state');
  assert.deepEqual(s.info, DEFAULTS);

  let r = await c.post('/api/info', { on: true, everySec: 600, pageSec: 15, lat: 40.7128, lon: -74.006, zoom: 11, key: KEY });
  assert.equal(r.status, 200);
  s = await c.until((st) => st.info && st.info.on && st, 'info on');
  assert.deepEqual(c.host.lines.filter((l) => l.type === 'setInfo'), [
    { type: 'setInfo', on: true, everySec: 600, pageSec: 15, lat: 40.7128, lon: -74.006, zoom: 11, key: KEY },
  ]);
  assert.equal(c.host.infoKey, KEY);
  assert.deepEqual(s.info, { ...DEFAULTS, on: true, everySec: 600, pageSec: 15, lat: 40.7128, lon: -74.006, zoom: 11, hasKey: true });

  // What the host reports about its fetches comes through.
  Object.assign(c.host.info, { weather: 'ok', traffic: 'failed' });
  c.host.broadcast(c.host.stateLine());
  s = await c.until((st) => st.info && st.info.weather === 'ok' && st, 'fetch states');
  assert.equal(s.info.traffic, 'failed');

  // Removing the key, and clearing the location.
  assert.equal((await c.post('/api/info', { key: '' })).status, 200);
  s = await c.until((st) => st.info && !st.info.hasKey && st, 'key removed');
  assert.equal(c.host.infoKey, '');
  assert.equal((await c.post('/api/info', { lat: null, lon: null })).status, 200);
  s = await c.until((st) => st.info && st.info.lat === null && st, 'location cleared');
  assert.equal(s.info.lon, null);

  // Refused: nothing reaches the host, and the answer does not repeat the key.
  const sent = c.host.lines.filter((l) => l.type === 'setInfo').length;
  const secret = 'S3cretKey_abc-DEF';
  for (const body of [{ key: secret + '!' }, { key: secret, zoom: 99 }, { key: secret, hasKey: true }, { everySec: 59 }, { pageSec: 301 }, { lat: 91 }, {}, []]) {
    r = await c.post('/api/info', body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
    assert.ok(!r.body.toString().includes('S3cret'), r.body.toString());
  }
  assert.equal((await c.post('/api/info', { on: false }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await request(c.port, { path: '/api/info' })).status, 405);
  assert.equal(c.host.lines.filter((l) => l.type === 'setInfo').length, sent);

  // The key is nowhere but on the host: not in status, the log or the feed's own state file.
  assert.equal((await c.post('/api/info', { key: KEY })).status, 200);
  await c.until((st) => st.info && st.info.hasKey, 'key stored again');
  const raw = (await request(c.port, { path: '/api/status' })).body.toString();
  assert.ok(!raw.includes(KEY));
  assert.ok(!c.logs.join('\n').includes(KEY) && !c.logs.join('\n').includes('S3cret'));
  const stateFile = path.join(c.root, 'state.json');
  if (fs.existsSync(stateFile)) assert.ok(!fs.readFileSync(stateFile, 'utf8').includes(KEY));

  await c.host.close();
  s = await c.until((st) => !st.host.connected && st, 'host down');
  assert.equal(s.info, null);
  assert.equal((await c.post('/api/info', { on: false })).status, 503);
});

test('a host without info pages: null in status, the page has the panel', async (t) => {
  const c = await setup(t, { desktop: false });
  const s = await c.until((st) => st.wall && st, 'state');
  assert.equal(s.info, null);
  const html = (await request(c.port, { path: '/' })).body.toString();
  for (const id of ['infoPanel', 'infoNote', 'infoBody', 'infoOn', 'infoEvery', 'infoPage', 'infoLat', 'infoLon', 'infoZoom', 'infoKey', 'infoKeyNote', 'infoKeyClear', 'infoSave', 'infoStatus']) {
    assert.ok(html.includes(`id="${id}"`), id);
  }
  assert.match(html, /id="infoKey" type="password"/);
  assert.ok(!/id="infoKey"[^>]*\bvalue=/.test(html), 'the key field is never pre-filled');
  assert.ok(html.includes("'/api/info'") && html.includes('it needs the Mac host'));
});

test('validateInfoShow: one of the three pages', () => {
  for (const page of ['clock', 'weather', 'traffic']) assert.deepEqual(validateInfoShow({ page }), { message: { type: 'showInfo', page } });
  for (const body of [null, [], 'clock', {}, { page: 'Clock' }, { page: 'picture' }, { page: 1 }, { page: null }, { page: ['clock'] }]) {
    assert.equal(typeof validateInfoShow(body).error, 'string', JSON.stringify(body));
  }
  // nothing else of the body is passed on
  assert.deepEqual(validateInfoShow({ page: 'clock', type: 'setImage', url: 'http://evil.example/x' }), { message: { type: 'showInfo', page: 'clock' } });
});

test('/api/info/show sends showInfo; refused for a host without info pages; the page has the buttons', async (t) => {
  const c = await setup(t);
  await c.until((st) => st.info && st, 'info state');
  for (const page of ['traffic', 'clock']) assert.equal((await c.post('/api/info/show', { page })).status, 200);
  await waitFor(() => c.host.shownInfo.length === 2, { what: 'showInfo at the host' });
  assert.deepEqual(c.host.shownInfo, ['traffic', 'clock']);
  assert.equal((await c.post('/api/info/show', { page: 'news' })).status, 400);
  assert.equal((await c.post('/api/info/show', {})).status, 400);
  assert.equal((await request(c.port, { path: '/api/info/show' })).status, 405);
  assert.equal((await request(c.port, { method: 'POST', path: '/api/info/show', headers: { 'Content-Type': 'application/json', Origin: 'http://evil.example' }, body: '{"page":"clock"}' })).status, 403);
  assert.deepEqual(c.host.shownInfo, ['traffic', 'clock']);
  const html = (await request(c.port, { path: '/' })).body.toString();
  for (const id of ['infoShowClock', 'infoShowWeather', 'infoShowTraffic']) assert.ok(html.includes(`id="${id}"`), id);
  assert.ok(html.includes("'/api/info/show'"));

  const phone = await setup(t, { desktop: false });
  await phone.until((st) => st.wall && st, 'state');
  assert.equal((await phone.post('/api/info/show', { page: 'clock' })).status, 409);
  assert.deepEqual(phone.host.shownInfo, []);
});
