'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { parseRange } = require('../lib/http');
const { Library, contentTypeFor, isVideo, looksLikeImage, sanitizeFilename, videoFrameArgs } = require('../lib/pictures');
const { Slideshow } = require('../lib/slideshow');
const { FakeHost, fakeTimers, makeMp4, makePng, request, tmpDir, waitFor } = require('../support/fakes');

test('video files are recognised by extension and by their first bytes', () => {
  for (const n of ['a.mp4', 'a.MOV', 'clip.m4v', 'x.webm', 'film.MKV']) assert.ok(isVideo(n), n);
  for (const n of ['a.png', 'a.gif', 'a.avi', 'mp4', 'a.mp4.txt']) assert.ok(!isVideo(n), n);
  assert.equal(contentTypeFor('a.mp4'), 'video/mp4');
  assert.equal(contentTypeFor('a.MOV'), 'video/quicktime');
  assert.equal(contentTypeFor('a.m4v'), 'video/x-m4v');
  assert.equal(contentTypeFor('a.webm'), 'video/webm');
  assert.equal(sanitizeFilename('../My Clip.MP4'), 'My Clip.mp4');
  assert.equal(sanitizeFilename('a.webm'), 'a.webm');
  assert.equal(sanitizeFilename('a.avi'), null);

  const mp4 = makeMp4().subarray(0, 16);
  const mov = Buffer.from('\0\0\0\x14ftypqt  \0\0\0\0', 'latin1');
  const oldMov = Buffer.from('\0\0\0\x08wide\0\0\0\0mdat', 'latin1');
  const webm = Buffer.from([0x1a, 0x45, 0xdf, 0xa3, 0x9f, 0x42, 0x86, 0x81, 0x01, 0x42, 0xf7, 0x81]);
  assert.ok(looksLikeImage(mp4, 'a.mp4'));
  assert.ok(looksLikeImage(mp4, 'a.m4v'));
  assert.ok(looksLikeImage(mov, 'a.mov'));
  assert.ok(looksLikeImage(oldMov, 'a.mov'));
  assert.ok(looksLikeImage(webm, 'a.webm'));
  assert.ok(looksLikeImage(webm, 'a.mkv'));
  assert.ok(!looksLikeImage(mp4, 'a.mkv'));
  assert.equal(contentTypeFor('a.mkv'), 'video/x-matroska');
  assert.ok(!looksLikeImage(webm, 'a.mp4'));
  assert.ok(!looksLikeImage(mp4, 'a.webm'));
  assert.ok(!looksLikeImage(makePng().subarray(0, 16), 'a.mp4'));
  assert.ok(!looksLikeImage(Buffer.from('<html><body>hello</body></html>'), 'a.mov'));
  assert.ok(!looksLikeImage(mp4, 'a.png'));
});

test('parseRange', () => {
  assert.equal(parseRange(undefined, 100), null);
  assert.deepEqual(parseRange('bytes=0-9', 100), { start: 0, end: 9 });
  assert.deepEqual(parseRange('bytes=10-', 100), { start: 10, end: 99 });
  assert.deepEqual(parseRange('bytes=-10', 100), { start: 90, end: 99 });
  assert.deepEqual(parseRange('bytes=-500', 100), { start: 0, end: 99 });
  assert.deepEqual(parseRange('bytes=50-5000', 100), { start: 50, end: 99 });
  assert.deepEqual(parseRange('bytes=99-99', 100), { start: 99, end: 99 });
  assert.deepEqual(parseRange(' bytes=0-0 ', 100), { start: 0, end: 0 });
  assert.equal(parseRange('bytes=100-', 100), 'unsatisfiable');
  assert.equal(parseRange('bytes=500-600', 100), 'unsatisfiable');
  assert.equal(parseRange('bytes=-0', 100), 'unsatisfiable');
  assert.equal(parseRange('bytes=0-', 0), 'unsatisfiable');
  // Not understood: ignored, the whole file is sent.
  for (const odd of ['bytes=9-0', 'bytes=-', 'bytes=a-b', 'bytes=0-9,20-29', 'items=0-9', 'bytes=1e3-', 'bytes=0x10-', 'bytes= 0-9', 'bytes=99999999999999999999-', '', 5]) {
    assert.equal(parseRange(odd, 100), null, String(odd));
  }
});

test('slideshow: a held picture stays for its own length, then the interval is back', () => {
  const timers = fakeTimers(1000);
  const shown = [];
  const show = new Slideshow({ shuffle: false, interval: 60, timers, now: timers.now });
  show.on('show', (n) => shown.push(n));
  show.setPictures(['a.png', 'clip.mp4', 'z.png']);
  show.start();
  show.next(); // clip.mp4
  timers.advance(10000);
  show.setHold(125000 + 2000); // the video is 125 s long
  assert.equal(show.nextAt, timers.now() + 127000);
  timers.advance(126999);
  assert.deepEqual(shown, ['a.png', 'clip.mp4'], 'not after the normal 60 s');
  timers.advance(1);
  assert.deepEqual(shown, ['a.png', 'clip.mp4', 'z.png']);
  assert.equal(show.holdMs, null, 'the hold ends with the picture');
  timers.advance(60000);
  assert.deepEqual(shown, ['a.png', 'clip.mp4', 'z.png', 'a.png']);

  // A short video moves on sooner than the interval.
  show.next();
  show.setHold(5000);
  timers.advance(5000);
  assert.equal(show.current, 'z.png');

  // Manual control ends a hold; pause keeps it from firing.
  show.show('clip.mp4');
  show.setHold(30000);
  show.pause();
  timers.advance(100000);
  assert.equal(show.current, 'clip.mp4');
  show.resume();
  timers.advance(29999);
  assert.equal(show.current, 'clip.mp4');
  show.next();
  assert.equal(show.holdMs, null);
  show.setHold(-5);
  assert.equal(show.holdMs, null);
});

test('Library: videos are listed with their length; thumbnails come from ffmpeg at 10%', async () => {
  const root = tmpDir();
  const dir = path.join(root, 'p');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'clip.mp4'), makeMp4());
  fs.writeFileSync(path.join(dir, 'a.png'), makePng());
  const calls = [];
  let changed = 0;
  const lib = new Library({
    dir,
    cacheDir: path.join(root, 'c'),
    probeDuration: async (file) => (file.endsWith('clip.mp4') ? 42000 : null),
    runFfmpeg: async (args) => {
      calls.push(args);
      fs.writeFileSync(args.at(-1), 'jpeg');
    },
    runSips: async () => {
      throw new Error('not for videos');
    },
  });
  lib.onChange = () => changed++;
  assert.deepEqual(lib.scan(), ['a.png', 'clip.mp4']);
  let e = lib.get('clip.mp4');
  assert.equal(e.video, true);
  assert.equal(e.type, 'video/mp4');
  assert.equal(e.durationMs, null, 'not known yet');
  await waitFor(() => changed === 1);
  lib.scan();
  e = lib.get('clip.mp4');
  assert.equal(e.durationMs, 42000);
  assert.equal(lib.get('a.png').video, undefined);

  const thumb = await lib.thumbnail(e);
  assert.ok(thumb.endsWith('.thumb.jpg'));
  assert.deepEqual(calls[0].slice(calls[0].indexOf('-ss'), calls[0].indexOf('-ss') + 4), ['-ss', '4.200', '-i', path.join(dir, 'clip.mp4')]);
  assert.deepEqual(videoFrameArgs('in.mp4', 'out.jpg', 0, 400).slice(-7), ['-frames:v', '1', '-vf', 'scale=400:-2', '-f', 'mjpeg', 'out.jpg']);

  const none = new Library({ dir, cacheDir: path.join(root, 'c2'), ffmpegPath: null });
  none.scan();
  assert.equal(await none.thumbnail(none.get('clip.mp4')), null);
  assert.equal(none.get('clip.mp4').durationMs, null);
  fs.rmSync(root, { recursive: true, force: true });
});

async function setup(t, { appOptions = {}, hostSetup, state } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'a.png'), makePng());
  fs.writeFileSync(path.join(dir, 'clip.mp4'), makeMp4(1000));
  fs.writeFileSync(path.join(dir, 'z.png'), makePng(9, 9));
  const stateFile = path.join(root, 'state.json');
  fs.writeFileSync(stateFile, JSON.stringify({ shuffle: false, ...state }));
  const host = new FakeHost();
  if (hostSetup) hostSetup(host);
  await host.listen();
  const logs = [];
  const app = createApp({
    dir,
    port: 0,
    host: '127.0.0.1',
    hostPort: host.port,
    stateFile,
    cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'),
    ffmpegPath: null,
    probeDuration: async () => null,
    linkOptions: { backoff: () => 25 },
    rescanMs: 0,
    log: (m) => logs.push(m),
    ...appOptions,
  });
  const { port } = await app.start();
  const c = {
    root,
    dir,
    host,
    app,
    logs,
    port,
    req: (o) => request(port, o),
    post: (p, body, headers = {}) =>
      request(port, {
        method: 'POST',
        path: p,
        headers: Buffer.isBuffer(body) || body === undefined ? headers : { 'Content-Type': 'application/json', ...headers },
        body: body === undefined ? undefined : Buffer.isBuffer(body) ? body : JSON.stringify(body),
      }),
    status: async () => (await request(port, { path: '/api/status' })).json,
    showing: (key) => waitFor(async () => {
      const s = await c.status();
      return s.current === key && s.showing ? s : null;
    }, { what: `${key} on the wall` }),
  };
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  return c;
}

test('videos are served with Content-Type, Content-Length and Range support', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  const file = fs.readFileSync(path.join(c.dir, 'clip.mp4'));
  const size = file.length;

  let r = await c.req({ path: '/img/clip.mp4' });
  assert.equal(r.status, 200);
  assert.equal(r.headers['content-type'], 'video/mp4');
  assert.equal(Number(r.headers['content-length']), size);
  assert.equal(r.headers['accept-ranges'], 'bytes');
  assert.equal(r.headers['content-range'], undefined);
  assert.ok(r.body.equals(file));

  const ranges = [
    ['bytes=0-99', 0, 99],
    ['bytes=100-299', 100, 299],
    [`bytes=${size - 1}-`, size - 1, size - 1],
    ['bytes=500-', 500, size - 1],
    ['bytes=-64', size - 64, size - 1],
    [`bytes=900-${size + 5000}`, 900, size - 1],
    ['bytes=0-0', 0, 0],
  ];
  for (const [header, start, end] of ranges) {
    r = await c.req({ path: '/img/clip.mp4?v=1', headers: { Range: header } });
    assert.equal(r.status, 206, header);
    assert.equal(r.headers['content-range'], `bytes ${start}-${end}/${size}`, header);
    assert.equal(Number(r.headers['content-length']), end - start + 1, header);
    assert.equal(r.headers['content-type'], 'video/mp4');
    assert.ok(r.body.equals(file.subarray(start, end + 1)), header);
  }
  const head = await c.req({ method: 'HEAD', path: '/img/clip.mp4', headers: { Range: 'bytes=10-19' } });
  assert.equal(head.status, 206);
  assert.equal(head.headers['content-range'], `bytes 10-19/${size}`);
  assert.equal(head.body.length, 0);

  // Beyond the end: 416 with the real size.
  for (const header of [`bytes=${size}-`, `bytes=${size + 10}-${size + 20}`, 'bytes=-0']) {
    r = await c.req({ path: '/img/clip.mp4', headers: { Range: header } });
    assert.equal(r.status, 416, header);
    assert.equal(r.headers['content-range'], `bytes */${size}`);
    assert.equal(r.body.length, 0);
  }
  // Malformed or unsupported: the whole file.
  for (const header of ['bytes=50-10', 'bytes=abc', 'bytes=0-9,20-29', 'chunks=0-9', 'bytes=-']) {
    r = await c.req({ path: '/img/clip.mp4', headers: { Range: header } });
    assert.equal(r.status, 200, header);
    assert.equal(r.body.length, size, header);
  }
  // Pictures support ranges too; traversal is no different with a Range.
  r = await c.req({ path: '/img/a.png', headers: { Range: 'bytes=0-7' } });
  assert.equal(r.status, 206);
  assert.equal(r.body.length, 8);
  assert.equal((await c.req({ path: '/img/..%2Fstate.json', headers: { Range: 'bytes=0-9' } })).status, 404);

  const s = await c.status();
  const item = s.items.find((i) => i.key === 'clip.mp4');
  assert.equal(item.video, true);
  assert.equal(item.durationMs, null);
  assert.equal((await c.req({ path: '/thumb/clip.mp4' })).status, 404, 'no ffmpeg, no thumbnail (never the video itself)');
});

test('upload: videos are accepted up to their own, larger limit', async (t) => {
  const c = await setup(t, { appOptions: { maxUploadBytes: 2048, maxVideoBytes: 8192 } });
  await c.showing('a.png');
  const video = makeMp4(4000);
  let r = await c.post('/api/upload?name=holiday.MP4', video);
  assert.equal(r.status, 201, 'bigger than the picture limit is fine for a video');
  assert.deepEqual(r.json, { name: 'holiday.mp4', listed: true });
  assert.ok(fs.readFileSync(path.join(c.dir, 'holiday.mp4')).equals(video));

  r = await c.post('/api/upload?name=big.mp4', makeMp4(9000));
  assert.equal(r.status, 413);
  assert.match(r.json.error, /Video is larger/);
  r = await c.post('/api/upload?name=big.png', Buffer.concat([makePng(), Buffer.alloc(4000)]));
  assert.equal(r.status, 413, 'pictures keep their limit');
  r = await c.post('/api/upload?name=fake.mp4', Buffer.from('<html>this is not a video at all</html>'));
  assert.equal(r.status, 400);
  assert.match(r.json.error, /not a valid video/);
  r = await c.post('/api/upload?name=fake.webm', makeMp4(100));
  assert.equal(r.status, 400);
  r = await c.post('/api/upload?name=movie.avi', makeMp4(100));
  assert.equal(r.status, 400);
  const s = await c.status();
  assert.equal(s.limits.maxVideoBytes, 8192);
  assert.deepEqual(s.items.map((i) => i.key), ['a.png', 'clip.mp4', 'holiday.mp4', 'z.png']);
});

test("a video is kept for the length the host reports, plus the pad, not for the interval", async (t) => {
  const c = await setup(t, { appOptions: { videoPadMs: 150 }, hostSetup: (h) => { h.videoDurationMs = 3400; }, state: { interval: 3 } });
  await c.showing('a.png');
  await c.post('/api/next');
  const started = Date.now();
  const s = await c.showing('clip.mp4');
  assert.match(c.host.setImages.at(-1), /\/img\/clip\.mp4\?v=\d+$/);
  const wait = s.nextAt - s.now;
  assert.ok(wait > 3300 && wait <= 3550, `timer set to the video's length + pad, got ${wait}`);
  await c.showing('z.png');
  const took = Date.now() - started;
  assert.ok(took >= 3500 && took < 5500, `advanced after ~3550 ms rather than 3 s, took ${took}`);
  // Back to the normal interval for a picture.
  const after = await c.status();
  assert.ok(after.nextAt - after.now > 2000);
});

test("the next picture is asked for before a video ends, so the change runs over its last moments", async (t) => {
  // The host accepts a picture at once and starts it 2 s later; the video is 6 s long.
  const c = await setup(t, { hostSetup: (h) => { h.videoDurationMs = 6000; h.reportClock = true; }, state: { interval: 5 } });
  await c.showing('a.png');
  await c.post('/api/next');
  const s = await c.showing('clip.mp4');
  const end = s.hostImage.at + 6000;
  // asked for 2 s (the host's lead) + its measured work (about none here) + the 1.5 s transition before the end
  const early = end - s.nextAt;
  assert.ok(early >= 3400 && early < 4600, `asked for ${early} ms before the end`);
  // With no transition the cut is at the very end: only the lead and the host's work.
  await c.post('/api/effects', { transition: 'none' });
  await waitFor(async () => (await c.status()).wall.effects.transition === 'none', { what: 'no transition' });
  const cut = await c.status();
  const earlyCut = end - cut.nextAt;
  assert.ok(earlyCut >= 1900 && earlyCut < 3100, `asked for ${earlyCut} ms before the end`);
});

test('without a length from the host, ffprobe on this machine decides', async (t) => {
  const c = await setup(t, {
    appOptions: { videoPadMs: 100, probeDuration: async (f) => (f.endsWith('clip.mp4') ? 90000 : null) },
    state: { interval: 5 },
  });
  await c.showing('a.png');
  await waitFor(async () => (await c.status()).items.find((i) => i.key === 'clip.mp4').durationMs === 90000, { what: 'probed length' });
  await c.post('/api/next');
  const s = await c.showing('clip.mp4');
  const wait = s.nextAt - s.now;
  assert.ok(wait > 89000 && wait <= 90100, `90 s + pad, got ${wait}`);
  assert.equal(s.currentItem.durationMs, 90000);
  // Re-scans do not restart the wait.
  const first = s.nextAt;
  c.app.ctl.rescan();
  c.app.ctl.rescan();
  assert.equal((await c.status()).nextAt, first);
});

test('a host that cannot play videos: the error is shown and the slideshow skips ahead', async (t) => {
  const c = await setup(t, { hostSetup: (h) => { h.rejectVideos = true; } });
  await c.showing('a.png');
  const r = await c.post('/api/next');
  assert.equal(r.json.current, 'clip.mp4');
  const s = await c.showing('z.png');
  assert.equal(s.lastError.message, 'Videos need the Mac host');
  assert.equal(s.lastError.picture, 'clip.mp4');
  assert.deepEqual(c.host.setImages.map((u) => /\/img\/([^?]+)/.exec(u)[1]), ['a.png', 'clip.mp4', 'z.png']);
  await new Promise((res) => setTimeout(res, 100));
  assert.equal(c.host.setImages.length, 3, 'no retry of the refused video');
  assert.equal((await c.status()).lastError.message, 'Videos need the Mac host', 'still shown after the next picture is up');

  // Previous lands on the video again: refused again, skipped again.
  await c.post('/api/prev');
  await waitFor(async () => (await c.status()).current === 'z.png' && c.host.setImages.length === 4, { what: 'second skip' });
  assert.match(c.host.setImages[3], /clip\.mp4/);
});

test('only refused videos left: the feed does not spin', async (t) => {
  const c = await setup(t, { hostSetup: (h) => { h.rejectVideos = true; } });
  await c.showing('a.png');
  fs.writeFileSync(path.join(c.dir, 'other.webm'), Buffer.from([0x1a, 0x45, 0xdf, 0xa3, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10]));
  fs.rmSync(path.join(c.dir, 'a.png'));
  fs.rmSync(path.join(c.dir, 'z.png'));
  c.app.ctl.rescan();
  await waitFor(async () => (await c.status()).lastError, { what: 'refusal' });
  await new Promise((res) => setTimeout(res, 300));
  const sent = c.host.setImages.length;
  assert.ok(sent <= 4, `each video offered once, got ${sent} messages`);
  await new Promise((res) => setTimeout(res, 300));
  assert.equal(c.host.setImages.length, sent);
});

// ---------------------------------------------------------------- looping

async function loopSetup(t, { others = [], state = {}, hostSetup } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'clip.mp4'), makeMp4());
  for (const n of others) fs.writeFileSync(path.join(dir, n), makePng());
  fs.writeFileSync(path.join(root, 'state.json'), JSON.stringify({ shuffle: false, interval: 60, current: 'clip.mp4', ...state }));
  const clock = fakeTimers(1000000);
  const host = new FakeHost();
  host.reportClock = true;
  host.videoDurationMs = 10000;
  host.now = () => clock.now(); // the host lives on the same fake clock
  if (hostSetup) hostSetup(host);
  await host.listen();
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port,
    stateFile: path.join(root, 'state.json'), cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, probeDuration: async () => null,
    rescanMs: 0, watch: false, timers: clock, now: clock.now,
    linkOptions: { silenceMs: 1e9, timers: { setTimeout, clearTimeout } },
  });
  const { port } = await app.start();
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  const status = async () => (await request(port, { path: '/api/status' })).json;
  const seeks = () => host.lines.filter((l) => l.type === 'seekVideo');
  const settle = () => new Promise((r) => setTimeout(r, 60));
  await waitFor(async () => (await status()).showing, { what: 'video on the wall' });
  return { host, port, clock, status, seeks, settle, app, post: (p, body) => request(port, { method: 'POST', path: p, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}) }) };
}

test('the only item is a video: it is looped with seekVideo 0 exactly when it ends, every time', async (t) => {
  const c = await loopSetup(t);
  // image.at is 2 s after the picture was set; the video is 10 s long.
  c.clock.advance(11999);
  await c.settle();
  assert.deepEqual(c.seeks(), [], 'not before the end');
  c.clock.advance(1);
  await waitFor(() => c.seeks().length === 1, { what: 'first loop' });
  assert.deepEqual(c.seeks()[0], { type: 'seekVideo', positionMs: 0 });
  await c.settle(); // the host's new state (image.at = now + 250) arrives

  c.clock.advance(10249);
  await c.settle();
  assert.equal(c.seeks().length, 1);
  c.clock.advance(1);
  await waitFor(() => c.seeks().length === 2, { what: 'second loop' });
  await c.settle();
  c.clock.advance(10250);
  await waitFor(() => c.seeks().length === 3, { what: 'third loop' });
  assert.equal(c.host.setImages.length, 1, 'the picture itself is never sent again');
  assert.equal((await c.status()).current, 'clip.mp4');
});

test('a host that ignores seekVideo is sent the same video again', async (t) => {
  const c = await loopSetup(t, { hostSetup: (h) => { h.ignoreSeek = true; } });
  c.clock.advance(12000);
  await waitFor(() => c.seeks().length === 1, { what: 'seek attempt' });
  await c.settle();
  c.clock.advance(1999);
  await c.settle();
  assert.equal(c.host.setImages.length, 1, 'waits for an answer first');
  c.clock.advance(1);
  await waitFor(() => c.host.setImages.length === 2, { what: 'fallback setImage' });
  assert.equal(c.host.setImages[1], c.host.setImages[0]);
  await c.settle();
  // ...and again at the end of the next round.
  c.clock.advance(12000);
  await waitFor(() => c.seeks().length === 2, { what: 'second seek attempt' });
  await c.settle();
  c.clock.advance(2000);
  await waitFor(() => c.host.setImages.length === 3, { what: 'second fallback' });
});

test('a video shorter than the interval loops until the interval is over, then the slideshow moves on', async (t) => {
  const c = await loopSetup(t, { others: ['z.png'], state: { interval: 30 } });
  // Shown at 0, image.at 2 s later, 10 s long: it ends at 12 s, 22.25 s and 32.5 s.
  c.clock.advance(11999);
  await c.settle();
  assert.deepEqual(c.seeks(), [], 'not before the end');
  c.clock.advance(1);
  await waitFor(() => c.seeks().length === 1, { what: 'first loop' });
  assert.deepEqual(c.seeks()[0], { type: 'seekVideo', positionMs: 0 });
  await c.settle();
  c.clock.advance(10250);
  await waitFor(() => c.seeks().length === 2, { what: 'second loop' });
  await c.settle();
  assert.equal((await c.status()).current, 'clip.mp4');
  // The interval is over at 30 s: the third round is cut short, with no seek at the hand-over.
  c.clock.advance(7749);
  await c.settle();
  assert.equal((await c.status()).current, 'clip.mp4');
  c.clock.advance(1);
  await waitFor(async () => (await c.status()).current === 'z.png', { what: 'advance at the interval' });
  c.clock.advance(5000);
  await c.settle();
  assert.equal(c.seeks().length, 2);
  assert.equal(c.host.setImages.length, 2, 'the video itself was sent once');
});

test('a short video is not started over when the next picture is due as it ends', async (t) => {
  const c = await loopSetup(t, { others: ['z.png'], state: { interval: 12 } });
  c.clock.advance(11999);
  await c.settle();
  c.clock.advance(1);
  await waitFor(async () => (await c.status()).current === 'z.png', { what: 'advance' });
  await c.settle();
  assert.deepEqual(c.seeks(), []);
});

test('with another item to show, a video longer than the interval is not looped: the slideshow moves on 3.5 s before it ends', async (t) => {
  const c = await loopSetup(t, { others: ['z.png'], state: { interval: 5 } });
  c.clock.advance(8499);
  await c.settle();
  assert.equal((await c.status()).current, 'clip.mp4');
  c.clock.advance(1);
  await waitFor(async () => (await c.status()).current === 'z.png', { what: 'advance' });
  assert.deepEqual(c.seeks(), []);
});

test('paused on a video: it loops; resumed: it stops looping and moves on', async (t) => {
  const c = await loopSetup(t, { others: ['z.png'], state: { paused: true } });
  c.clock.advance(12000);
  await waitFor(() => c.seeks().length === 1, { what: 'loop while paused' });
  await c.settle();
  c.clock.advance(10250);
  await waitFor(() => c.seeks().length === 2, { what: 'second loop while paused' });
  await c.settle();
  assert.equal((await c.status()).current, 'clip.mp4');

  await c.post('/api/settings', { interval: 5 }); // shorter than the video: it is no longer one that loops
  await c.post('/api/resume');
  c.clock.advance(5000);
  await waitFor(async () => (await c.status()).current === 'z.png', { what: 'advance after resume' });
  assert.equal(c.seeks().length, 2, 'no more looping once it will be replaced');
});
