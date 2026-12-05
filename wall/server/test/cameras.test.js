'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp, loadSettings } = require('../lib/app');
const { Slideshow } = require('../lib/slideshow');
const { setCameras, validateCameras } = require('../lib/wall');
const { FakeHost, fakeTimers, makeMp4, makePng, request, seededRandom, tmpDir, waitFor } = require('../support/fakes');

// ---------------------------------------------------------------- slideshow

/** A started slideshow on fake time; `events` lists pictures shown and 'cam+' / 'cam-' for turns. */
function make(options = {}, names = ['a.png', 'b.png', 'c.png']) {
  const timers = fakeTimers(1000);
  const events = [];
  const show = new Slideshow({ shuffle: false, cameras: true, timers, now: timers.now, random: seededRandom(7), ...options });
  show.on('show', (n) => events.push(n));
  show.on('cameras', (on) => events.push(on ? 'cam+' : 'cam-'));
  show.setPictures(names);
  show.start();
  return { show, timers, events };
}

/** Runs an ordered slideshow up to the start of its first camera turn (after c.png). */
function inTurn(options) {
  const c = make(options);
  c.timers.advance(180000);
  assert.equal(c.show.cameraTurn, true);
  assert.deepEqual(c.events, ['a.png', 'b.png', 'c.png', 'cam+']);
  c.events.length = 0;
  return c;
}

test('validateCameras and setCameras', () => {
  assert.deepEqual(validateCameras({ on: true }), { on: true });
  assert.deepEqual(validateCameras({ on: false }), { on: false });
  const bad = [{}, null, [], 'on', true, { on: 'true' }, { on: 1 }, { on: 0 }, { on: null }, { on: true, extra: 1 }, { type: 'setImage' }];
  for (const b of bad) assert.equal(typeof validateCameras(b).error, 'string', JSON.stringify(b));

  assert.deepEqual(setCameras(true), { type: 'setCameras', on: true });
  assert.deepEqual(setCameras(false), { type: 'setCameras', on: false });
  assert.deepEqual(setCameras('yes'), { type: 'setCameras', on: false });
});

test('camera turns are off by default', () => {
  const s = new Slideshow();
  assert.equal(s.cameras, false);
  assert.equal(s.cameraTurn, false);
  const { show, timers, events } = make({ cameras: false });
  timers.advance(60000 * 7);
  assert.deepEqual(events, ['a.png', 'b.png', 'c.png', 'a.png', 'b.png', 'c.png', 'a.png', 'b.png']);
  assert.equal(show.cameraTurn, false);
});

test('in order: one camera turn after the last picture of every round, for one interval', () => {
  const { show, timers, events } = make();
  timers.advance(120000);
  assert.deepEqual(events, ['a.png', 'b.png', 'c.png']);
  timers.advance(59999);
  assert.equal(show.cameraTurn, false);
  timers.advance(1);
  assert.deepEqual(events, ['a.png', 'b.png', 'c.png', 'cam+']);
  assert.equal(show.cameraTurn, true);
  assert.equal(show.current, 'c.png', 'the picture before the turn stays current');
  assert.equal(show.nextAt, timers.now() + 60000);
  assert.equal(timers.pending(), 1);
  timers.advance(59999);
  assert.equal(show.cameraTurn, true);
  timers.advance(1);
  assert.equal(show.cameraTurn, false);
  assert.deepEqual(events.slice(4), ['cam-', 'a.png'], 'off first, then the next picture');
  timers.advance(60000 * 4);
  assert.deepEqual(events.slice(6), ['b.png', 'c.png', 'cam+', 'cam-', 'a.png']);
  assert.equal(timers.pending(), 1);
});

test('a camera turn lasts the interval, not the hold of the video before it', () => {
  const { show, timers, events } = make();
  timers.advance(120000);
  show.setHold(5000); // c is a short video
  timers.advance(5000);
  assert.deepEqual(events.slice(3), ['cam+']);
  show.setHold(7000); // the host reports the video again; the turn keeps its own time
  assert.equal(show.nextAt, timers.now() + 60000);
  timers.advance(59999);
  assert.equal(show.cameraTurn, true);
  timers.advance(1);
  assert.deepEqual(events.slice(3), ['cam+', 'cam-', 'a.png']);
  assert.equal(show.holdMs, null);
});

test('shuffled: every round has exactly one camera turn, at a random place', () => {
  for (const seed of [1, 2, 3, 7, 42]) {
    const { timers, events } = make({ shuffle: true, random: seededRandom(seed) });
    const rounds = 40;
    timers.advance(60000 * rounds * 5);
    assert.ok(!events.join(' ').includes('cam+ cam- cam+'), 'never two turns in a row');
    const pictures = events.filter((e) => !e.startsWith('cam'));
    const places = new Set();
    for (let k = 0; k < rounds; k++) {
      assert.deepEqual(pictures.slice(3 * k, 3 * k + 3).sort(), ['a.png', 'b.png', 'c.png'], `round ${k} shows every picture once`);
    }
    // Turns begun before the n-th picture came up.
    const turnsBefore = (n) => {
      let seen = -1;
      let turns = 0;
      for (const e of events) {
        if (e === 'cam+') turns++;
        else if (e !== 'cam-' && ++seen === n) return turns;
      }
      throw new Error('ran out of events');
    };
    let before = 0;
    for (const [i, e] of events.entries()) {
      if (e === 'cam+') places.add(before % 3);
      else if (e !== 'cam-') before++;
      if (e === 'cam+' && i + 1 < events.length) assert.equal(events[i + 1], 'cam-');
    }
    for (let k = 0; k < rounds; k++) {
      // Round k's turn is over before round k + 1's first picture; only that round's own turn may precede it too.
      const n = turnsBefore(3 * (k + 1));
      assert.ok(n === k + 1 || n === k + 2, `seed ${seed}: ${n} turns before round ${k + 1}`);
    }
    assert.ok(places.size > 1, 'not always at the same place');
  }
});

test('switching cameras on in the middle of a shuffled round still gives that round its turn', () => {
  const { show, timers, events } = make({ shuffle: true, cameras: false }, ['a.png', 'b.png', 'c.png', 'd.png', 'e.png']);
  timers.advance(60000);
  show.setCameras(true);
  timers.advance(60000 * 5);
  assert.equal(events.filter((e) => e === 'cam+').length, 1);
  assert.equal(events.filter((e) => !e.startsWith('cam')).length, 6);
});

test('turns are begun by the timer only: stepping by hand skips them', () => {
  const { show, events } = make();
  for (let i = 0; i < 7; i++) show.next();
  assert.deepEqual(events, ['a.png', 'b.png', 'c.png', 'a.png', 'b.png', 'c.png', 'a.png', 'b.png']);
  const s = make({ shuffle: true });
  for (let i = 0; i < 30; i++) s.show.next();
  assert.ok(!s.events.includes('cam+'));
  assert.equal(s.show.cameraTurn, false);
});

test('next during a camera turn ends it and shows the next picture', () => {
  const { show, timers, events } = inTurn();
  timers.advance(20000);
  assert.equal(show.next(), 'a.png');
  assert.deepEqual(events, ['cam-', 'a.png']);
  assert.equal(show.cameraTurn, false);
  assert.equal(show.nextAt, timers.now() + 60000, 'a fresh wait');
  assert.equal(timers.pending(), 1);
  timers.advance(60000 * 3);
  assert.deepEqual(events, ['cam-', 'a.png', 'b.png', 'c.png', 'cam+'], 'the next round has its turn as usual');
});

test('previous during a camera turn ends it and goes back', () => {
  const { show, timers, events } = inTurn();
  assert.equal(show.prev(), 'b.png');
  assert.deepEqual(events, ['cam-', 'b.png']);
  assert.equal(show.cameraTurn, false);
  assert.equal(timers.pending(), 1);
  timers.advance(60000 * 2);
  assert.deepEqual(events, ['cam-', 'b.png', 'c.png', 'cam+']);
});

test('picking a picture during a camera turn ends it and shows the picture', () => {
  const { show, timers, events } = inTurn();
  assert.equal(show.show('b.png'), true);
  assert.deepEqual(events, ['cam-', 'b.png']);
  assert.equal(show.cameraTurn, false);
  assert.equal(timers.pending(), 1);
  // Even the picture that was up before the turn.
  const again = inTurn();
  assert.equal(again.show.show('c.png'), true);
  assert.deepEqual(again.events, ['cam-', 'c.png']);
});

test('pausing during a camera turn ends it; the round does not get a second turn', () => {
  const { show, timers, events } = inTurn();
  show.pause();
  assert.deepEqual(events, ['cam-']);
  assert.equal(show.cameraTurn, false);
  assert.equal(show.nextAt, null);
  assert.equal(timers.pending(), 0);
  timers.advance(600000);
  assert.deepEqual(events, ['cam-']);
  show.resume();
  timers.advance(60000);
  assert.deepEqual(events, ['cam-', 'a.png'], 'on to the next picture, not back to the cameras');
  timers.advance(60000 * 3);
  assert.deepEqual(events.slice(2), ['b.png', 'c.png', 'cam+']);
});

test('a shared screen during a camera turn ends it', () => {
  const { show, timers, events } = inTurn();
  show.suspend(true);
  assert.deepEqual(events, ['cam-']);
  assert.equal(show.cameraTurn, false);
  assert.equal(timers.pending(), 0);
  show.suspend(false);
  timers.advance(60000);
  assert.deepEqual(events, ['cam-', 'a.png']);
});

test('switching cameras off during a camera turn ends it and no more turns come', () => {
  const { show, timers, events } = inTurn();
  let changes = 0;
  show.on('change', () => changes++);
  show.setCameras(false);
  assert.deepEqual(events, ['cam-']);
  assert.equal(show.cameras, false);
  assert.equal(show.cameraTurn, false);
  assert.equal(changes, 1);
  assert.equal(show.nextAt, timers.now() + 60000);
  timers.advance(60000 * 7);
  assert.deepEqual(events, ['cam-', 'a.png', 'b.png', 'c.png', 'a.png', 'b.png', 'c.png', 'a.png']);
  show.setCameras(false);
  assert.equal(changes > 1, true);
  const shuffled = make({ shuffle: true });
  shuffled.show.setCameras(false);
  shuffled.timers.advance(60000 * 20);
  assert.ok(!shuffled.events.includes('cam+'));
});

test('endCameraTurn and stop end a turn; outside a turn they send nothing', () => {
  const a = inTurn();
  assert.equal(a.show.endCameraTurn(), true);
  assert.deepEqual(a.events, ['cam-']);
  assert.equal(a.show.endCameraTurn(), false);
  assert.equal(a.timers.pending(), 1);
  a.timers.advance(60000);
  assert.deepEqual(a.events, ['cam-', 'a.png']);

  const b = inTurn();
  b.show.stop();
  assert.deepEqual(b.events, ['cam-']);
  assert.equal(b.show.cameraTurn, false);
  assert.equal(b.timers.pending(), 0);
  b.show.stop();
  assert.deepEqual(b.events, ['cam-']);
});

test('a single picture takes turns with the cameras; without pictures there are no turns', () => {
  for (const shuffle of [false, true]) {
    const { show, timers, events } = make({ shuffle }, ['only.png']);
    timers.advance(60000 * 9);
    const text = events.join(' ');
    assert.ok(text.startsWith('only.png'));
    assert.ok(!text.includes('cam+ cam- cam+'), text);
    const turns = events.filter((e) => e === 'cam+').length;
    assert.ok(turns >= 3 && turns <= 5, `${turns} turns in 9 intervals (shuffle ${shuffle})`);
    assert.equal(show.current, 'only.png');
    assert.equal(timers.pending(), 1);
    show.setCameras(false);
    assert.equal(show.cameraTurn, false);
    assert.equal(timers.pending(), 0, 'a single picture alone needs no timer');
  }

  const none = make({}, []);
  none.timers.advance(600000);
  assert.deepEqual(none.events, []);
  assert.equal(none.timers.pending(), 0);
  assert.equal(none.show.next(), null);
  assert.equal(none.show.cameraTurn, false);
});

test('the pictures going away during a camera turn ends it', () => {
  const { show, timers, events } = inTurn();
  show.setPictures([]);
  assert.deepEqual(events, ['cam-']);
  assert.equal(show.cameraTurn, false);
  assert.equal(timers.pending(), 0);
  timers.advance(600000);
  assert.deepEqual(events, ['cam-']);

  // Losing only the picture before the turn moves on as it would otherwise.
  const b = inTurn();
  b.show.setPictures(['a.png', 'b.png']);
  assert.deepEqual(b.events, ['cam-', 'a.png']);
  assert.equal(b.timers.pending(), 1);
});

// ---------------------------------------------------------------- the feed

/** The feed on fake time (interval 3 s, in order, a.png and b.png) against a fake host. */
async function setup(t, { state = {}, pictures = ['a.png', 'b.png'], hostSetup } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  for (const n of pictures) fs.writeFileSync(path.join(dir, n), makePng());
  const stateFile = path.join(root, 'state.json');
  fs.writeFileSync(stateFile, JSON.stringify({ shuffle: false, interval: 3, ...state }));
  const host = new FakeHost();
  if (hostSetup) hostSetup(host);
  await host.listen();
  const timers = fakeTimers(Date.now());
  const options = {
    dir, port: 0, host: '127.0.0.1', hostPort: host.port, stateFile, cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, rescanMs: 0, statsMs: 0, watch: false,
    timers, now: timers.now,
    // The link keeps real time, so that long jumps of the fake clock do not look like a silent host.
    linkOptions: { backoff: () => 25, timers: { setTimeout, clearTimeout } },
  };
  const c = { root, dir, stateFile, host, timers, options, app: createApp(options) };
  c.port = (await c.app.start()).port;
  t.after(async () => {
    await c.app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  c.post = (p, body, headers = {}) =>
    request(c.port, { method: 'POST', path: p, headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) });
  c.status = async () => (await request(c.port, { path: '/api/status' })).json;
  c.until = (fn, what) => waitFor(async () => fn(await c.status()), { what });
  c.saved = () => JSON.parse(fs.readFileSync(stateFile, 'utf8'));
  /** What the host was told about pictures and cameras, in order. */
  c.told = () =>
    host.lines
      .filter((l) => l.type === 'setCameras' || l.type === 'setImage')
      .map((l) => (l.type === 'setCameras' ? (l.on ? 'cam+' : 'cam-') : decodeURIComponent(l.url.replace(/^.*\/img\//, '').replace(/\?.*$/, ''))));
  c.toldIs = (expected, what) => waitFor(() => c.told().length >= expected.length, { what }).then(() => assert.deepEqual(c.told(), expected, what));
  /** Brings the wall to a.png, then b.png, then into the round's camera turn. */
  c.intoTurn = async () => {
    await c.until((s) => s.host.connected && s.showing && s.current === 'a.png', 'a.png on the wall');
    timers.advance(3000);
    await c.until((s) => s.showing && s.current === 'b.png', 'b.png on the wall');
    timers.advance(3000);
    const s = await c.status();
    assert.equal(s.cameraTurn, true);
    await c.toldIs(['cam-', 'a.png', 'b.png', 'cam+'], 'the turn has begun');
    return s;
  };
  return c;
}

test('feed: the setting is off by default, set by /api/cameras and persisted', async (t) => {
  const c = await setup(t);
  let s = await c.until((st) => st.host.connected && st.showing && st, 'connected');
  assert.equal(s.cameras, false);
  assert.equal(s.cameraTurn, false);
  assert.equal(c.saved().cameras, undefined, 'the default is not written');
  await c.toldIs(['cam-', 'a.png'], 'cameras off on connecting, then the picture');

  let r = await c.post('/api/cameras', { on: true });
  assert.equal(r.status, 200);
  assert.equal(r.json.cameras, true);
  assert.equal(r.json.cameraTurn, false);
  assert.equal(c.saved().cameras, true);
  assert.deepEqual(loadSettings(c.stateFile).cameras, true);

  for (const body of [{}, { on: 'true' }, { on: 1 }, { on: null }, { on: true, extra: 1 }, [true]]) {
    r = await c.post('/api/cameras', body);
    assert.equal(r.status, 400, JSON.stringify(body));
    assert.equal(typeof r.json.error, 'string');
  }
  assert.equal((await request(c.port, { path: '/api/cameras' })).status, 405);
  assert.equal((await c.post('/api/cameras', { on: false }, { Origin: 'http://evil.example' })).status, 403);
  assert.equal((await c.post('/api/cameras', { on: false }, { 'Sec-Fetch-Site': 'cross-site' })).status, 403);
  assert.equal((await c.post('/api/cameras', { on: false }, { Host: 'evil.example' })).status, 403);
  assert.equal((await c.status()).cameras, true, 'nothing invalid or foreign changed it');

  // The setting itself is not sent to the wall.
  await new Promise((res) => setTimeout(res, 50));
  assert.deepEqual(c.told(), ['cam-', 'a.png']);

  // It is the feed's own: it can be changed without a wall, and survives a restart.
  await c.app.stop();
  await c.host.close();
  c.app = createApp({ ...c.options, host: '127.0.0.1', hostPort: 1 });
  c.port = (await c.app.start()).port;
  s = await c.status();
  assert.equal(s.host.connected, false);
  assert.equal(s.cameras, true);
  r = await c.post('/api/cameras', { on: false });
  assert.equal(r.status, 200);
  assert.equal(r.json.cameras, false);
  assert.equal(c.saved().cameras, undefined);
  assert.equal(loadSettings(c.stateFile).cameras, undefined);
});

test('feed: a camera turn sends setCameras true, then false and the next picture', async (t) => {
  const c = await setup(t, { state: { cameras: true } });
  let s = await c.intoTurn();
  assert.equal(s.cameras, true);
  assert.equal(s.current, 'b.png');
  assert.equal(s.nextAt, c.timers.now() + 3000);
  await waitFor(() => c.host.cameras === true, { what: 'the wall on its cameras' });

  c.timers.advance(2999);
  assert.equal((await c.status()).cameraTurn, true);
  c.timers.advance(1);
  s = await c.until((st) => st.showing && st.current === 'a.png' && st, 'a.png after the turn');
  assert.equal(s.cameraTurn, false);
  await c.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-', 'a.png'], 'cameras off before the next picture');
  assert.equal(c.host.cameras, false);

  // The next round has its turn too.
  c.timers.advance(3000);
  await c.until((st) => st.showing && st.current === 'b.png', 'b.png again');
  c.timers.advance(3000);
  assert.equal((await c.status()).cameraTurn, true);
  await c.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-', 'a.png', 'b.png', 'cam+'], 'second round');
});

test('feed: next, previous and picking a picture end a camera turn first', async (t) => {
  for (const [what, act, lands] of [
    ['next', (c) => c.post('/api/next', {}), 'a.png'],
    ['previous', (c) => c.post('/api/prev', {}), 'a.png'],
    ['show', (c) => c.post('/api/show', { name: 'a.png' }), 'a.png'],
  ]) {
    const c = await setup(t, { state: { cameras: true } });
    await c.intoTurn();
    const r = await act(c);
    assert.equal(r.status, 200, what);
    assert.equal(r.json.cameraTurn, false, what);
    assert.equal(r.json.current, lands, what);
    await c.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-', lands], what);
    await waitFor(() => c.host.cameras === false, { what: `${what}: wall off its cameras` });
  }
});

test('feed: a swipe on a frame ends a camera turn', async (t) => {
  const c = await setup(t, { state: { cameras: true } });
  await c.intoTurn();
  c.host.broadcast(JSON.stringify({ type: 'nav', dir: 1 }) + '\n');
  await c.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-', 'a.png'], 'swipe');
  assert.equal((await c.status()).cameraTurn, false);
});

test('feed: pausing and switching the setting off end a camera turn', async (t) => {
  const a = await setup(t, { state: { cameras: true } });
  await a.intoTurn();
  let r = await a.post('/api/pause', {});
  assert.equal(r.json.cameraTurn, false);
  assert.equal(r.json.settings.paused, true);
  assert.equal(r.json.nextAt, null);
  await a.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-'], 'pause');
  a.timers.advance(60000);
  assert.equal((await a.status()).cameraTurn, false);
  assert.equal(a.told().length, 5);

  const b = await setup(t, { state: { cameras: true } });
  await b.intoTurn();
  r = await b.post('/api/cameras', { on: false });
  assert.equal(r.json.cameras, false);
  assert.equal(r.json.cameraTurn, false);
  await b.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-'], 'setting off');
  // The slideshow carries on without turns.
  b.timers.advance(3000);
  await b.until((s) => s.showing && s.current === 'a.png', 'a.png');
  b.timers.advance(3000);
  await b.until((s) => s.showing && s.current === 'b.png', 'b.png');
  b.timers.advance(3000);
  await b.until((s) => s.showing && s.current === 'a.png', 'a.png again');
  assert.deepEqual(b.told(), ['cam-', 'a.png', 'b.png', 'cam+', 'cam-', 'a.png', 'b.png', 'a.png']);
});

test('feed: screen sharing starting ends a camera turn', async (t) => {
  const c = await setup(t, {
    state: { cameras: true },
    hostSetup: (h) => {
      h.screen = { active: false, display: 0, x: 0, y: 0, w: 1280, h: 720, fps: 30 };
      h.displays = [{ index: 0, w: 1280, h: 720, name: 'Main' }];
    },
  });
  await c.intoTurn();
  assert.equal((await c.post('/api/screen', { active: true })).status, 200);
  const s = await c.until((st) => st.sharing && st, 'sharing');
  assert.equal(s.cameraTurn, false);
  assert.equal(s.nextAt, null);
  await c.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-'], 'sharing');
  c.timers.advance(60000);
  assert.equal((await c.status()).cameraTurn, false);
});

test('feed: a video starting ends a camera turn', async (t) => {
  const c = await setup(t, { state: { cameras: true } });
  await c.intoTurn();
  // A video is one more item of the slideshow: it starts by being shown.
  fs.writeFileSync(path.join(c.dir, 'clip.mp4'), makeMp4());
  const r = await c.post('/api/show', { name: 'clip.mp4' });
  assert.equal(r.status, 200);
  assert.equal(r.json.cameraTurn, false);
  assert.equal(r.json.current, 'clip.mp4');
  await c.toldIs(['cam-', 'a.png', 'b.png', 'cam+', 'cam-', 'clip.mp4'], 'video');
});

test('feed: connecting to a host always sends setCameras false, and ends a turn in progress', async (t) => {
  const c = await setup(t, { state: { cameras: true }, hostSetup: (h) => { h.cameras = true; } });
  // The wall was left on its cameras by someone: the first thing it hears.
  await waitFor(() => c.host.cameras === false, { what: 'cameras switched off on connecting' });
  await c.intoTurn();
  assert.equal(c.host.cameras, true);

  const before = c.host.connections;
  c.host.cameras = true; // the host keeps its state across our reconnect
  c.host.dropAll();
  await c.until((s) => !s.host.connected, 'dropped');
  assert.equal((await c.status()).cameraTurn, true, 'the turn itself goes on until the wall is back');
  await waitFor(() => c.host.connections > before, { what: 'reconnected' });
  await waitFor(() => c.host.cameras === false, { what: 'cameras off after reconnecting' });
  const s = await c.status();
  assert.equal(s.cameraTurn, false);
  assert.equal(s.cameras, true, 'the setting is untouched');
  assert.deepEqual(c.told().slice(4).filter((x) => x.startsWith('cam')), ['cam-'], 'said once');
});

test('feed: stopping sends setCameras false', async (t) => {
  const c = await setup(t, { state: { cameras: true } });
  await c.intoTurn();
  await waitFor(() => c.host.cameras === true, { what: 'on its cameras' });
  await c.app.stop();
  await waitFor(() => c.host.cameras === false, { what: 'cameras off at shutdown' });
  assert.deepEqual(c.host.lines.at(-1), { type: 'setCameras', on: false });
  await waitFor(() => c.host.sockets.size === 0, { what: 'connection closed' });

  // Also when no turn was in progress.
  const d = await setup(t);
  await d.until((s) => s.host.connected && s.showing, 'connected');
  const n = d.host.lines.filter((l) => l.type === 'setCameras').length;
  await d.app.stop();
  await waitFor(() => d.host.lines.filter((l) => l.type === 'setCameras').length === n + 1, { what: 'farewell' });
  assert.deepEqual(d.host.lines.at(-1), { type: 'setCameras', on: false });
});

test('feed: without pictures there are no camera turns', async (t) => {
  const c = await setup(t, { state: { cameras: true }, pictures: [] });
  await c.until((s) => s.host.connected, 'connected');
  c.timers.advance(600000);
  const s = await c.status();
  assert.equal(s.cameras, true);
  assert.equal(s.cameraTurn, false);
  assert.equal(s.nextAt, null);
  await new Promise((r) => setTimeout(r, 50));
  assert.deepEqual(c.told(), ['cam-']);
});

test('face tracking is gone: no sense stream, no calibration, no audience', async (t) => {
  const c = await setup(t);
  const s = await c.until((st) => st.host.connected && st.wall && st, 'state');
  assert.equal((await request(c.port, { path: '/api/sense' })).status, 404);
  assert.equal((await c.post('/api/calibrate', { action: 'reset' })).status, 404);
  assert.equal((await c.post('/api/effects', { audience: true })).status, 400);
  assert.ok(!('audience' in s.wall.effects));
  assert.ok(!('calibration' in s));
  assert.ok(!c.host.lines.some((l) => l.type === 'watchSense' || l.type === 'calibrate'));
  for (const f of ['lib/sense.js', 'lib/sensehub.js', 'public/vendor']) {
    assert.ok(!fs.existsSync(path.join(__dirname, '..', f)), f);
  }
});

test('the page has the Cameras switch with the slideshow controls', async (t) => {
  const c = await setup(t);
  const html = (await request(c.port, { path: '/' })).body.toString();
  const controls = /<div class="row settings">([\s\S]*?)<\/div>/.exec(html)[1];
  assert.ok(controls.includes('<label class="switch"><input id="shuffle" type="checkbox"><i></i>Shuffle</label>'));
  assert.ok(controls.includes('<label class="switch"><input id="camerasOn" type="checkbox"><i></i>Cameras</label>'));
  assert.ok(html.includes('Adds a turn to the slideshow where every phone shows its own front camera.'));
  assert.ok(html.includes("call('POST', '/api/cameras', { on: ev.target.checked })"));
  assert.ok(html.includes("st.cameraTurn ? 'Cameras' :"), 'now showing says Cameras during a turn');
  for (const gone of ['Camera view', 'sensePanel', '/api/sense', '/api/calibrate', 'Calibrate', 'fxAudience', 'three.module', 'importmap']) {
    assert.ok(!html.includes(gone), gone);
  }
});
