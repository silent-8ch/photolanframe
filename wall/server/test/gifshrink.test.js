'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { execFileSync } = require('node:child_process');
const { gifInfo } = require('../lib/imageinfo');
const { DEFAULT_GIF_MAX, findFfmpeg, needsShrink, shrinkGif, shrinkSize } = require('../lib/convert');
const { Library } = require('../lib/pictures');
const { Giphy } = require('../lib/giphy');
const { parseArgs } = require('../lib/config');
const { FakeGiphy, makeGif, tmpDir, waitFor } = require('../support/fakes');

/** makeGif output (2x2) relabelled with another logical screen size. */
function gifOfSize(width, height, options) {
  const buf = makeGif(options);
  buf.writeUInt16LE(width, 6);
  buf.writeUInt16LE(height, 8);
  return buf;
}

/** A fake ffmpeg that writes `produce(args)` to the output path. */
function fakeFfmpeg(produce) {
  const calls = [];
  const run = async (args) => {
    calls.push(args);
    const out = produce(args);
    if (out instanceof Error) throw out;
    fs.writeFileSync(args.at(-1), out);
  };
  return { run, calls };
}

function folder() {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  return { root, dir, cacheDir: path.join(root, 'cache'), done: () => fs.rmSync(root, { recursive: true, force: true }) };
}

test('the shrink decision: only animations over the maximum', () => {
  assert.equal(DEFAULT_GIF_MAX, 720);
  assert.ok(needsShrink({ width: 721, height: 100, frames: 2 }));
  assert.ok(needsShrink({ width: 100, height: 1000, frames: 30 }));
  assert.ok(!needsShrink({ width: 720, height: 720, frames: 30 }), 'exactly at the maximum is left alone');
  assert.ok(!needsShrink({ width: 480, height: 270, frames: 30 }));
  assert.ok(!needsShrink({ width: 4000, height: 3000, frames: 1 }), 'a still GIF is left alone');
  assert.ok(!needsShrink(null));
  assert.ok(needsShrink({ width: 500, height: 100, frames: 2 }, 400));
  assert.ok(!needsShrink({ width: 500, height: 100, frames: 2 }, 500));

  assert.deepEqual(shrinkSize({ width: 1440, height: 810 }), { width: 720, height: 405 });
  assert.deepEqual(shrinkSize({ width: 500, height: 1000 }), { width: 360, height: 720 });
  assert.deepEqual(shrinkSize({ width: 2000, height: 3 }), { width: 720, height: 1 });
  assert.deepEqual(shrinkSize({ width: 1000, height: 1000 }, 100), { width: 100, height: 100 });
});

test('shrinkGif: scales, passes timing through and insists that it survived', async () => {
  const dir = tmpDir();
  const out = path.join(dir, 'o.gif');
  const info = { width: 1440, height: 810, frames: 3, delays: [30, 250, 10] };
  const good = fakeFfmpeg(() => gifOfSize(720, 405, { frames: 3, delays: [30, 250, 10] }));
  const result = await shrinkGif({ input: '/in/big.gif', output: out, info, runFfmpeg: good.run });
  assert.deepEqual(result, { width: 720, height: 405, frames: 3, delays: [30, 250, 10] });
  const args = good.calls[0];
  assert.match(args[args.indexOf('-filter_complex') + 1], /^\[0:v\]scale=720:405:flags=lanczos,split\[a\]\[b\];\[a\]palettegen/);
  assert.deepEqual(args.slice(args.indexOf('-fps_mode'), args.indexOf('-fps_mode') + 2), ['-fps_mode', 'passthrough']);
  assert.deepEqual(args.slice(args.indexOf('-loop'), args.indexOf('-loop') + 2), ['-loop', '0']);
  assert.ok(args.indexOf('-min_delay') < args.indexOf('-i'));
  assert.equal(args[args.indexOf('-i') + 1], '/in/big.gif');

  const cases = [
    [() => gifOfSize(720, 405, { frames: 3, delays: [30, 250, 100] }), /timing did not survive/],
    [() => gifOfSize(720, 405, { frames: 2, delays: [30, 250] }), /timing did not survive/],
    [() => gifOfSize(1440, 810, { frames: 3, delays: [30, 250, 10] }), /timing did not survive/],
    [() => Buffer.from('junk'), /timing did not survive/],
    [() => new Error('exit code 1'), /ffmpeg failed/],
    [() => Object.assign(new Error('spawn ENOENT'), { code: 'ENOENT' }), /ffmpeg is not installed/],
  ];
  for (const [produce, why] of cases) {
    await assert.rejects(shrinkGif({ input: 'i', output: out, info, runFfmpeg: fakeFfmpeg(produce).run }), why);
    assert.ok(!fs.existsSync(out), 'nothing left behind');
  }
  fs.rmSync(dir, { recursive: true, force: true });
});

test('Library: small GIFs are served untouched, big animations from a shrunk copy', async () => {
  const t = folder();
  const small = gifOfSize(720, 400, { frames: 3 });
  const big = gifOfSize(1000, 500, { frames: 3, delays: [40, 70, 500] });
  const bigStill = gifOfSize(3000, 2000, { frames: 1 });
  fs.writeFileSync(path.join(t.dir, 'small.gif'), small);
  fs.writeFileSync(path.join(t.dir, 'big.gif'), big);
  fs.writeFileSync(path.join(t.dir, 'poster.gif'), bigStill);
  const shrunk = gifOfSize(720, 360, { frames: 3, delays: [40, 70, 500] });
  const ff = fakeFfmpeg(() => shrunk);
  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir, runFfmpeg: ff.run, runSips: async () => {} });

  assert.deepEqual(lib.scan(), ['small.gif'], 'big ones wait for their check');
  assert.equal(lib.get('small.gif').file, path.join(t.dir, 'small.gif'));
  await lib.idle();
  assert.deepEqual(lib.scan(), ['big.gif', 'poster.gif', 'small.gif']);
  assert.equal(ff.calls.length, 1, 'only the big animation goes through ffmpeg');
  assert.equal(ff.calls[0][ff.calls[0].indexOf('-i') + 1], path.join(t.dir, 'big.gif'));

  const entry = lib.get('big.gif');
  assert.equal(entry.type, 'image/gif');
  assert.ok(entry.file.startsWith(t.cacheDir + path.sep) && entry.file.endsWith('.s720.gif'));
  assert.ok(fs.readFileSync(entry.file).equals(shrunk));
  assert.ok(fs.readFileSync(path.join(t.dir, 'big.gif')).equals(big), 'the original is untouched');
  assert.equal(lib.get('poster.gif').file, path.join(t.dir, 'poster.gif'), 'a still GIF is passed through');
  assert.equal(lib.get('small.gif').file, path.join(t.dir, 'small.gif'));
  assert.deepEqual(lib.notes(), []);
  assert.deepEqual(lib.problems(), []);

  lib.scan();
  await lib.idle();
  assert.equal(ff.calls.length, 1, 'shrunk once');
  fs.rmSync(path.join(t.dir, 'big.gif'));
  lib.scan();
  assert.deepEqual(fs.readdirSync(t.cacheDir), [], 'the copy goes when the original goes');
  t.done();
});

test('Library: the maximum is a setting', async () => {
  const t = folder();
  fs.writeFileSync(path.join(t.dir, 'a.gif'), gifOfSize(500, 300, { frames: 2 }));
  const ff = fakeFfmpeg(() => gifOfSize(400, 240, { frames: 2 }));
  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir, runFfmpeg: ff.run, gifMax: 400 });
  lib.scan();
  await lib.idle();
  lib.scan();
  assert.ok(lib.get('a.gif').file.endsWith('.s400.gif'));
  assert.match(ff.calls[0][ff.calls[0].indexOf('-filter_complex') + 1], /scale=400:240:/);

  assert.deepEqual(parseArgs(['--gif-max', '480'], {}), { help: false, gifMax: 480 });
  for (const bad of ['0', '8', '5000', 'big', '-1', '72.5']) assert.throws(() => parseArgs(['--gif-max', bad], {}), /gif-max/);
  t.done();
});

test('Library: when ffmpeg is missing or fails the original is served, with a note', async () => {
  const t = folder();
  const big = gifOfSize(1000, 500, { frames: 3 });
  fs.writeFileSync(path.join(t.dir, 'big.gif'), big);
  const logs = [];
  const missing = new Library({ dir: t.dir, cacheDir: t.cacheDir, ffmpegPath: null, log: (m) => logs.push(m) });
  missing.scan();
  await missing.idle();
  assert.deepEqual(missing.scan(), ['big.gif']);
  assert.equal(missing.get('big.gif').file, path.join(t.dir, 'big.gif'));
  assert.equal(missing.get('big.gif').type, 'image/gif');
  assert.deepEqual(missing.notes(), [
    { name: 'big.gif', message: 'Not made smaller for slow frames (ffmpeg is not installed); the original GIF is used' },
  ]);
  assert.deepEqual(missing.problems(), []);
  assert.equal(logs.length, 1);

  let calls = 0;
  const failing = new Library({
    dir: t.dir,
    cacheDir: t.cacheDir,
    runFfmpeg: async () => {
      calls++;
      throw new Error('boom');
    },
  });
  failing.scan();
  await failing.idle();
  failing.scan();
  await failing.idle();
  assert.deepEqual(failing.scan(), ['big.gif']);
  assert.match(failing.notes()[0].message, /ffmpeg failed/);
  assert.equal(calls, 1, 'not retried on every scan');
  assert.ok(fs.readFileSync(path.join(t.dir, 'big.gif')).equals(big));
  t.done();
});

test('GIPHY: a big GIF is shrunk next to its original; failure falls back to the original', async (t) => {
  const KEY = 'TESTKEY0123456789';
  const fake = new FakeGiphy({ key: KEY });
  const big = gifOfSize(1200, 600, { frames: 2, delays: [60, 90] });
  fake.search = [{ id: 'bigOne', body: big }, { id: 'bigTwo', body: big }, { id: 'small' }];
  const base = await fake.listen();
  const root = tmpDir();
  const shrunk = gifOfSize(720, 360, { frames: 2, delays: [60, 90] });
  let fail = false;
  const ff = fakeFfmpeg(() => (fail ? new Error('boom') : shrunk));
  const giphy = new Giphy({ cacheDir: root, baseUrl: base, runFfmpeg: ff.run });
  t.after(async () => {
    giphy.close();
    await fake.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  giphy.configure({ enabled: true, key: KEY, query: 'x', rating: 'g' });
  await waitFor(() => giphy.state === 'ok');

  assert.equal(await giphy.ensure('bigOne'), true);
  const dir = path.join(root, 'giphy');
  assert.equal(giphy.cached('bigOne').file, path.join(dir, 'bigOne.s720.gif'));
  assert.ok(fs.readFileSync(path.join(dir, 'bigOne.s720.gif')).equals(shrunk));
  assert.ok(fs.readFileSync(path.join(dir, 'bigOne.gif')).equals(big), 'the download is kept as it came');

  assert.equal(await giphy.ensure('small'), true);
  assert.equal(giphy.cached('small').file, path.join(dir, 'small.gif'));
  assert.equal(ff.calls.length, 1);

  fail = true;
  assert.equal(await giphy.ensure('bigTwo'), true, 'still usable');
  assert.equal(giphy.cached('bigTwo').file, path.join(dir, 'bigTwo.gif'));
  assert.match(giphy.notes.get('bigTwo'), /Not made smaller.*ffmpeg failed.*original GIF is used/);
  assert.ok(giphy.item('bigTwo'), 'stays in the list');

  // Eviction removes both copies.
  fake.search = [{ id: 'small' }];
  await giphy.refresh();
  giphy.evict();
  assert.deepEqual(fs.readdirSync(dir), ['small.gif']);
  assert.equal(giphy.notes.size, 0);
});

const ffmpeg = findFfmpeg();

test('real shrink: every frame keeps its delay', { skip: !ffmpeg && 'needs ffmpeg' }, async () => {
  const t = folder();
  // 4 slow frames then 10 fast ones, 200x150.
  const source = path.join(t.dir, 'anim.gif');
  execFileSync(ffmpeg, [
    '-hide_banner', '-loglevel', 'error', '-nostdin',
    '-f', 'lavfi', '-i', 'testsrc=size=200x150:rate=4:duration=1',
    '-f', 'lavfi', '-i', 'testsrc=size=200x150:rate=20:duration=0.5',
    '-filter_complex', '[0][1]concat=n=2:v=1,split[a][b];[a]palettegen[p];[b][p]paletteuse',
    '-fps_mode', 'passthrough', source,
  ]);
  const original = fs.readFileSync(source);
  const before = gifInfo(original);
  assert.equal(before.frames, 14);
  assert.equal(new Set(before.delays).size, 2, 'uneven timing');

  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir, gifMax: 96 });
  lib.scan();
  await lib.idle();
  assert.deepEqual(lib.scan(), ['anim.gif']);
  assert.deepEqual(lib.notes(), []);
  const entry = lib.get('anim.gif');
  assert.ok(entry.file.endsWith('.s96.gif'), entry.file);
  const after = gifInfo(fs.readFileSync(entry.file));
  assert.equal(after.width, 96);
  assert.equal(after.height, 72);
  assert.equal(after.frames, before.frames);
  assert.deepEqual(after.delays, before.delays);
  assert.ok(fs.readFileSync(source).equals(original), 'the original file is untouched');

  // With the default maximum this GIF is small enough and is not converted.
  const untouched = new Library({ dir: t.dir, cacheDir: path.join(t.root, 'cache2') });
  assert.deepEqual(untouched.scan(), ['anim.gif']);
  assert.equal(untouched.get('anim.gif').file, source);
  t.done();
});
