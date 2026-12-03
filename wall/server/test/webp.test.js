'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { execFileSync } = require('node:child_process');
const { gifInfo, isGif, isWebp, webpInfo } = require('../lib/imageinfo');
const { GIF_LIMITS, animatedWebpToGif, ffmpegGifArgs, findFfmpeg, fitsGifLimits, gifTarget } = require('../lib/convert');
const { Library } = require('../lib/pictures');
const { makeGif, makePng, makeWebpContainer, tmpDir } = require('../support/fakes');

test('webpInfo tells stills from animations by their bytes', () => {
  assert.deepEqual(webpInfo(makeWebpContainer({ kind: 'lossy', width: 640, height: 480 })), {
    animated: false, hasAlpha: false, width: 640, height: 480, frames: 1, durations: [],
  });
  assert.deepEqual(webpInfo(makeWebpContainer({ kind: 'lossless', width: 300, height: 200, alpha: true })), {
    animated: false, hasAlpha: true, width: 300, height: 200, frames: 1, durations: [],
  });
  assert.equal(webpInfo(makeWebpContainer({ kind: 'lossless', alpha: false })).hasAlpha, false);
  assert.deepEqual(webpInfo(makeWebpContainer({ kind: 'extended', width: 1024, height: 768, alpha: true })), {
    animated: false, hasAlpha: true, width: 1024, height: 768, frames: 1, durations: [],
  });
  assert.equal(webpInfo(makeWebpContainer({ kind: 'extended', alpha: false })).hasAlpha, false);
  assert.deepEqual(webpInfo(makeWebpContainer({ kind: 'animated', width: 480, height: 270, durations: [40, 40, 120, 1000] })), {
    animated: true, hasAlpha: false, width: 480, height: 270, frames: 4, durations: [40, 40, 120, 1000],
  });
});

test('webpInfo: the animation flag is found in the first bytes of a file', () => {
  const full = makeWebpContainer({ kind: 'animated', durations: Array(200).fill(50) });
  const head = webpInfo(full.subarray(0, 64));
  assert.equal(head.animated, true);
  assert.equal(head.width, 16);
  assert.equal(webpInfo(full).frames, 200);
});

test('webpInfo: ANIM/ANMF chunks mean animated even without the VP8X flag', () => {
  const buf = makeWebpContainer({ kind: 'animated', durations: [100, 100] });
  buf[20] = 0; // clear the VP8X flags
  const info = webpInfo(buf);
  assert.equal(info.animated, true);
  assert.equal(info.frames, 2);
});

test('webpInfo and gifInfo reject other data without throwing', () => {
  for (const junk of [Buffer.alloc(0), Buffer.from('RIFF'), Buffer.from('RIFF\0\0\0\0WAVEfmt '), makePng(), Buffer.from('<html>'), null, 'RIFFxxxxWEBP']) {
    assert.equal(webpInfo(junk), null);
    assert.equal(isWebp(junk), false);
  }
  // Truncated and corrupt containers.
  const anim = makeWebpContainer({ kind: 'animated' });
  for (let n = 12; n < anim.length; n += 7) assert.ok(webpInfo(anim.subarray(0, n)));
  const lying = Buffer.from(anim);
  lying.writeUInt32LE(0xfffffff0, 16); // absurd chunk size
  assert.ok(webpInfo(lying));

  for (const junk of [Buffer.alloc(0), Buffer.from('GIF89a'), makePng(), null, Buffer.from('GIF89a' + 'x'.repeat(40))]) {
    assert.equal(gifInfo(junk), null);
  }
  const gif = makeGif({ frames: 3 });
  for (let n = 0; n < gif.length; n += 3) assert.doesNotThrow(() => gifInfo(gif.subarray(0, n)));
});

test('gifInfo counts frames and reads their delays', () => {
  assert.deepEqual(gifInfo(makeGif({ frames: 1 })), { width: 2, height: 2, frames: 1, delays: [100] });
  assert.deepEqual(gifInfo(makeGif({ frames: 5, delays: [40, 250, 1000] })), {
    width: 2, height: 2, frames: 5, delays: [40, 250, 1000, 40, 250],
  });
  assert.equal(gifInfo(makeGif({ frames: 2, pad: 3000 })).frames, 2);
  assert.ok(isGif(makeGif()));
  assert.ok(!isGif(makePng()));
});

test("gifTarget keeps an animation inside the host's limits", () => {
  const small = { width: 480, height: 270, frames: 60, durations: Array(60).fill(50) };
  assert.deepEqual(gifTarget(small), { fps: null, frames: 60, scaled: false, width: 480, height: 270 });

  const wide = gifTarget({ width: 4096, height: 1024, frames: 2, durations: [100, 100] });
  assert.equal(wide.width, 2048);
  assert.equal(wide.height, 512);
  assert.ok(wide.scaled);

  const long = { width: 1000, height: 1000, frames: 600, durations: Array(600).fill(33) };
  const all = gifTarget(long);
  assert.ok(all.width * all.height * all.frames <= GIF_LIMITS.pixelFrames);
  assert.ok(all.width < 400);
  const slower = gifTarget(long, { fps: 10 });
  assert.equal(slower.fps, 10);
  assert.ok(slower.frames < 210 && slower.frames > 190, 'about 19.8 s at 10 fps');
  assert.ok(slower.width > all.width, 'fewer frames leave room for a bigger picture');
  assert.ok(slower.width * slower.height * slower.frames <= GIF_LIMITS.pixelFrames);
  assert.ok(gifTarget(long, { fps: 10, shrink: 0.5 }).width < slower.width);

  assert.ok(fitsGifLimits({ width: 2048, height: 100, frames: 10 }, 1000));
  assert.ok(!fitsGifLimits({ width: 2049, height: 100, frames: 10 }, 1000));
  assert.ok(!fitsGifLimits({ width: 100, height: 100, frames: 10 }, GIF_LIMITS.bytes + 1));
  assert.ok(!fitsGifLimits({ width: 1000, height: 1000, frames: 61 }, 1000));
});

test('ffmpegGifArgs: arguments are an array, timing is passed through', () => {
  const args = ffmpegGifArgs('/in put/a.webp', '/out/b.gif', { fps: null, scaled: false, width: 10, height: 10 });
  assert.deepEqual(args.slice(args.indexOf('-i'), args.indexOf('-i') + 2), ['-i', '/in put/a.webp']);
  assert.equal(args.at(-1), '/out/b.gif');
  assert.ok(args.includes('-nostdin'));
  assert.deepEqual(args.slice(args.indexOf('-fps_mode'), args.indexOf('-fps_mode') + 2), ['-fps_mode', 'passthrough']);
  const filter = args[args.indexOf('-filter_complex') + 1];
  assert.match(filter, /^\[0:v\]split\[a\]\[b\];\[a\]palettegen/);
  assert.ok(!filter.includes('scale=') && !filter.includes('fps='));
  const shrunk = ffmpegGifArgs('a', 'b', { fps: 10, scaled: true, width: 320, height: 180 });
  assert.match(shrunk[shrunk.indexOf('-filter_complex') + 1], /^\[0:v\]fps=10,scale=320:180:flags=lanczos,split/);
});

/** A fake ffmpeg: writes whatever `produce(args, call#)` returns to the output path. */
function fakeFfmpeg(produce) {
  const calls = [];
  const run = async (args) => {
    calls.push(args);
    const out = produce(args, calls.length);
    if (out instanceof Error) throw out;
    fs.writeFileSync(args.at(-1), out);
  };
  return { run, calls };
}

test('animatedWebpToGif: converts in one pass when the result fits', async () => {
  const dir = tmpDir();
  const info = { width: 2, height: 2, frames: 3, durations: [100, 200, 50] };
  const ff = fakeFfmpeg(() => makeGif({ frames: 3, delays: [100, 200, 50] }));
  const out = path.join(dir, 'o.gif');
  const result = await animatedWebpToGif({ input: '/x/in.webp', output: out, info, runFfmpeg: ff.run });
  assert.equal(ff.calls.length, 1);
  assert.equal(result.frames, 3);
  assert.deepEqual(result.delays, [100, 200, 50]);
  assert.ok(fs.existsSync(out));
  fs.rmSync(dir, { recursive: true, force: true });
});

test('animatedWebpToGif: shrinks and lowers the frame rate until it fits', async () => {
  const dir = tmpDir();
  const info = { width: 400, height: 400, frames: 40, durations: Array(40).fill(40) };
  const limits = { bytes: 1500, side: 2048, pixelFrames: 60000000 };
  const ff = fakeFfmpeg((args, n) => (n < 3 ? makeGif({ frames: n === 1 ? 40 : 17, pad: 4000 }) : makeGif({ frames: 9 })));
  const out = path.join(dir, 'o.gif');
  const result = await animatedWebpToGif({ input: 'in.webp', output: out, info, runFfmpeg: ff.run, limits });
  assert.equal(ff.calls.length, 3);
  const filters = ff.calls.map((a) => a[a.indexOf('-filter_complex') + 1]);
  assert.ok(!filters[0].includes('fps=') && !filters[0].includes('scale='), 'first try: as it is');
  assert.match(filters[1], /fps=10,scale=/);
  assert.match(filters[2], /fps=5,scale=/);
  const widths = filters.slice(1).map((f) => Number(/scale=(\d+)/.exec(f)[1]));
  assert.ok(widths[0] < 400 && widths[1] < widths[0], `ever smaller: ${widths}`);
  assert.equal(result.frames, 9);
  assert.ok(result.bytes <= limits.bytes);

  // Never fits: gives up with a readable reason and leaves nothing behind.
  const never = fakeFfmpeg(() => makeGif({ frames: 40, pad: 4000 }));
  await assert.rejects(animatedWebpToGif({ input: 'in.webp', output: out, info, runFfmpeg: never.run, limits }), /too large to convert/);
  assert.equal(never.calls.length, 4);
  assert.ok(!fs.existsSync(out));
  fs.rmSync(dir, { recursive: true, force: true });
});

test('animatedWebpToGif: a slow animation is shrunk, not given extra frames', async () => {
  const dir = tmpDir();
  const info = { width: 400, height: 400, frames: 6, durations: Array(6).fill(500) };
  const limits = { bytes: 1500, side: 2048, pixelFrames: 60000000 };
  const ff = fakeFfmpeg((args, n) => (n === 1 ? makeGif({ frames: 6, pad: 4000 }) : makeGif({ frames: 6 })));
  await animatedWebpToGif({ input: 'in.webp', output: path.join(dir, 'o.gif'), info, runFfmpeg: ff.run, limits });
  const second = ff.calls[1][ff.calls[1].indexOf('-filter_complex') + 1];
  assert.ok(!second.includes('fps='));
  assert.match(second, /scale=/);
  fs.rmSync(dir, { recursive: true, force: true });
});

test('animatedWebpToGif: no usable ffmpeg gives a clear reason', async () => {
  const dir = tmpDir();
  const out = path.join(dir, 'o.gif');
  const info = { width: 16, height: 12, frames: 3, durations: [100, 100, 100] };
  const missing = async () => {
    throw Object.assign(new Error('spawn ffmpeg ENOENT'), { code: 'ENOENT', syscall: 'spawn ffmpeg' });
  };
  await assert.rejects(animatedWebpToGif({ input: 'i', output: out, info, runFfmpeg: missing }), /ffmpeg is not installed/);
  const crashes = async () => {
    throw new Error('Command failed: ffmpeg ... Invalid data found');
  };
  await assert.rejects(animatedWebpToGif({ input: 'i', output: out, info, runFfmpeg: crashes }), /ffmpeg could not convert/);
  // An ffmpeg without the animated decoder "succeeds" with a single frame.
  const oneFrame = fakeFfmpeg(() => makeGif({ frames: 1 }));
  await assert.rejects(animatedWebpToGif({ input: 'i', output: out, info, runFfmpeg: oneFrame.run }), /cannot read animated WebP/);
  const dropped = fakeFfmpeg(() => makeGif({ frames: 2 }));
  await assert.rejects(animatedWebpToGif({ input: 'i', output: out, info, runFfmpeg: dropped.run }), /cannot read animated WebP/);
  const garbage = fakeFfmpeg(() => Buffer.from('not a gif'));
  await assert.rejects(animatedWebpToGif({ input: 'i', output: out, info, runFfmpeg: garbage.run }), /cannot read animated WebP/);
  assert.ok(!fs.existsSync(out));
  await assert.rejects(animatedWebpToGif({ input: 'i', output: out, info: { width: 0, height: 0, frames: 3, durations: [] }, runFfmpeg: oneFrame.run }), /damaged/);
  fs.rmSync(dir, { recursive: true, force: true });
});

function folder() {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  return { root, dir, cacheDir: path.join(root, 'cache'), done: () => fs.rmSync(root, { recursive: true, force: true }) };
}

test('Library: animated WebP is offered as GIF, still WebP as JPEG or PNG', async () => {
  const t = folder();
  fs.writeFileSync(path.join(t.dir, 'anim.webp'), makeWebpContainer({ kind: 'animated', durations: [100, 200, 50] }));
  fs.writeFileSync(path.join(t.dir, 'photo.webp'), makeWebpContainer({ kind: 'lossy' }));
  fs.writeFileSync(path.join(t.dir, 'cutout.webp'), makeWebpContainer({ kind: 'extended', alpha: true }));
  fs.writeFileSync(path.join(t.dir, 'plain.png'), makePng());
  const sips = [];
  const ff = fakeFfmpeg(() => makeGif({ frames: 3, delays: [100, 200, 50] }));
  let changed = 0;
  const lib = new Library({
    dir: t.dir,
    cacheDir: t.cacheDir,
    runFfmpeg: ff.run,
    runSips: async (args) => {
      sips.push(args);
      fs.writeFileSync(args[args.indexOf('--out') + 1], args[2] === 'png' ? makePng() : Buffer.from([0xff, 0xd8, 0xff, 0xe0, 1, 2, 3, 4]));
    },
  });
  lib.onChange = () => changed++;
  assert.deepEqual(lib.scan(), ['plain.png'], 'nothing unconverted is offered');
  assert.deepEqual(lib.problems(), [
    { name: 'anim.webp', pending: true, reason: 'Converting…' },
    { name: 'cutout.webp', pending: true, reason: 'Converting…' },
    { name: 'photo.webp', pending: true, reason: 'Converting…' },
  ]);
  await lib.idle();
  assert.equal(changed, 3);
  assert.deepEqual(lib.scan(), ['anim.webp', 'cutout.webp', 'photo.webp', 'plain.png']);
  assert.deepEqual(lib.problems(), []);

  const anim = lib.get('anim.webp');
  assert.equal(anim.type, 'image/gif');
  assert.equal(anim.converted, true);
  assert.equal(anim.source, path.join(t.dir, 'anim.webp'));
  assert.ok(anim.file.startsWith(t.cacheDir + path.sep) && anim.file.endsWith('.gif'));
  assert.deepEqual(gifInfo(fs.readFileSync(anim.file)).delays, [100, 200, 50]);
  assert.equal(ff.calls.length, 1);
  assert.equal(ff.calls[0][ff.calls[0].indexOf('-i') + 1], path.join(t.dir, 'anim.webp'));

  assert.equal(lib.get('photo.webp').type, 'image/jpeg');
  assert.ok(lib.get('photo.webp').file.endsWith('.jpg'));
  assert.equal(lib.get('cutout.webp').type, 'image/png', 'transparency is kept');
  assert.ok(lib.get('cutout.webp').file.endsWith('.png'));
  assert.deepEqual(sips.map((a) => a[2]).sort(), ['jpeg', 'png']);

  lib.scan();
  await lib.idle();
  assert.equal(ff.calls.length + sips.length, 3, 'converted once');

  // Deleting the originals removes the converted copies.
  for (const n of ['anim.webp', 'photo.webp', 'cutout.webp']) fs.rmSync(path.join(t.dir, n));
  assert.deepEqual(lib.scan(), ['plain.png']);
  assert.deepEqual(fs.readdirSync(t.cacheDir), []);
  t.done();
});

test('Library: without a working converter WebP stays out, with the reason', async () => {
  const t = folder();
  fs.writeFileSync(path.join(t.dir, 'anim.webp'), makeWebpContainer({ kind: 'animated' }));
  fs.writeFileSync(path.join(t.dir, 'photo.webp'), makeWebpContainer({ kind: 'lossy' }));
  fs.writeFileSync(path.join(t.dir, 'phone.heic'), 'heic');
  fs.writeFileSync(path.join(t.dir, 'plain.png'), makePng());
  const logs = [];
  const lib = new Library({
    dir: t.dir,
    cacheDir: t.cacheDir,
    sipsPath: path.join(t.root, 'no-sips'),
    ffmpegPath: null,
    log: (m) => logs.push(m),
  });
  lib.scan();
  await lib.idle();
  assert.deepEqual(lib.scan(), ['plain.png']);
  assert.deepEqual(lib.problems(), [
    { name: 'anim.webp', pending: false, reason: 'Animated WebP has to be converted to GIF, and ffmpeg is not installed on this Mac' },
    { name: 'phone.heic', pending: false, reason: 'Could not convert this HEIC picture (sips is not available)' },
    { name: 'photo.webp', pending: false, reason: 'Could not convert this WebP picture (sips is not available)' },
  ]);
  assert.equal(lib.get('anim.webp'), null);
  assert.equal(logs.length, 3);
  lib.scan();
  await lib.idle();
  assert.equal(logs.length, 3, 'not retried on every scan');

  const broken = new Library({
    dir: t.dir,
    cacheDir: t.cacheDir,
    runSips: async () => {
      throw new Error('sips: Error 13');
    },
    runFfmpeg: async () => {
      throw new Error('ffmpeg exploded');
    },
  });
  broken.scan();
  await broken.idle();
  broken.scan();
  assert.deepEqual(broken.problems().map((p) => p.reason), [
    'ffmpeg could not convert this animated WebP',
    'Could not convert this HEIC picture (sips failed)',
    'Could not convert this WebP picture (sips failed)',
  ]);
  t.done();
});

test('Library: a .webp file that is not WebP is passed through like any other file', () => {
  const t = folder();
  fs.writeFileSync(path.join(t.dir, 'odd.webp'), makePng());
  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir, runSips: async () => {}, runFfmpeg: async () => {} });
  assert.deepEqual(lib.scan(), ['odd.webp']);
  assert.equal(lib.get('odd.webp').type, 'image/webp');
  assert.deepEqual(lib.problems(), []);
  t.done();
});

// ---------------------------------------------------------------- real tools

function tool(name) {
  for (const dir of ['/opt/homebrew/bin', '/usr/local/bin', '/usr/bin']) {
    const p = path.join(dir, name);
    if (fs.existsSync(p)) return p;
  }
  return null;
}

const ffmpeg = findFfmpeg();
const gif2webp = tool('gif2webp');
const cwebp = tool('cwebp');
const sips = fs.existsSync('/usr/bin/sips') ? '/usr/bin/sips' : null;

test('real conversion: animated WebP -> GIF keeps frame count and timing', { skip: !(ffmpeg && gif2webp) && 'needs ffmpeg and gif2webp' }, async () => {
  const t = folder();
  // A real animation with uneven timing: 4 slow frames, then 10 fast ones.
  const source = path.join(t.root, 'source.gif');
  execFileSync(ffmpeg, [
    '-hide_banner', '-loglevel', 'error', '-nostdin',
    '-f', 'lavfi', '-i', 'testsrc=size=120x90:rate=4:duration=1',
    '-f', 'lavfi', '-i', 'testsrc=size=120x90:rate=20:duration=0.5',
    '-filter_complex', '[0][1]concat=n=2:v=1,split[a][b];[a]palettegen[p];[b][p]paletteuse',
    '-fps_mode', 'passthrough', source,
  ]);
  const original = gifInfo(fs.readFileSync(source));
  assert.equal(original.frames, 14);
  execFileSync(gif2webp, ['-quiet', source, '-o', path.join(t.dir, 'saved from giphy.webp')]);
  const webp = webpInfo(fs.readFileSync(path.join(t.dir, 'saved from giphy.webp')));
  assert.equal(webp.animated, true);
  assert.equal(webp.frames, 14);
  assert.deepEqual(webp.durations, original.delays);

  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir });
  assert.deepEqual(lib.scan(), []);
  await lib.idle();
  assert.deepEqual(lib.scan(), ['saved from giphy.webp'], JSON.stringify(lib.problems()));
  const entry = lib.get('saved from giphy.webp');
  assert.equal(entry.type, 'image/gif');
  const data = fs.readFileSync(entry.file);
  const out = gifInfo(data);
  assert.equal(out.width, 120);
  assert.equal(out.height, 90);
  assert.equal(out.frames, 14);
  assert.deepEqual(out.delays, original.delays, 'every frame keeps its duration');
  assert.ok(fitsGifLimits(out, data.length));
  t.done();
});

test('real conversion: still WebP -> JPEG', { skip: !(sips && cwebp) && 'needs sips and cwebp' }, async () => {
  const t = folder();
  const opaque = path.join(t.root, 'opaque.png');
  fs.writeFileSync(opaque, makePng(40, 30, [10, 120, 200]));
  execFileSync(cwebp, ['-quiet', opaque, '-o', path.join(t.dir, 'opaque.webp')]);
  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir });
  lib.scan();
  await lib.idle();
  assert.deepEqual(lib.scan(), ['opaque.webp'], JSON.stringify(lib.problems()));
  const entry = lib.get('opaque.webp');
  assert.equal(entry.type, 'image/jpeg');
  const head = fs.readFileSync(entry.file).subarray(0, 3);
  assert.deepEqual([...head], [0xff, 0xd8, 0xff]);
  t.done();
});
