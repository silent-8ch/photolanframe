'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { readAudioState, validateAudio } = require('../lib/wall');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

test('validateAudio and readAudioState', () => {
  assert.deepEqual(validateAudio({ enabled: false }), { message: { type: 'setAudio', enabled: false } });
  assert.deepEqual(validateAudio({ volume: 0.35 }), { message: { type: 'setAudio', volume: 0.35 } });
  assert.deepEqual(validateAudio({ enabled: true, volume: 1 }), { message: { type: 'setAudio', enabled: true, volume: 1 } });
  assert.ok(validateAudio({ volume: 0 }).message);
  const bad = [{}, null, [], 'on', { enabled: 'yes' }, { enabled: 1 }, { volume: '0.5' }, { volume: -0.1 }, { volume: 1.01 }, { volume: 80 },
    { volume: NaN }, { volume: null }, { volume: 0.5, url: 'http://x' }, { type: 'setImage' }, { mute: true }];
  for (const b of bad) assert.equal(typeof validateAudio(b).error, 'string', JSON.stringify(b));

  assert.deepEqual(readAudioState({ audio: { enabled: false, volume: 0.8 } }), { enabled: false, volume: 0.8 });
  assert.deepEqual(readAudioState({ audio: { volume: 7 } }), { enabled: true, volume: 1 });
  assert.equal(readAudioState({}), null);
  assert.equal(readAudioState({ audio: null }), null);
  assert.equal(readAudioState({ audio: 'loud' }), null);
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

test('/api/audio sends setAudio and the status reflects the host', async (t) => {
  const c = await setup(t, (h) => { h.audio = { enabled: true, volume: 0.8 }; });
  let s = await c.until((st) => st.audio && st, 'audio in status');
  assert.deepEqual(s.audio, { enabled: true, volume: 0.8 });

  assert.equal((await c.post('/api/audio', { volume: 0.25 })).status, 200);
  assert.equal((await c.post('/api/audio', { enabled: false })).status, 200);
  s = await c.until((st) => st.audio && st.audio.enabled === false && st, 'muted');
  assert.deepEqual(s.audio, { enabled: false, volume: 0.25 });
  const sent = () => c.host.lines.filter((l) => l.type === 'setAudio');
  assert.deepEqual(sent(), [{ type: 'setAudio', volume: 0.25 }, { type: 'setAudio', enabled: false }]);

  for (const body of [{}, { volume: 2 }, { volume: -1 }, { volume: '0.5' }, { enabled: 'no' }, { volume: 0.5, extra: 1 }]) {
    const r = await c.post('/api/audio', body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
  }
  assert.equal((await request(c.port, { path: '/api/audio' })).status, 405);
  assert.equal((await c.post('/api/audio', { volume: 0.5 }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/audio', { volume: 0.5 }, { 'Sec-Fetch-Site': 'cross-site' })).status, 403);
  assert.equal((await c.post('/api/audio', { volume: 0.5 }, { Host: 'evil.example' })).status, 403);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(sent().length, 2, 'nothing invalid or foreign reached the host');

  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  assert.equal((await c.post('/api/audio', { volume: 0.5 })).status, 503);
  assert.equal((await c.status()).audio, null);
});

test('a host without sound reports no audio; the page has the controls', async (t) => {
  const c = await setup(t);
  const s = await c.until((st) => st.wall && st, 'wall state');
  assert.equal(s.audio, null);
  const html = (await request(c.port, { path: '/' })).body.toString();
  for (const id of ['soundOn', 'volume', 'soundNote']) assert.ok(html.includes(`id="${id}"`), id);
  assert.ok(html.includes('/api/audio'));
});

// ---------------------------------------------------------------- video seeking

const { validateSeek } = require('../lib/wall');
const { makeMp4 } = require('../support/fakes');

test('validateSeek', () => {
  assert.deepEqual(validateSeek({ positionMs: 0 }), { message: { type: 'seekVideo', positionMs: 0 } });
  assert.deepEqual(validateSeek({ positionMs: 12345.6 }), { message: { type: 'seekVideo', positionMs: 12346 } });
  for (const b of [{}, null, [], { positionMs: -1 }, { positionMs: '5' }, { positionMs: NaN }, { positionMs: Infinity }, { positionMs: 1e12 }, { position: 5 }]) {
    assert.equal(typeof validateSeek(b).error, 'string', JSON.stringify(b));
  }
});

async function videoSetup(t, { skew = 0, durationMs = 60000 } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'a.png'), makePng());
  fs.writeFileSync(path.join(dir, 'clip.mp4'), makeMp4());
  fs.writeFileSync(path.join(root, 'state.json'), JSON.stringify({ shuffle: false, interval: 30 }));
  const host = new FakeHost();
  host.reportClock = true;
  host.clockSkewMs = skew;
  host.videoDurationMs = durationMs;
  await host.listen();
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port,
    stateFile: path.join(root, 'state.json'), cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, probeDuration: async () => null,
    rescanMs: 0, linkOptions: { backoff: () => 25, pingMs: 50 },
  });
  const { port } = await app.start();
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  const post = (p, body, headers = {}) =>
    request(port, { method: 'POST', path: p, headers: { 'Content-Type': 'application/json', ...headers }, body: body === undefined ? undefined : JSON.stringify(body) });
  const status = async () => (await request(port, { path: '/api/status' })).json;
  const until = (fn, what) => waitFor(async () => fn(await status()), { what });
  const showing = (key) => until((s) => s.current === key && s.showing && s, `${key} on the wall`);
  return { host, port, post, status, until, showing };
}

test('/api/seek sends seekVideo; the advance time follows the new image.at', async (t) => {
  const SKEW = 5 * 60 * 1000; // the host's clock is five minutes ahead of ours
  const c = await videoSetup(t, { skew: SKEW });
  await c.showing('a.png');
  assert.equal((await c.post('/api/seek', { positionMs: 1000 })).status, 409, 'not a video');

  await c.post('/api/next');
  let s = await c.showing('clip.mp4');
  assert.equal(s.hostImage.kind, 'video');
  assert.equal(s.hostImage.durationMs, 60000);
  assert.ok(Math.abs(s.hostNow - (Date.now() + SKEW)) < 500, "status carries the host's clock");
  // Ends at image.at + durationMs (at is 2 s ahead); the next picture is asked for 3.5 s before that:
  // the host's 2 s lead and the 1.5 s transition.
  const near = (actual, expected) => Math.abs(actual - expected) < 700;
  assert.ok(near(s.nextAt - s.now, 2000 + 60000 - 3500), `first wait ${s.nextAt - s.now}`);
  assert.ok(near(s.hostImage.at + s.hostImage.durationMs - 3500 - s.hostNow, s.nextAt - s.now), 'computed on the host clock');

  // Forward to 50 s: about 10 s of video left.
  let r = await c.post('/api/seek', { positionMs: 50000 });
  assert.equal(r.status, 200);
  s = await c.until((st) => near(st.nextAt - st.now, 250 + 10000 - 3500) && st, 'advance moved earlier');
  assert.deepEqual(c.host.lines.filter((l) => l.type === 'seekVideo'), [{ type: 'seekVideo', positionMs: 50000 }]);
  assert.equal(s.current, 'clip.mp4');
  assert.equal(s.hostImage.rev, 2, 'same picture, no new revision');

  // Back to 5 s: the wait grows again.
  await c.post('/api/seek', { positionMs: 5000.4 });
  s = await c.until((st) => near(st.nextAt - st.now, 250 + 55000 - 3500) && st, 'advance moved later');
  assert.equal(c.host.lines.filter((l) => l.type === 'seekVideo')[1].positionMs, 5000);
  assert.equal(c.host.setImages.length, 2, 'seeking never re-sends the picture');

  for (const body of [{}, { positionMs: -5 }, { positionMs: 'half' }, { positionMs: null }, { positionMs: 1e13 }]) {
    assert.equal((await c.post('/api/seek', body)).status, 400, JSON.stringify(body));
  }
  assert.equal((await request(c.port, { path: '/api/seek' })).status, 405);
  assert.equal((await c.post('/api/seek', { positionMs: 1 }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/seek', { positionMs: 1 }, { Host: 'evil.example' })).status, 403);
  assert.equal(c.host.lines.filter((l) => l.type === 'seekVideo').length, 2);

  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  assert.equal((await c.post('/api/seek', { positionMs: 1 })).status, 503);
  assert.equal((await c.status()).hostNow, null);
});

test('seeking to the end moves on at once', async (t) => {
  const c = await videoSetup(t, { durationMs: 30000 });
  await c.showing('a.png');
  await c.post('/api/next');
  await c.showing('clip.mp4');
  const started = Date.now();
  await c.post('/api/seek', { positionMs: 30000 });
  await c.showing('a.png');
  const took = Date.now() - started;
  assert.ok(took < 2500, `advanced ${took} ms after seeking to the end`);
  const html = (await request(c.port, { path: '/' })).body.toString();
  for (const id of ['timeline', 'seek', 'seekBack', 'seekFwd', 'seekLabel']) assert.ok(html.includes(`id="${id}"`), id);
  assert.ok(html.includes('/api/seek'));
});
