'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { readCameras, setCameras, validateCameras } = require('../lib/wall');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

test('validateCameras, setCameras and readCameras', () => {
  assert.deepEqual(validateCameras({ on: true }), { message: { type: 'setCameras', on: true } });
  assert.deepEqual(validateCameras({ on: false }), { message: { type: 'setCameras', on: false } });
  const bad = [{}, null, [], 'on', true, { on: 'true' }, { on: 1 }, { on: 0 }, { on: null }, { on: true, extra: 1 }, { type: 'setImage' }];
  for (const b of bad) assert.equal(typeof validateCameras(b).error, 'string', JSON.stringify(b));

  assert.deepEqual(setCameras(true), { type: 'setCameras', on: true });
  assert.deepEqual(setCameras(false), { type: 'setCameras', on: false });
  assert.deepEqual(setCameras('yes'), { type: 'setCameras', on: false });

  assert.equal(readCameras({ cameras: true }), true);
  assert.equal(readCameras({ cameras: false }), false);
  assert.equal(readCameras({}), false, 'missing -> false');
  for (const v of ['true', 1, null, {}]) assert.equal(readCameras({ cameras: v }), false, JSON.stringify(v));
  assert.equal(readCameras(null), false);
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
    request(port, { method: 'POST', path: p, headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) });
  const status = async () => (await request(port, { path: '/api/status' })).json;
  const until = (fn, what) => waitFor(async () => fn(await status()), { what });
  return { host, port, post, status, until };
}

test('/api/cameras sends setCameras and the status reflects the host', async (t) => {
  const c = await setup(t, (h) => { h.cameras = false; });
  let s = await c.until((st) => st.host.connected && st.cameras === false && st, 'cameras in status');
  assert.equal(s.cameras, false);

  assert.equal((await c.post('/api/cameras', { on: true })).status, 200);
  s = await c.until((st) => st.cameras === true && st, 'cameras on');
  assert.equal((await c.post('/api/cameras', { on: false })).status, 200);
  s = await c.until((st) => st.cameras === false && st, 'cameras off');
  const sent = () => c.host.lines.filter((l) => l.type === 'setCameras');
  assert.deepEqual(sent(), [{ type: 'setCameras', on: true }, { type: 'setCameras', on: false }]);

  for (const body of [{}, { on: 'true' }, { on: 1 }, { on: null }, { on: true, extra: 1 }, [true]]) {
    const r = await c.post('/api/cameras', body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
  }
  assert.equal((await request(c.port, { path: '/api/cameras' })).status, 405);
  assert.equal((await c.post('/api/cameras', { on: true }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/cameras', { on: true }, { 'Sec-Fetch-Site': 'cross-site' })).status, 403);
  assert.equal((await c.post('/api/cameras', { on: true }, { Host: 'evil.example' })).status, 403);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(sent().length, 2, 'nothing invalid or foreign reached the host');

  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  assert.equal((await c.post('/api/cameras', { on: true })).status, 503);
  assert.equal((await c.status()).cameras, null);
});

test('a host that does not report cameras: off', async (t) => {
  const c = await setup(t);
  const s = await c.until((st) => st.host.connected && st.wall && st, 'state');
  assert.equal(s.cameras, false);
});

test('the page has the cameras switch', async (t) => {
  const c = await setup(t);
  const html = (await request(c.port, { path: '/' })).body.toString();
  assert.ok(html.includes('<label class="switch" title="Turn the front cameras of every frame on or off"><input id="camerasOn" type="checkbox">'));
  assert.ok(html.includes("'/api/cameras'"));
  assert.match(html, /off: 0x3a424c/);
});
