'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {
  Library,
  candidateNames,
  compareNames,
  contentTypeFor,
  isSafeName,
  looksLikeImage,
  placeUnique,
  sanitizeFilename,
} = require('../lib/pictures');
const { makePng, tmpDir } = require('../support/fakes');

test('sanitizeFilename keeps ordinary names and lower-cases the extension', () => {
  assert.equal(sanitizeFilename('IMG_0001.JPG'), 'IMG_0001.jpg');
  assert.equal(sanitizeFilename('Holiday photo (2).png'), 'Holiday photo (2).png');
  assert.equal(sanitizeFilename('été à Paris.webp'), 'été à Paris.webp');
  assert.equal(sanitizeFilename('日本語.gif'), '日本語.gif');
  assert.equal(sanitizeFilename('a.b.c.jpeg'), 'a.b.c.jpeg');
  assert.equal(sanitizeFilename('x.heic'), 'x.heic');
});

test('sanitizeFilename strips directories and dangerous characters', () => {
  assert.equal(sanitizeFilename('../../etc/passwd.png'), 'passwd.png');
  assert.equal(sanitizeFilename('..\\..\\windows\\evil.jpg'), 'evil.jpg');
  assert.equal(sanitizeFilename('/abs/path/pic.bmp'), 'pic.bmp');
  assert.equal(sanitizeFilename('a\0b.png'), 'a_b.png');
  assert.equal(sanitizeFilename('a\r\nb.png'), 'a__b.png');
  assert.equal(sanitizeFilename('<script>"x"&.png'), '_script__x__.png');
  assert.equal(sanitizeFilename('...hidden.png'), 'hidden.png');
  assert.equal(sanitizeFilename('.png'), 'picture.png');
  assert.equal(sanitizeFilename('..png'), 'picture.png');
  assert.equal(sanitizeFilename('  spaced   out  .png'), 'spaced out.png');
  assert.equal(sanitizeFilename('trailing. .png'), 'trailing.png');
});

test('sanitizeFilename refuses anything that is not an accepted image', () => {
  for (const bad of ['', 'noext', 'a.txt', 'a.png.exe', 'a.svg', 'a.html', 'png', 'a.', '..', '.', 'a.jpg/']) {
    assert.equal(sanitizeFilename(bad), null, bad);
  }
  assert.equal(sanitizeFilename(undefined), null);
  assert.equal(sanitizeFilename(42), null);
});

test('sanitizeFilename output is always a safe single path component', () => {
  const inputs = ['../../x.png', 'a/b/c.jpg', '....png', '‮gnp.exe.png', 'é.png', 'con:.png', 'a\tb.png', '~/.ssh/id.png'];
  for (const input of inputs) {
    const out = sanitizeFilename(input);
    assert.ok(out, input);
    assert.ok(isSafeName(out), `${input} -> ${out}`);
    assert.equal(path.basename(out), out);
    assert.ok(!/[\u0000-\u001f‪-‮]/.test(out), out);
  }
  // decomposed "e" + combining accent is normalised to one code point
  assert.equal(sanitizeFilename('é.png'), 'é.png');
});

test('sanitizeFilename limits the length in bytes', () => {
  const long = sanitizeFilename('x'.repeat(1000) + '.png');
  assert.ok(Buffer.byteLength(long) <= 200);
  assert.ok(long.endsWith('.png'));
  const emoji = sanitizeFilename('日'.repeat(500) + '.jpg');
  assert.ok(Buffer.byteLength(emoji) <= 200);
  assert.ok(emoji.endsWith('.jpg'));
});

test('isSafeName', () => {
  assert.ok(isSafeName('a.png'));
  assert.ok(isSafeName('a b.png'));
  for (const bad of ['', '.', '..', '.hidden.png', 'a/b.png', 'a\\b.png', 'a\0.png', '../a.png', null, 3]) {
    assert.ok(!isSafeName(bad), String(bad));
  }
});

test('candidateNames and placeUnique never overwrite', () => {
  const it = candidateNames('a.b.png');
  assert.deepEqual([it.next().value, it.next().value, it.next().value], ['a.b.png', 'a.b-1.png', 'a.b-2.png']);

  const dir = tmpDir();
  const put = (content) => {
    const tmp = path.join(dir, `.tmp-${Math.random()}`);
    fs.writeFileSync(tmp, content);
    return placeUnique(dir, tmp, 'pic.png');
  };
  assert.equal(put('one'), 'pic.png');
  assert.equal(put('two'), 'pic-1.png');
  assert.equal(put('three'), 'pic-2.png');
  assert.equal(fs.readFileSync(path.join(dir, 'pic.png'), 'utf8'), 'one');
  assert.equal(fs.readFileSync(path.join(dir, 'pic-1.png'), 'utf8'), 'two');
  assert.deepEqual(fs.readdirSync(dir).sort(), ['pic-1.png', 'pic-2.png', 'pic.png']);
  fs.rmSync(dir, { recursive: true, force: true });
});

test('looksLikeImage checks the magic number against the extension', () => {
  const png = makePng();
  assert.ok(looksLikeImage(png.subarray(0, 16), 'a.png'));
  assert.ok(!looksLikeImage(png.subarray(0, 16), 'a.jpg'));
  assert.ok(looksLikeImage(Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0, 0, 0, 0, 0, 0, 0, 0]), 'a.jpeg'));
  assert.ok(looksLikeImage(Buffer.from('GIF89a------'), 'a.gif'));
  assert.ok(looksLikeImage(Buffer.from('RIFF\0\0\0\0WEBPVP8 '), 'a.webp'));
  assert.ok(looksLikeImage(Buffer.from('BM\0\0\0\0\0\0\0\0\0\0'), 'a.bmp'));
  assert.ok(looksLikeImage(Buffer.from('\0\0\0\x18ftypheic\0\0\0\0', 'latin1'), 'a.heic'));
  assert.ok(!looksLikeImage(Buffer.from('<html><body>hello</body>'), 'a.png'));
  assert.ok(!looksLikeImage(Buffer.from('short'), 'a.png'));
  assert.ok(!looksLikeImage(Buffer.alloc(0), 'a.png'));
});

test('contentTypeFor and compareNames', () => {
  assert.equal(contentTypeFor('a.JPG'), 'image/jpeg');
  assert.equal(contentTypeFor('a.jpeg'), 'image/jpeg');
  assert.equal(contentTypeFor('a.png'), 'image/png');
  assert.equal(contentTypeFor('a.webp'), 'image/webp');
  assert.equal(contentTypeFor('a.gif'), 'image/gif');
  assert.equal(contentTypeFor('a.bmp'), 'image/bmp');
  assert.deepEqual(['b.png', 'A.png', 'a.png', 'C.png'].sort(compareNames), ['A.png', 'a.png', 'b.png', 'C.png']);
});

function setup() {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  const cacheDir = path.join(root, 'cache');
  fs.mkdirSync(dir);
  return { root, dir, cacheDir, done: () => fs.rmSync(root, { recursive: true, force: true }) };
}

test('Library lists only image files, sorted, ignoring dotfiles, folders and symlinks', () => {
  const t = setup();
  const png = makePng();
  for (const n of ['b.png', 'a.JPG', 'c.webp', 'd.gif', 'e.bmp', 'f.jpeg', '.hidden.png', 'notes.txt', 'noext']) {
    fs.writeFileSync(path.join(t.dir, n), png);
  }
  fs.mkdirSync(path.join(t.dir, 'folder.png'));
  fs.mkdirSync(path.join(t.dir, 'sub'));
  fs.writeFileSync(path.join(t.dir, 'sub', 'nested.png'), png);
  const secret = path.join(t.root, 'secret.txt');
  fs.writeFileSync(secret, 'secret');
  fs.symlinkSync(secret, path.join(t.dir, 'link.png'));
  fs.symlinkSync(path.join(t.dir, 'b.png'), path.join(t.dir, 'link2.png'));

  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir, runSips: async () => {} });
  assert.deepEqual(lib.scan(), ['a.JPG', 'b.png', 'c.webp', 'd.gif', 'e.bmp', 'f.jpeg']);
  const a = lib.get('a.JPG');
  assert.equal(a.type, 'image/jpeg');
  assert.equal(a.size, png.length);
  assert.equal(a.file, path.join(t.dir, 'a.JPG'));
  assert.equal(typeof a.mtime, 'number');
  for (const n of ['link.png', 'link2.png', '.hidden.png', 'notes.txt', 'sub/nested.png', '../secret.txt', 'folder.png', '', null, undefined]) {
    assert.equal(lib.get(n), null, String(n));
  }
  // Prototype keys are not pictures either.
  assert.equal(lib.get('constructor'), null);
  assert.equal(lib.get('__proto__'), null);
  t.done();
});

test('Library picks up added and removed files on the next scan', () => {
  const t = setup();
  const lib = new Library({ dir: t.dir, cacheDir: t.cacheDir, runSips: async () => {} });
  assert.deepEqual(lib.scan(), []);
  fs.writeFileSync(path.join(t.dir, 'one.png'), makePng());
  assert.deepEqual(lib.scan(), ['one.png']);
  fs.writeFileSync(path.join(t.dir, 'two.png'), makePng());
  fs.rmSync(path.join(t.dir, 'one.png'));
  assert.deepEqual(lib.scan(), ['two.png']);
  assert.equal(lib.get('one.png'), null);
  // A missing folder is an empty listing, not a crash.
  fs.rmSync(t.dir, { recursive: true });
  assert.deepEqual(lib.scan(), []);
  t.done();
});

test('Library offers HEIC files as JPEG once sips has converted them', async () => {
  const t = setup();
  fs.writeFileSync(path.join(t.dir, 'phone.HEIC'), 'heic-bytes');
  fs.writeFileSync(path.join(t.dir, 'plain.png'), makePng());
  const calls = [];
  let changed = 0;
  const lib = new Library({
    dir: t.dir,
    cacheDir: t.cacheDir,
    runSips: async (args) => {
      calls.push(args);
      fs.writeFileSync(args[args.indexOf('--out') + 1], 'jpeg-bytes');
    },
  });
  lib.onChange = () => changed++;
  assert.deepEqual(lib.scan(), ['plain.png'], 'not listed until converted');
  await lib.idle();
  assert.equal(changed, 1);
  assert.equal(calls.length, 1);
  assert.deepEqual(calls[0].slice(0, 4), ['-s', 'format', 'jpeg', '-s']);
  assert.ok(calls[0].includes(path.join(t.dir, 'phone.HEIC')));

  assert.deepEqual(lib.scan(), ['phone.HEIC', 'plain.png']);
  const e = lib.get('phone.HEIC');
  assert.equal(e.type, 'image/jpeg');
  assert.equal(e.converted, true);
  assert.equal(e.source, path.join(t.dir, 'phone.HEIC'));
  assert.ok(e.file.startsWith(t.cacheDir + path.sep));
  assert.equal(fs.readFileSync(e.file, 'utf8'), 'jpeg-bytes');
  assert.equal(e.size, 'jpeg-bytes'.length);
  lib.scan();
  await lib.idle();
  assert.equal(calls.length, 1, 'converted only once');

  // Removing the original removes the cached conversion.
  fs.rmSync(path.join(t.dir, 'phone.HEIC'));
  assert.deepEqual(lib.scan(), ['plain.png']);
  assert.deepEqual(fs.readdirSync(t.cacheDir), []);
  t.done();
});

test('Library skips HEIC files quietly when sips fails or is missing', async () => {
  const t = setup();
  fs.writeFileSync(path.join(t.dir, 'phone.heic'), 'heic-bytes');
  fs.writeFileSync(path.join(t.dir, 'plain.png'), makePng());
  let calls = 0;
  const logs = [];
  const failing = new Library({
    dir: t.dir,
    cacheDir: t.cacheDir,
    log: (m) => logs.push(m),
    runSips: async () => {
      calls++;
      throw new Error('boom');
    },
  });
  failing.scan();
  await failing.idle();
  assert.deepEqual(failing.scan(), ['plain.png']);
  await failing.idle();
  assert.equal(calls, 1, 'a failed conversion is not retried on every scan');
  assert.equal(logs.length, 1);

  const missing = new Library({ dir: t.dir, cacheDir: t.cacheDir, sipsPath: path.join(t.root, 'no-such-sips') });
  missing.scan();
  await missing.idle();
  assert.deepEqual(missing.scan(), ['plain.png']);
  assert.equal(await missing.thumbnail(missing.get('plain.png')), null);
  t.done();
});

test('Library.thumbnail caches its result and falls back to null on failure', async () => {
  const t = setup();
  fs.writeFileSync(path.join(t.dir, 'a.png'), makePng());
  let calls = 0;
  const lib = new Library({
    dir: t.dir,
    cacheDir: t.cacheDir,
    runSips: async (args) => {
      calls++;
      fs.writeFileSync(args[args.indexOf('--out') + 1], 'thumb');
    },
  });
  lib.scan();
  const [one, two] = await Promise.all([lib.thumbnail(lib.get('a.png')), lib.thumbnail(lib.get('a.png'))]);
  assert.equal(one, two);
  assert.equal(fs.readFileSync(one, 'utf8'), 'thumb');
  assert.equal(await lib.thumbnail(lib.get('a.png')), one);
  assert.equal(calls, 1);
  lib.scan();
  assert.ok(fs.existsSync(one), 'thumbnails of listed pictures survive a scan');
  t.done();
});
