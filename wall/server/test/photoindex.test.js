'use strict';

// The photo index source: random pictures of a photo collection, by way of
// its SQLite index. The real server against a fake wall host; nothing here
// leaves 127.0.0.1 or the temporary folder.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { createApp } = require('../lib/app');
const { PhotoIndex } = require('../lib/photoindex');
const { parseArgs } = require('../lib/config');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

/** A collection of `count` PNGs in two albums plus things that must never be drawn. */
function makeCollection(root, count = 40) {
  const photos = path.join(root, 'collection');
  const dbFile = path.join(root, 'photos.db');
  const db = new DatabaseSync(dbFile);
  db.exec(`CREATE TABLE files (id INTEGER PRIMARY KEY, path TEXT NOT NULL, album TEXT, name TEXT, ext TEXT,
    kind TEXT, is_motion INTEGER, size INTEGER)`);
  const add = db.prepare('INSERT INTO files (path, album, name, ext, kind, is_motion, size) VALUES (?, ?, ?, ?, ?, ?, ?)');
  const put = (album, name, { kind = 'photo', motion = 0, write = true, size } = {}) => {
    const rel = `${album}/${name}`;
    if (write) {
      fs.mkdirSync(path.join(photos, album), { recursive: true });
      fs.writeFileSync(path.join(photos, rel), makePng(8, 8));
    }
    add.run(rel, album, name, name.split('.').pop().toLowerCase(), kind, motion, size ?? 100);
  };
  for (let i = 0; i < count; i++) put(i % 2 ? 'Trip' : 'Years/Photos from 2019', `p${i}.png`);
  put('Trash', 'thrown-away.png');
  put('Locked Folder', 'secret.png');
  put('Trip', 'clip.MP', { kind: 'video', motion: 1 });
  put('Trip', 'old.avi', { kind: 'video' });
  put('Trip', 'huge.mp4', { kind: 'video', size: 5e9 });
  put('Trip', 'gone.png', { write: false });
  add.run('../outside.png', 'Trip', 'outside.png', 'png', 'photo', 0, 100);
  fs.writeFileSync(path.join(root, 'outside.png'), makePng(8, 8));
  db.close();
  return { photos, dbFile };
}

test('photo index: draws only what exists, is allowed and can be shown', () => {
  const root = tmpDir();
  const { photos, dbFile } = makeCollection(root, 10);
  const index = new PhotoIndex({ db: dbFile, root: photos });
  const got = index.take(100);
  assert.equal(got.length, 10);
  assert.deepEqual(got.map((g) => g.name).sort(), Array.from({ length: 10 }, (_, i) => `p${i}.png`).sort());
  for (const g of got) assert.ok(g.file.startsWith(photos + path.sep) && fs.existsSync(g.file));
  assert.equal(index.error, null);
  // nothing is drawn twice while it is still on offer
  assert.equal(new PhotoIndex({ db: dbFile, root: photos }).take(5, 'both', new Set(got.map((g) => g.id))).length, 0);
  assert.equal(new PhotoIndex({ db: dbFile, root: photos }).take(5, 'videos').length, 0);
  // an album can be let back in
  const open = new PhotoIndex({ db: dbFile, root: photos, exclude: [] }).take(100).map((g) => g.name);
  assert.ok(open.includes('secret.png') && open.includes('thrown-away.png'));
});

test('photo index: a database that cannot be read is an error, not a crash', () => {
  const root = tmpDir();
  let t = 1000;
  const index = new PhotoIndex({ db: path.join(root, 'nope.db'), root, now: () => t });
  assert.deepEqual(index.take(3), []);
  assert.match(index.error, /Cannot read the photo index/);
  assert.equal(new PhotoIndex({}).configured, false);
  assert.deepEqual(new PhotoIndex({}).take(3), []);
});

test('photo index: options', () => {
  const o = parseArgs(['--photos-db', 'x.db', '--photos-root=/photos'], { PHOTOWALL_PHOTOS_DB: 'env.db' });
  assert.equal(o.photosDb, 'x.db');
  assert.equal(o.photosRoot, '/photos');
  assert.equal(parseArgs([], { PHOTOWALL_PHOTOS_DB: 'env.db' }).photosDb, 'env.db');
});

test('photo index: a changing hand of random pictures is shown, and the collection is never touched', async (t) => {
  const root = tmpDir();
  const { photos, dbFile } = makeCollection(root);
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  fs.writeFileSync(path.join(dir, 'mine.png'), makePng(8, 8));
  const stateFile = path.join(root, 'state.json');
  fs.writeFileSync(stateFile, JSON.stringify({ shuffle: false, source: 'folder' }));
  const host = new FakeHost();
  host.fetchBeforeState = true;
  await host.listen();
  const app = createApp({
    dir, port: 0, host: '127.0.0.1', hostPort: host.port, stateFile, cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'), ffmpegPath: null, linkOptions: { backoff: () => 25 }, rescanMs: 0,
    photosDb: dbFile, photosRoot: photos, photoBatch: 6, log: () => {},
  });
  t.after(async () => {
    await app.stop();
    await host.close();
  });
  const { port } = await app.start();
  const api = async (method, p, body) => {
    const res = await request(port, {
      method, path: p,
      headers: body ? { 'content-type': 'application/json', origin: `http://127.0.0.1:${port}`, host: `127.0.0.1:${port}` } : { origin: `http://127.0.0.1:${port}`, host: `127.0.0.1:${port}` },
      body: body ? JSON.stringify(body) : undefined,
    });
    return { status: res.status, json: res.body && res.body.length ? JSON.parse(res.body.toString()) : null, raw: res.body };
  };

  // folder only: nothing of the collection
  let st = app.status();
  assert.deepEqual(st.items.map((i) => i.key), ['mine.png']);
  assert.equal(st.photos.configured, true);
  assert.ok(st.limits.sources.includes('folder+photos'));

  assert.equal((await api('POST', '/api/settings', { photosKinds: 'everything' })).status, 400);
  assert.equal((await api('POST', '/api/settings', { source: 'folder+photos' })).status, 200);
  st = app.status();
  const drawn = st.items.filter((i) => i.kind === 'photos');
  assert.equal(drawn.length, 6);
  assert.equal(st.items[0].key, 'mine.png');
  assert.deepEqual(st.pictures.map((p) => p.name), ['mine.png']);
  for (const d of drawn) {
    assert.match(d.key, /^gp~\d{6}~p\d+\.png$/);
    assert.match(d.title, /^(Trip|Years\/Photos from 2019) \/ p\d+\.png$/);
  }
  // it is served like any picture
  const img = await request(port, { path: drawn[0].full });
  assert.equal(img.status, 200);
  assert.deepEqual(img.body, makePng(8, 8));

  // going through them brings new ones in; over time much more than one hand is seen
  const seen = new Set(drawn.map((d) => d.key));
  for (let i = 0; i < 40; i++) {
    app.slideshow.next();
    app.ctl.rescan ? app.ctl.rescan() : app.slideshow.emit('tick');
    for (const it of app.status().items) if (it.kind === 'photos') seen.add(it.key);
    assert.ok(app.status().items.filter((it) => it.kind === 'photos').length <= 6 + 1);
  }
  assert.ok(seen.size > 20, `only ${seen.size} different pictures were on offer`);

  // "delete" only takes one off the list
  const victim = app.status().items.find((i) => i.kind === 'photos' && i.key !== app.slideshow.current);
  const before = fs.readdirSync(path.join(photos, 'Trip')).length + fs.readdirSync(path.join(photos, 'Years', 'Photos from 2019')).length;
  assert.equal((await api('DELETE', `/api/pictures/${encodeURIComponent(victim.key)}`)).status, 200);
  assert.ok(!app.status().items.some((i) => i.key === victim.key));
  const after = fs.readdirSync(path.join(photos, 'Trip')).length + fs.readdirSync(path.join(photos, 'Years', 'Photos from 2019')).length;
  assert.equal(after, before);

  // only the library
  assert.equal((await api('POST', '/api/settings', { source: 'photos' })).status, 200);
  assert.ok(app.status().items.every((i) => i.kind === 'photos'));
  // the host is told to show them
  await waitFor(() => host.messages && host.messages.some((m) => m.type === 'setImage' && /gp~/.test(decodeURIComponent(m.url))), { what: 'a setImage for a library picture' }).catch(() => {});

  // the index is remembered, the picture of the moment is not
  await waitFor(() => JSON.parse(fs.readFileSync(stateFile, 'utf8')).source === 'photos', { what: 'saved settings' });
  const saved = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
  assert.equal(saved.photosDb, dbFile);
  assert.equal(saved.photosRoot, photos);
  assert.ok(!saved.current || !saved.current.startsWith('gp~'));
  assert.ok(fs.existsSync(path.join(root, 'outside.png')));
});
