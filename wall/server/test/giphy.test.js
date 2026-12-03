'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const { Giphy, cleanQuery, isGiphyId, isGiphyKey, mediaUrlChecker, parseItems, pickRendition } = require('../lib/giphy');
const { FakeGiphy, fakeTimers, makeGif, makePng, tmpDir, waitFor } = require('../support/fakes');

const KEY = 'TESTKEY0123456789';

async function setup(t, { options = {}, search, trending } = {}) {
  const fake = new FakeGiphy({ key: KEY });
  fake.trending = trending || [{ id: 'trendA' }, { id: 'trendB' }];
  fake.search = search || [{ id: 'catA' }, { id: 'catB' }, { id: 'catC' }];
  const base = await fake.listen();
  const root = tmpDir();
  const timers = fakeTimers(1000000);
  const logs = [];
  let changes = 0;
  const giphy = new Giphy({ cacheDir: root, baseUrl: base, timers, now: timers.now, log: (m) => logs.push(m), ...options });
  giphy.onChange = () => changes++;
  t.after(async () => {
    giphy.close();
    await fake.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  const settled = () => waitFor(() => giphy.state === 'ok' || giphy.state === 'error', { what: 'giphy answer' });
  return { fake, base, root, timers, logs, giphy, settled, changes: () => changes };
}

test('ids, keys and queries are validated', () => {
  for (const ok of ['3o7TKSjRrfIPjeiVyM', 'abc', 'A1', 'x'.repeat(64)]) assert.ok(isGiphyId(ok), ok);
  for (const bad of ['', '..', 'a/b', 'a.gif', '../x', 'a b', 'a%2Fb', 'x'.repeat(65), 'é', null, 5, 'a\0']) assert.ok(!isGiphyId(bad), String(bad));
  assert.ok(isGiphyKey(KEY));
  for (const bad of ['', 'short', 'has space in it', 'a&b=c12345678', 'x'.repeat(129), null]) assert.ok(!isGiphyKey(bad), String(bad));
  assert.equal(cleanQuery('  funny   cats \n'), 'funny cats');
  assert.equal(cleanQuery('a\0b\tc'), 'a b c');
  assert.equal(cleanQuery('x'.repeat(500)).length, 100);
  assert.equal(cleanQuery(''), '');
  assert.equal(cleanQuery(5), null);
});

test('only GIPHY addresses (or the configured test base) may be fetched', () => {
  const real = mediaUrlChecker('https://api.giphy.com');
  for (const ok of ['https://media.giphy.com/media/abc/giphy.gif', 'https://media0.giphy.com/x.gif?cid=1', 'https://giphy.com/x', 'https://i.GIPHY.com/x.gif']) {
    assert.ok(real(ok), ok);
  }
  const bad = [
    'http://media.giphy.com/media/abc/giphy.gif',
    'https://evilgiphy.com/x.gif',
    'https://giphy.com.evil.example/x.gif',
    'https://media.giphy.com@evil.example/x.gif',
    'https://user:pw@media.giphy.com/x.gif',
    'https://127.0.0.1/x.gif',
    'http://127.0.0.1:47900/api/next',
    'http://192.168.1.50:47802/image/1',
    'http://169.254.169.254/latest/meta-data',
    'file:///etc/passwd',
    'ftp://media.giphy.com/x.gif',
    'javascript:alert(1)',
    'data:image/gif;base64,AAAA',
    '//media.giphy.com/x.gif',
    '/media/x.gif',
    '',
    null,
  ];
  for (const b of bad) assert.ok(!real(b), String(b));

  const local = mediaUrlChecker('http://127.0.0.1:5555');
  assert.ok(local('http://127.0.0.1:5555/media/a/giphy.gif'));
  assert.ok(local('https://media.giphy.com/media/abc/giphy.gif'));
  assert.ok(!local('http://127.0.0.1:5556/media/a/giphy.gif'), 'another port is another origin');
  assert.ok(!local('http://localhost:5555/media/a/giphy.gif'));
  assert.ok(!local('http://192.168.1.50:47802/image/1'));
});

test('parseItems keeps well-formed GIFs and drops the rest', () => {
  const allowed = mediaUrlChecker('https://api.giphy.com');
  const gif = (id, extra = {}) => ({
    id,
    title: `T ${id}`,
    images: {
      original: { url: `https://media.giphy.com/media/${id}/giphy.gif`, width: '480', height: '270', size: '1000', frames: '20', webp: 'https://media.giphy.com/x.webp', mp4: 'https://media.giphy.com/x.mp4' },
      fixed_width_still: { url: `https://media.giphy.com/media/${id}/200w_s.gif` },
    },
    ...extra,
  });
  const items = parseItems(
    {
      data: [
        gif('good1'),
        gif('../evil'),
        gif('bad id'),
        gif('good1'), // duplicate
        { id: 'noimages' },
        gif('offsite', { images: { original: { url: 'https://evil.example/x.gif' } } }),
        gif('plainhttp', { images: { original: { url: 'http://media.giphy.com/x.gif' } } }),
        gif('nothumb', { images: { original: { url: 'https://media.giphy.com/media/n/giphy.gif' }, fixed_width_still: { url: 'https://evil.example/s.gif' } } }),
        gif('titled', { title: '  <b>Hi</b>‮\n there  ' }),
        gif('untitled', { title: '' }),
        null,
        'junk',
      ],
    },
    allowed,
  );
  assert.deepEqual(items.map((i) => i.id), ['good1', 'nothumb', 'titled', 'untitled']);
  assert.deepEqual(items[0], {
    id: 'good1',
    title: 'T good1',
    mediaUrl: 'https://media.giphy.com/media/good1/giphy.gif',
    thumb: 'https://media.giphy.com/media/good1/200w_s.gif',
  });
  assert.equal(items[1].thumb, null);
  assert.equal(items[2].title, '<b>Hi</b> there');
  assert.equal(items[3].title, 'GIPHY untitled');
  assert.ok(items.every((i) => i.mediaUrl.endsWith('.gif')), 'always the GIF rendition');
  assert.deepEqual(parseItems({}, allowed), []);
  assert.deepEqual(parseItems(null, allowed), []);
  assert.deepEqual(parseItems({ data: 'x' }, allowed), []);
  const many = { data: Array.from({ length: 80 }, (_, i) => gif(`id${i}`)) };
  assert.equal(parseItems(many, allowed).length, 50);
});

test('pickRendition prefers the original unless the wall could not animate it', () => {
  const allowed = () => true;
  const images = {
    original: { url: 'o', width: '480', height: '270', frames: '50', size: '2000000' },
    downsized_large: { url: 'dl' },
    downsized: { url: 'd' },
  };
  assert.equal(pickRendition(images, allowed), 'o');
  assert.equal(pickRendition({ ...images, original: { ...images.original, size: String(25 * 1024 * 1024) } }, allowed), 'dl');
  assert.equal(pickRendition({ ...images, original: { ...images.original, width: '1000', height: '1000', frames: '100' } }, allowed), 'dl');
  assert.equal(pickRendition({ original: { url: 'o', size: String(25 * 1024 * 1024) }, downsized: { url: 'd' } }, allowed), 'd');
  assert.equal(pickRendition({ original: { url: 'o', size: String(25 * 1024 * 1024) } }, allowed), 'o');
  assert.equal(pickRendition({ original: { url: 'o' } }, allowed), 'o');
  assert.equal(pickRendition({}, allowed), null);
  assert.equal(pickRendition({ original: { url: 'o' } }, () => false), null);
});

test('off and without a key nothing is requested', async (t) => {
  const c = await setup(t);
  assert.equal(c.giphy.state, 'off');
  c.giphy.configure({ enabled: false, key: KEY, query: 'cats', rating: 'g' });
  assert.equal(c.giphy.state, 'off');
  c.giphy.configure({ enabled: true, key: '', query: 'cats', rating: 'g' });
  assert.equal(c.giphy.state, 'no-key');
  assert.match(c.giphy.error.message, /API key/);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(c.fake.requests.length, 0);
  assert.equal(c.timers.pending(), 0);
  assert.deepEqual(c.giphy.items, []);
});

test('search: query, rating and limit are sent; items come back in API order', async (t) => {
  const c = await setup(t);
  c.giphy.configure({ enabled: true, key: KEY, query: 'funny cats', rating: 'pg' });
  await c.settled();
  assert.equal(c.giphy.state, 'ok');
  assert.equal(c.giphy.error, null);
  assert.deepEqual(c.fake.requests, [{ path: '/v1/gifs/search', query: { api_key: KEY, q: 'funny cats', limit: '50', rating: 'pg' } }]);
  assert.deepEqual(c.giphy.items.map((i) => i.id), ['catA', 'catB', 'catC']);
  assert.equal(c.giphy.items[0].title, 'Title catA');
  assert.equal(c.giphy.items[0].thumb, `${c.base}/media/catA/200w_s.gif`);
  assert.deepEqual(c.giphy.status(), { state: 'ok', error: null, count: 3, fetchedAt: c.timers.now() });
  assert.equal(c.changes(), 1);
  assert.equal(c.fake.mediaRequests.length, 0, 'nothing is downloaded until it is needed');
});

test('an empty query asks for trending', async (t) => {
  const c = await setup(t);
  c.giphy.configure({ enabled: true, key: KEY, query: '', rating: 'g' });
  await c.settled();
  assert.deepEqual(c.fake.requests, [{ path: '/v1/gifs/trending', query: { api_key: KEY, limit: '50', rating: 'g' } }]);
  assert.deepEqual(c.giphy.items.map((i) => i.id), ['trendA', 'trendB']);
});

test('the list is refreshed every 30 minutes and when query, rating or key change', async (t) => {
  const c = await setup(t);
  const cfg = { enabled: true, key: KEY, query: 'cats', rating: 'g' };
  c.giphy.configure(cfg);
  await c.settled();
  c.giphy.configure(cfg);
  c.giphy.configure({ ...cfg });
  assert.equal(c.fake.requests.length, 1, 'unchanged settings do not refetch');

  c.timers.advance(30 * 60 * 1000 - 1);
  assert.equal(c.fake.requests.length, 1);
  c.fake.search = [{ id: 'catB' }, { id: 'catD' }];
  c.timers.advance(1);
  await waitFor(() => c.fake.requests.length === 2, { what: 'scheduled refresh' });
  await waitFor(() => c.giphy.items.length === 2);
  assert.deepEqual(c.giphy.items.map((i) => i.id), ['catB', 'catD']);

  c.giphy.configure({ ...cfg, rating: 'r' });
  await waitFor(() => c.fake.requests.length === 3);
  assert.equal(c.fake.requests[2].query.rating, 'r');
  c.giphy.configure({ ...cfg, rating: 'r', query: 'dogs' });
  await waitFor(() => c.fake.requests.length === 4);
  assert.equal(c.fake.requests[3].query.q, 'dogs');
  c.giphy.configure({ ...cfg, rating: 'nonsense', query: 'dogs' });
  await waitFor(() => c.fake.requests.length === 5);
  assert.equal(c.fake.requests[4].query.rating, 'g', 'unknown ratings fall back to g');

  // Turning the source off stops everything and empties the list.
  await c.settled();
  c.giphy.configure({ ...cfg, enabled: false });
  assert.equal(c.giphy.state, 'off');
  assert.deepEqual(c.giphy.items, []);
  assert.equal(c.timers.pending(), 0);
  c.timers.advance(2 * 60 * 60 * 1000);
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(c.fake.requests.length, 5);
});

test('a rejected key (401) is reported and never leaks', async (t) => {
  const c = await setup(t);
  const wrong = 'WRONGKEY99999999';
  c.giphy.configure({ enabled: true, key: KEY, query: '', rating: 'g' });
  await c.settled();
  assert.equal(c.giphy.items.length, 2);
  c.giphy.configure({ enabled: true, key: wrong, query: '', rating: 'g' });
  await waitFor(() => c.giphy.state === 'error', { what: '401' });
  assert.equal(c.giphy.error.message, 'GIPHY rejected the API key');
  assert.deepEqual(c.giphy.items, [], 'a bad key shows nothing');
  const everything = JSON.stringify([c.logs, c.giphy.status(), c.giphy.error]);
  assert.ok(!everything.includes(wrong) && !everything.includes(KEY));
  assert.ok(!everything.includes('api_key'));
  // It is not hammered: the next try is the regular refresh.
  c.timers.advance(29 * 60 * 1000);
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(c.fake.requests.length, 2);
});

test('rate limit (429): the previous list is kept and retries back off', async (t) => {
  const c = await setup(t);
  c.giphy.configure({ enabled: true, key: KEY, query: 'cats', rating: 'g' });
  await c.settled();
  const before = c.giphy.items.map((i) => i.id);

  c.fake.mode = '429';
  c.timers.advance(30 * 60 * 1000);
  await waitFor(() => c.giphy.state === 'error', { what: '429' });
  assert.match(c.giphy.error.message, /rate limit/);
  assert.deepEqual(c.giphy.items.map((i) => i.id), before);
  assert.equal(c.fake.requests.length, 2);

  // Backoff: 1 min, then 2 min, then 4 min...
  c.timers.advance(59000);
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(c.fake.requests.length, 2);
  c.timers.advance(1000);
  await waitFor(() => c.fake.requests.length === 3);
  await waitFor(() => c.timers.pending() === 1);
  c.timers.advance(119000);
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(c.fake.requests.length, 3);
  c.timers.advance(1000);
  await waitFor(() => c.fake.requests.length === 4);
  await waitFor(() => c.timers.pending() === 1);

  // Retry-After is honoured.
  c.fake.retryAfter = 600;
  c.timers.advance(4 * 60000);
  await waitFor(() => c.fake.requests.length === 5);
  await waitFor(() => c.timers.pending() === 1);
  c.timers.advance(599000);
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(c.fake.requests.length, 5);

  // Recovery clears the error.
  c.fake.mode = 'ok';
  c.fake.search = [{ id: 'catZ' }];
  c.timers.advance(1000);
  await waitFor(() => c.giphy.state === 'ok', { what: 'recovery' });
  assert.equal(c.giphy.error, null);
  assert.deepEqual(c.giphy.items.map((i) => i.id), ['catZ']);
});

test('server errors, garbage and an unreachable API keep the list and are reported', async (t) => {
  const c = await setup(t);
  c.giphy.configure({ enabled: true, key: KEY, query: 'cats', rating: 'g' });
  await c.settled();

  c.fake.mode = '500';
  await c.giphy.refresh();
  assert.equal(c.giphy.error.message, 'GIPHY request failed (HTTP 500)');
  assert.equal(c.giphy.items.length, 3);

  c.fake.mode = 'garbage';
  await c.giphy.refresh();
  assert.equal(c.giphy.error.message, 'GIPHY sent an unusable answer');
  assert.equal(c.giphy.items.length, 3);

  await c.fake.close();
  await c.giphy.refresh();
  assert.equal(c.giphy.error.message, 'GIPHY could not be reached');
  assert.equal(c.giphy.items.length, 3);
  assert.ok(!JSON.stringify(c.logs).includes(KEY), 'the key is not in any log line');
  assert.ok(!JSON.stringify(c.logs).includes('api_key='));
});

test('a redirecting API is not followed', async (t) => {
  const c = await setup(t);
  const elsewhere = http.createServer((req, res) => {
    res.writeHead(302, { Location: `${c.base}/v1/gifs/trending?api_key=${KEY}` });
    res.end();
  });
  await new Promise((r) => elsewhere.listen(0, '127.0.0.1', r));
  t.after(() => new Promise((r) => elsewhere.close(r)));
  const giphy = new Giphy({ cacheDir: c.root, baseUrl: `http://127.0.0.1:${elsewhere.address().port}`, timers: c.timers, now: c.timers.now });
  giphy.configure({ enabled: true, key: KEY, query: '', rating: 'g' });
  await waitFor(() => giphy.state === 'error');
  assert.equal(c.fake.requests.length, 0);
  giphy.close();
});

test('items are downloaded into the cache once, byte for byte', async (t) => {
  const body = makeGif({ frames: 4, delays: [70, 130], pad: 5000 });
  const c = await setup(t, { search: [{ id: 'catA', body }, { id: 'catB' }] });
  c.giphy.configure({ enabled: true, key: KEY, query: 'cats', rating: 'g' });
  await c.settled();

  assert.equal(c.giphy.cached('catA'), null);
  const results = await Promise.all([c.giphy.ensure('catA'), c.giphy.ensure('catA')]);
  assert.deepEqual(results, [true, true]);
  assert.equal(await c.giphy.ensure('catA'), true);
  assert.deepEqual(c.fake.mediaRequests, ['/media/catA/giphy.gif'], 'one download');
  const file = c.giphy.cached('catA');
  assert.equal(file.file, path.join(c.root, 'giphy', 'catA.gif'));
  assert.equal(file.size, body.length);
  assert.ok(fs.readFileSync(file.file).equals(body), 'the original GIF bytes are intact');
  assert.deepEqual(fs.readdirSync(path.join(c.root, 'giphy')), ['catA.gif']);

  assert.equal(await c.giphy.ensure('unknown'), false);
  assert.equal(await c.giphy.ensure('../catA'), false);
  assert.equal(c.giphy.cached('../catA'), null);
  assert.ok(c.giphy.known('catB'));
  assert.ok(!c.giphy.known('unknown'));
  assert.ok(!c.giphy.known('../catA'));
});

test('oversized, non-GIF and off-site items are dropped from the list', async (t) => {
  const search = [
    { id: 'good' },
    { id: 'huge', body: makeGif({ pad: 20000 }) },
    { id: 'hugeStream', body: makeGif({ pad: 20000 }), noLength: true },
    { id: 'html', body: Buffer.from('<html><body>not a gif</body></html>') },
    { id: 'png', body: makePng() },
    { id: 'webp', body: Buffer.from('RIFF\x10\0\0\0WEBPVP8 ', 'latin1'), type: 'image/webp' },
    { id: 'mp4', body: Buffer.from('\0\0\0\x18ftypmp42\0\0\0\0', 'latin1'), type: 'video/mp4' },
    { id: 'empty', body: Buffer.alloc(0) },
    { id: 'hop', redirect: 'http://127.0.0.1:1/internal.gif' },
    { id: 'hopMeta', redirect: 'http://169.254.169.254/latest/meta-data/' },
    { id: 'gone', mediaUrl: null },
  ];
  const c = await setup(t, { search, options: { maxBytes: 8192 } });
  search.find((i) => i.id === 'gone').mediaUrl = `${c.base}/media/doesnotexist/giphy.gif`;
  c.giphy.configure({ enabled: true, key: KEY, query: 'x', rating: 'g' });
  await c.settled();
  assert.equal(c.giphy.items.length, search.length);

  const expected = {
    huge: /larger than/,
    hugeStream: /larger than/,
    html: /not a GIF/,
    png: /not a GIF/,
    webp: /not a GIF/,
    mp4: /not a GIF/,
    empty: /not a GIF/,
    hop: /not a GIPHY address/,
    hopMeta: /not a GIPHY address/,
    gone: /HTTP 404/,
  };
  for (const [id, why] of Object.entries(expected)) {
    assert.equal(await c.giphy.ensure(id), false, id);
    assert.match(c.giphy.problem(id), why, id);
    assert.equal(c.giphy.cached(id), null, id);
    assert.equal(c.giphy.item(id), null, `${id} is out of the list`);
  }
  assert.equal(await c.giphy.ensure('good'), true);
  assert.deepEqual(c.giphy.items.map((i) => i.id), ['good']);
  assert.deepEqual(fs.readdirSync(path.join(c.root, 'giphy')), ['good.gif'], 'no partial files');
  assert.ok(c.changes() >= 1 + Object.keys(expected).length);
});

test('a redirect within GIPHY is followed, hop by hop', async (t) => {
  const c = await setup(t, { search: [{ id: 'moved', redirect: null }, { id: 'target' }, { id: 'loop' }] });
  c.fake.search[0].redirect = `${c.base}/media/target/giphy.gif`;
  c.fake.search[2].redirect = `${c.base}/media/loop/giphy.gif`;
  c.giphy.configure({ enabled: true, key: KEY, query: 'x', rating: 'g' });
  await c.settled();
  assert.equal(await c.giphy.ensure('moved'), true);
  assert.deepEqual(c.fake.mediaRequests, ['/media/moved/giphy.gif', '/media/target/giphy.gif']);
  assert.equal(await c.giphy.ensure('loop'), false);
  assert.match(c.giphy.problem('loop'), /too many redirects/);
  assert.equal(c.fake.mediaRequests.filter((p) => p.includes('loop')).length, 4);
});

test('a download that fails for now leaves the item in the list', async (t) => {
  const c = await setup(t);
  c.giphy.configure({ enabled: true, key: KEY, query: 'cats', rating: 'g' });
  await c.settled();
  await c.fake.close();
  assert.equal(await c.giphy.ensure('catA'), false);
  assert.match(c.giphy.problem('catA'), /could not be downloaded/);
  assert.ok(c.giphy.item('catA'), 'still listed, to be tried again');
});

test('cached files that left the list are evicted, except the current one', async (t) => {
  const c = await setup(t);
  const dir = path.join(c.root, 'giphy');
  // Left over from an earlier run.
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, 'oldOne.gif'), makeGif());
  fs.writeFileSync(path.join(dir, 'stale.12345.tmp'), 'partial');
  fs.writeFileSync(path.join(dir, 'README.txt'), 'not ours');
  const giphy = new Giphy({ cacheDir: c.root, baseUrl: c.base, timers: c.timers, now: c.timers.now });
  t.after(() => giphy.close());
  assert.ok(giphy.cached('oldOne'), 'cache survives a restart');
  assert.ok(giphy.known('oldOne'));
  assert.ok(!fs.existsSync(path.join(dir, 'stale.12345.tmp')));

  giphy.configure({ enabled: true, key: KEY, query: 'cats', rating: 'g' });
  await waitFor(() => giphy.state === 'ok');
  for (const id of ['catA', 'catB', 'catC']) assert.equal(await giphy.ensure(id), true);

  c.fake.search = [{ id: 'catC' }, { id: 'catD' }];
  await giphy.refresh();
  giphy.evict(new Set(['catA']));
  assert.deepEqual(fs.readdirSync(dir).sort(), ['README.txt', 'catA.gif', 'catC.gif']);
  assert.ok(giphy.cached('catA'), 'the picture on the wall stays');
  assert.ok(giphy.known('catA'));
  assert.equal(giphy.cached('catB'), null);
  assert.ok(!giphy.known('catB'));
  assert.ok(!giphy.known('oldOne'));
  giphy.evict();
  assert.deepEqual(fs.readdirSync(dir).sort(), ['README.txt', 'catC.gif']);
});
