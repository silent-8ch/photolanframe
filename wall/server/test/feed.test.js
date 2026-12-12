'use strict';

// GIPHY source, nav / getState, wall settings and WebP handling, end to end:
// the real server on ephemeral ports against a fake wall host and a fake
// GIPHY. Nothing here leaves 127.0.0.1.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { validateBrightness, validateEffects, validateView, readWallState } = require('../lib/wall');
const { parseArgs } = require('../lib/config');
const { FakeGiphy, FakeHost, makeGif, makePng, makeWebpContainer, request, tmpDir, waitFor } = require('../support/fakes');

const KEY = 'TESTKEY0123456789';

async function setup(t, { pictures = ['a.png', 'b.png'], state, search, trending, appOptions = {}, hostSetup, withKey = true } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  pictures.forEach((name, i) => fs.writeFileSync(path.join(dir, name), makePng(8 + i, 8, [i * 40, 100, 200])));
  const stateFile = path.join(root, 'state.json');
  fs.writeFileSync(stateFile, JSON.stringify({ shuffle: false, ...state }));

  const giphy = new FakeGiphy({ key: KEY });
  giphy.search = search || [{ id: 'catC', body: makeGif({ frames: 3, pad: 300 }) }, { id: 'catA' }, { id: 'catB' }];
  giphy.trending = trending || [{ id: 'trend1' }, { id: 'trend2' }];
  const base = await giphy.listen();

  const host = new FakeHost();
  host.fetchBeforeState = true;
  if (hostSetup) hostSetup(host);
  await host.listen();

  const logs = [];
  const options = {
    dir,
    port: 0,
    host: '127.0.0.1',
    hostPort: host.port,
    stateFile,
    cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'),
    ffmpegPath: null,
    giphyBase: base,
    giphyKey: withKey ? KEY : undefined,
    linkOptions: { backoff: () => 25 },
    rescanMs: 0,
    log: (m) => logs.push(m),
    ...appOptions,
  };
  let app = createApp(options);
  const c = {
    root,
    dir,
    stateFile,
    host,
    giphy,
    base,
    logs,
    options,
    port: (await app.start()).port,
    get app() {
      return app;
    },
    req: (o) => request(c.port, o),
    post: (p, body, headers = {}) =>
      request(c.port, {
        method: 'POST',
        path: p,
        headers: body === undefined || Buffer.isBuffer(body) ? headers : { 'Content-Type': 'application/json', ...headers },
        body: body === undefined ? undefined : Buffer.isBuffer(body) ? body : JSON.stringify(body),
      }),
    status: async () => (await request(c.port, { path: '/api/status' })).json,
    showing: (key) => waitFor(async () => {
      const s = await c.status();
      return s.current === key && s.showing ? s : null;
    }, { what: `${key} on the wall` }),
    until: (fn, what) => waitFor(async () => fn(await c.status()), { what }),
    restart: async (extra = {}) => {
      await app.stop();
      app = createApp({ ...options, ...extra });
      c.port = (await app.start()).port;
    },
  };
  t.after(async () => {
    await app.stop();
    await host.close();
    await giphy.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  return c;
}

// ---------------------------------------------------------------- GIPHY

test('giphy: the wall host downloads the GIF from this machine, never from GIPHY', async (t) => {
  const c = await setup(t, { state: { source: 'giphy', giphyQuery: 'cats' } });
  const s = await c.showing('giphy:catC');

  assert.equal(c.host.setImages.length, 1);
  const url = c.host.setImages[0];
  assert.match(url, new RegExp(`^http://127\\.0\\.0\\.1:${c.port}/remote/giphy/catC\\.gif\\?v=\\d+$`));
  assert.ok(!url.includes(KEY) && !url.includes('api_key') && !url.includes(String(new URL(c.base).port)));

  // The fake host fetched that URL and got the original GIF bytes.
  const got = c.host.fetched[0];
  assert.equal(got.status, 200);
  assert.equal(got.headers['content-type'], 'image/gif');
  assert.equal(Number(got.headers['content-length']), c.giphy.search[0].body.length);
  assert.ok(got.body.equals(c.giphy.search[0].body), 'byte for byte');

  assert.deepEqual(c.giphy.requests, [{ path: '/v1/gifs/search', query: { api_key: KEY, q: 'cats', limit: '50', rating: 'g' } }]);
  assert.deepEqual(c.giphy.mediaRequests, ['/media/catC/giphy.gif'], 'only the picture being shown is downloaded');

  assert.equal(s.source, 'giphy');
  assert.deepEqual(s.giphy, { keySet: true, keyFrom: 'startup', query: 'cats', rating: 'g', state: 'ok', error: null, count: 3, fetchedAt: s.giphy.fetchedAt });
  assert.deepEqual(s.items.map((i) => i.key), ['giphy:catC', 'giphy:catA', 'giphy:catB'], 'API order, not alphabetical');
  assert.deepEqual(s.items[0], {
    key: 'giphy:catC',
    kind: 'giphy',
    id: 'catC',
    title: 'Title catC',
    thumb: `${c.base}/media/catC/200w_s.gif`,
    full: '/remote/giphy/catC.gif',
  });
  assert.deepEqual(s.currentItem, s.items[0]);
  assert.deepEqual(s.pictures.map((p) => p.name), ['a.png', 'b.png'], 'the folder is still listed for management');

  // Next / pick work across GIPHY items.
  await c.post('/api/next');
  await c.showing('giphy:catA');
  assert.equal((await c.post('/api/show', { key: 'giphy:catB' })).status, 200);
  await c.showing('giphy:catB');
  assert.equal((await c.post('/api/show', { key: 'giphy:nope' })).status, 404);
  assert.equal((await c.post('/api/show', { key: 'giphy:../../state' })).status, 404);
  assert.equal(c.host.fetched.every((f) => f.status === 200), true);
});

test('giphy: the API key never appears in status, logs, host messages or responses', async (t) => {
  const c = await setup(t, { state: { source: 'both' }, withKey: false });
  let s = await c.until((st) => st.giphy.state === 'no-key' && st, 'no-key state');
  assert.equal(s.giphy.keySet, false);
  assert.equal(s.giphy.keyFrom, null);
  assert.match(s.giphy.error.message, /API key/);
  assert.deepEqual(s.items.map((i) => i.key), ['a.png', 'b.png'], 'the folder still works without a key');
  assert.equal(c.giphy.requests.length, 0);

  for (const bad of ['short', 'has spaces in it!', 'a'.repeat(200), 12345678, null, { k: 1 }]) {
    assert.equal((await c.post('/api/settings', { giphyKey: bad })).status, 400, String(bad));
  }

  const r = await c.post('/api/settings', { giphyKey: KEY });
  assert.equal(r.status, 200);
  assert.ok(!r.body.toString().includes(KEY), 'not echoed back');
  assert.equal(r.json.giphy.keySet, true);
  assert.equal(r.json.giphy.keyFrom, 'page');
  s = await c.until((st) => st.giphy.state === 'ok' && st.items.length === 4 && st, 'giphy list');
  await c.post('/api/show', { key: 'giphy:trend1' });
  await c.showing('giphy:trend1');

  // Stored in the (gitignored) state file, readable by the owner only.
  const saved = JSON.parse(fs.readFileSync(c.stateFile, 'utf8'));
  assert.equal(saved.giphyKey, KEY);
  assert.equal(saved.source, 'both');
  assert.equal(fs.statSync(c.stateFile).mode & 0o077, 0);

  const everywhere = [
    (await c.req({ path: '/api/status' })).body.toString(),
    (await c.req({ path: '/' })).body.toString(),
    JSON.stringify(c.logs),
    JSON.stringify(c.host.lines),
    JSON.stringify(c.host.fetched.map((f) => [f.url, f.headers])),
  ].join('\n');
  assert.ok(!everywhere.includes(KEY));
  assert.ok(!everywhere.includes('api_key'));

  // A restart picks the saved key up again.
  await c.restart();
  s = await c.until((st) => st.giphy.state === 'ok' && st, 'giphy after restart');
  assert.equal(s.giphy.keyFrom, 'page');
  assert.equal(s.current, 'giphy:trend1');

  // Forgetting it.
  const cleared = await c.post('/api/settings', { giphyKey: '' });
  assert.equal(cleared.json.giphy.keySet, false);
  assert.equal(cleared.json.giphy.state, 'no-key');
  assert.deepEqual(cleared.json.items.map((i) => i.key), ['a.png', 'b.png']);
  assert.equal(JSON.parse(fs.readFileSync(c.stateFile, 'utf8')).giphyKey, undefined);
  assert.ok(!JSON.stringify(c.logs).includes(KEY));
});

test('giphy: a key given at startup is not written to the state file and wins over a saved one', async (t) => {
  const c = await setup(t, { state: { source: 'giphy', giphyKey: 'SAVEDKEY00000000' } });
  const s = await c.until((st) => st.giphy.state === 'ok' && st, 'list');
  assert.equal(s.giphy.keyFrom, 'startup');
  assert.equal(c.giphy.requests[0].query.api_key, KEY);
  await c.post('/api/settings', { giphyRating: 'pg' });
  const saved = fs.readFileSync(c.stateFile, 'utf8');
  assert.ok(!saved.includes(KEY));
  assert.deepEqual(parseArgs(['--giphy-key', KEY, '--giphy-base', 'http://127.0.0.1:9/'], {}), { help: false, giphyKey: KEY, giphyBase: 'http://127.0.0.1:9/' });
  assert.deepEqual(parseArgs([], { GIPHY_API_KEY: KEY, PHOTOWALL_GIPHY_BASE: 'https://example.test' }), { help: false, giphyKey: KEY, giphyBase: 'https://example.test' });
  assert.throws(() => parseArgs(['--giphy-key', 'bad key!'], {}), (e) => !e.message.includes('bad key!'));
  for (const bad of ['ftp://x', 'not a url', 'http://user:pw@host/', 'http://host/?a=1']) {
    assert.throws(() => parseArgs(['--giphy-base', bad], {}), /GIPHY address/);
  }
});

test('giphy: source, query and rating settings; one list in a fixed order', async (t) => {
  const c = await setup(t);
  let s = await c.showing('a.png');
  assert.equal(s.source, 'folder');
  assert.equal(s.giphy.state, 'off');
  assert.deepEqual(s.items.map((i) => i.key), ['a.png', 'b.png']);
  assert.equal(c.giphy.requests.length, 0, 'GIPHY is not contacted while the source is the folder');
  assert.deepEqual(s.items[0], { key: 'a.png', kind: 'folder', name: 'a.png', title: 'a.png', thumb: s.items[0].thumb, full: s.items[0].full });
  assert.match(s.items[0].thumb, /^\/thumb\/a\.png\?v=\d+$/);

  for (const bad of [{ source: 'web' }, { source: 5 }, { giphyRating: 'x' }, { giphyRating: 'PG' }, { giphyQuery: 5 }, { giphyQuery: ['a'] }]) {
    assert.equal((await c.post('/api/settings', bad)).status, 400, JSON.stringify(bad));
  }

  // both: folder pictures by name, then GIPHY in API order (trending here).
  await c.post('/api/settings', { source: 'both' });
  s = await c.until((st) => st.items.length === 4 && st, 'both lists');
  assert.deepEqual(s.items.map((i) => i.key), ['a.png', 'b.png', 'giphy:trend1', 'giphy:trend2']);
  assert.deepEqual(c.giphy.requests.map((r) => r.path), ['/v1/gifs/trending']);
  assert.equal(s.current, 'a.png', 'adding a source does not change what is showing');
  const order = [];
  for (let i = 0; i < 5; i++) order.push((await c.post('/api/next')).json.current);
  assert.deepEqual(order, ['b.png', 'giphy:trend1', 'giphy:trend2', 'a.png', 'b.png']);
  assert.equal((await c.post('/api/prev')).json.current, 'a.png');

  // A query switches to search; the text is tidied.
  let r = await c.post('/api/settings', { giphyQuery: '  funny\n cats ', giphyRating: 'pg-13' });
  assert.equal(r.json.giphy.query, 'funny cats');
  assert.equal(r.json.giphy.rating, 'pg-13');
  s = await c.until((st) => st.items.length === 5 && st, 'search results');
  assert.deepEqual(s.items.map((i) => i.key), ['a.png', 'b.png', 'giphy:catC', 'giphy:catA', 'giphy:catB']);
  assert.deepEqual(c.giphy.requests.at(-1), { path: '/v1/gifs/search', query: { api_key: KEY, q: 'funny cats', limit: '50', rating: 'pg-13' } });

  // giphy only.
  await c.post('/api/show', { key: 'giphy:catA' });
  r = await c.post('/api/settings', { source: 'giphy' });
  assert.deepEqual(r.json.items.map((i) => i.key), ['giphy:catC', 'giphy:catA', 'giphy:catB']);
  assert.equal(r.json.current, 'giphy:catA');
  await c.showing('giphy:catA');

  // Back to the folder: the GIPHY picture is no longer in rotation.
  r = await c.post('/api/settings', { source: 'folder' });
  assert.deepEqual(r.json.items.map((i) => i.key), ['a.png', 'b.png']);
  assert.ok(['a.png', 'b.png'].includes(r.json.current));
  assert.equal(r.json.giphy.state, 'off');
  await c.showing(r.json.current);

  assert.deepEqual(JSON.parse(fs.readFileSync(c.stateFile, 'utf8')), {
    interval: 60,
    paused: false,
    shuffle: false,
    current: r.json.current,
    giphyQuery: 'funny cats',
    giphyRating: 'pg-13',
  });
});

test('giphy: bad key and rate limit are surfaced in the status', async (t) => {
  const c = await setup(t, { state: { source: 'both', giphyKey: 'WRONGKEY99999999' }, withKey: false });
  let s = await c.until((st) => st.giphy.state === 'error' && st, 'bad key');
  assert.equal(s.giphy.error.message, 'GIPHY rejected the API key');
  assert.equal(typeof s.giphy.error.at, 'number');
  assert.deepEqual(s.items.map((i) => i.key), ['a.png', 'b.png']);
  await c.showing('a.png');

  await c.post('/api/settings', { giphyKey: KEY });
  s = await c.until((st) => st.giphy.state === 'ok' && st, 'good key');
  assert.equal(s.items.length, 4);

  c.giphy.mode = '429';
  await c.post('/api/settings', { giphyQuery: 'cats' });
  s = await c.until((st) => st.giphy.state === 'error' && st, 'rate limit');
  assert.match(s.giphy.error.message, /rate limit/);
  assert.equal(s.items.length, 4, 'the previous list is kept');
  assert.equal(s.giphy.count, 2);
});

test('giphy: an item that cannot be used is skipped and the slideshow moves on', async (t) => {
  const search = [
    { id: 'notgif', body: Buffer.from('<html>definitely not a gif</html>') },
    { id: 'huge', body: makeGif({ pad: 30000 }) },
    { id: 'offsite', redirect: 'http://127.0.0.1:1/x.gif' },
    { id: 'good' },
  ];
  const c = await setup(t, { state: { source: 'giphy', giphyQuery: 'x' }, search, appOptions: { giphyOptions: { maxBytes: 8192 } } });
  const s = await c.showing('giphy:good');
  assert.deepEqual(s.items.map((i) => i.key), ['giphy:good']);
  assert.deepEqual(c.host.setImages.length, 1, 'nothing unusable was offered to the wall');
  for (const id of ['notgif', 'huge', 'offsite']) assert.ok(c.logs.some((l) => l.startsWith(`giphy: skipping ${id}: `)), id);
  assert.ok(c.logs.some((l) => l.startsWith('error: GIPHY picture ')));
  assert.deepEqual(fs.readdirSync(path.join(c.root, 'cache', 'giphy')), ['good.gif']);
  assert.equal((await c.req({ path: '/remote/giphy/notgif.gif' })).status, 404);
  assert.equal((await c.req({ path: '/remote/giphy/huge.gif' })).status, 404);
});

test('giphy: /remote/giphy serves only known ids', async (t) => {
  const c = await setup(t, { state: { source: 'both', giphyQuery: 'cats' } });
  await c.until((st) => st.items.length === 5, 'list');
  fs.writeFileSync(path.join(c.root, 'secret.gif'), makeGif());
  fs.mkdirSync(path.join(c.root, 'cache', 'giphy'), { recursive: true });
  fs.writeFileSync(path.join(c.root, 'cache', 'giphy', 'planted.gif'), makeGif());
  fs.writeFileSync(path.join(c.root, 'cache', 'outside.gif'), makeGif());

  // A listed id is fetched on demand (the page's preview) and then cached.
  let r = await c.req({ path: '/remote/giphy/catA.gif' });
  assert.equal(r.status, 200);
  assert.equal(r.headers['content-type'], 'image/gif');
  assert.equal(r.headers['x-content-type-options'], 'nosniff');
  assert.ok(r.body.equals(makeGif()));
  r = await c.req({ path: '/remote/giphy/catA.gif?v=123' });
  assert.equal(r.status, 200);
  const head = await c.req({ method: 'HEAD', path: '/remote/giphy/catA.gif' });
  assert.equal(head.status, 200);
  assert.equal(Number(head.headers['content-length']), makeGif().length);
  assert.deepEqual(c.giphy.mediaRequests, ['/media/catA/giphy.gif']);

  const attempts = [
    '/remote/giphy/unknown.gif',
    '/remote/giphy/planted.gif', // in the cache dir, but not ours
    '/remote/giphy/catA',
    '/remote/giphy/catA.png',
    '/remote/giphy/catA.gif/',
    '/remote/giphy/catA.gif/../../../state.json',
    '/remote/giphy/%63atA.gif',
    '/remote/giphy/catA%2Egif',
    '/remote/giphy/../outside.gif',
    '/remote/giphy/..%2Foutside.gif',
    '/remote/giphy/..%2F..%2F..%2Fsecret.gif',
    '/remote/giphy/%2e%2e%2f%2e%2e%2fstate.json',
    '/remote/giphy/..',
    '/remote/giphy/',
    '/remote/giphy',
    '/remote/giphy/.gif',
    '/remote/giphy/cat%20A.gif',
    '/remote/giphy/catA.gif%00.png',
    '/remote/giphy/' + 'a'.repeat(65) + '.gif',
    '/remote/other/catA.gif',
    '/remote/catA.gif',
    '/remote/',
    '/remote/giphy//catA.gif',
  ];
  for (const p of attempts) {
    for (const method of ['GET', 'HEAD']) assert.equal((await c.req({ method, path: p })).status, 404, `${method} ${p}`);
  }
  for (const method of ['POST', 'PUT', 'DELETE']) {
    assert.equal((await c.req({ method, path: '/remote/giphy/catA.gif' })).status, 405, method);
  }
  assert.equal((await c.req({ path: '/remote/giphy/catA.gif', headers: { Host: 'evil.example' } })).status, 403);
  assert.ok(fs.existsSync(path.join(c.root, 'secret.gif')));
  assert.deepEqual(c.giphy.mediaRequests, ['/media/catA/giphy.gif'], 'no request to GIPHY was made for any of those');
});

test('giphy: cached GIFs that left the list are removed, the current one stays', async (t) => {
  const c = await setup(t, { state: { source: 'giphy', giphyQuery: 'cats' } });
  await c.showing('giphy:catC');
  await c.post('/api/next');
  await c.showing('giphy:catA');
  const cache = path.join(c.root, 'cache', 'giphy');
  assert.deepEqual(fs.readdirSync(cache).sort(), ['catA.gif', 'catC.gif']);

  // The next refresh no longer has catC or catA.
  c.giphy.search = [{ id: 'catB' }, { id: 'catD' }];
  await c.app.giphy.refresh();
  const s = await c.status();
  assert.deepEqual(s.items.map((i) => i.key), ['giphy:catB', 'giphy:catD']);
  assert.equal(s.current, 'giphy:catB', 'moved on, since the current picture left the list');
  await c.showing('giphy:catB');
  assert.deepEqual(fs.readdirSync(cache).sort(), ['catB.gif']);
  assert.equal((await c.req({ path: '/remote/giphy/catC.gif' })).status, 404);
});

test('the page shows the GIPHY attribution and may load GIPHY thumbnails', async (t) => {
  const c = await setup(t);
  const r = await c.req({ path: '/' });
  const html = r.body.toString();
  assert.ok((html.match(/Powered by GIPHY/g) || []).length >= 2, 'next to the source controls and the grid');
  assert.match(html, /type="password"/);
  const csp = r.headers['content-security-policy'];
  assert.match(csp, /img-src 'self' blob: data: https:\/\/\*\.giphy\.com /);
  assert.ok(csp.includes(` ${c.base};`), 'plus the configured test base');
  assert.match(csp, /connect-src 'self'/);
  for (const id of ['source', 'gq', 'grating', 'gkey', 'brightness', 'fxDrift', 'fxBall', 'fxClock', 'fxWindow', 'fxTransition', 'fxOverlay', 'resetView']) {
    assert.ok(html.includes(`id="${id}"`), id);
  }
  for (const api of ['/api/effects', '/api/view', '/api/brightness']) assert.ok(html.includes(api), api);
  for (const v of ['fade', 'wipe', 'wipe-left', 'wipe-down', 'wipe-up', 'slide', 'zoom', 'circle', 'random', 'none', 'snow', 'rain', 'fireflies', 'sweep']) assert.ok(html.includes(`value="${v}"`), v);
});

// ---------------------------------------------------------------- nav / getState

test('nav events from the wall act as Next and Previous', async (t) => {
  const c = await setup(t, { pictures: ['a.png', 'b.png', 'c.png'] });
  await c.showing('a.png');
  const before = (await c.status()).nextAt;

  await new Promise((r) => setTimeout(r, 30));
  c.host.broadcast('{"type":"nav","dir":1}\n');
  let s = await c.showing('b.png');
  assert.ok(s.nextAt > before, 'the timer starts over');
  c.host.broadcast('{"type":"nav","dir":1}\n');
  await c.showing('c.png');
  c.host.broadcast('{"type":"nav","dir":-1}\n');
  await c.showing('b.png');

  // Anything else is ignored.
  for (const bad of ['{"type":"nav"}', '{"type":"nav","dir":0}', '{"type":"nav","dir":2}', '{"type":"nav","dir":"1"}', '{"type":"nav","dir":-1.5}', '{"type":"ripple","x":1,"y":2,"at":3}']) {
    c.host.broadcast(bad + '\n');
  }
  c.host.broadcast('{"type":"pong"}\n');
  await new Promise((r) => setTimeout(r, 80));
  s = await c.status();
  assert.equal(s.current, 'b.png');
  assert.equal(c.host.setImages.length, 4);
  assert.ok(!c.host.lines.some((l) => l.type === 'nav'), 'the feed never sends nav itself');
});

test('getState: sent on every connect, and its answer decides whether to send the picture', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  assert.deepEqual(c.host.lines.slice(0, 2).map((l) => l.type).sort(), ['getState', 'ping']);
  assert.equal(c.host.setImages.length, 1);
  assert.equal(c.host.lines.filter((l) => l.type === 'getState').length, 1);

  // Reconnect while the host still shows our picture: nothing is re-sent.
  c.host.dropAll();
  await waitFor(() => c.host.connections === 2, { what: 'reconnect' });
  await c.showing('a.png');
  await waitFor(() => c.host.lines.filter((l) => l.type === 'getState').length === 2, { what: 'second getState' });
  await new Promise((r) => setTimeout(r, 120));
  assert.equal(c.host.setImages.length, 1);

  // Reconnect to a host that lost its picture: it is sent right away.
  c.host.image = null;
  c.host.dropAll();
  const dropped = Date.now();
  await waitFor(() => c.host.setImages.length === 2, { what: 'picture re-sent' });
  assert.ok(Date.now() - dropped < 2000, 'no need to wait for the fallback');
  await c.showing('a.png');

  // ...or shows something else.
  c.host.setImage('http://example.invalid/other.jpg');
  c.host.dropAll();
  await waitFor(() => c.host.setImages.length === 3, { what: 'picture re-sent over a foreign one' });
});

test('getState fallback: an older host that ignores it still gets the picture', async (t) => {
  const c = await setup(t, { appOptions: { stateWaitMs: 400 }, hostSetup: (h) => { h.answerGetState = false; } });
  const connected = Date.now();
  await waitFor(() => c.host.lines.some((l) => l.type === 'ping'), { what: 'ping' });
  await new Promise((r) => setTimeout(r, 150));
  assert.ok(c.host.lines.some((l) => l.type === 'getState'));
  assert.equal(c.host.setImages.length, 0, 'the pong alone no longer triggers a send');
  await c.showing('a.png');
  assert.ok(Date.now() - connected >= 350, 'sent after the wait');
  assert.equal(c.host.setImages.length, 1);

  // Same after a reconnect: sent again, since nothing is known about the host.
  c.host.dropAll();
  await waitFor(() => c.host.setImages.length === 2, { what: 'fallback after reconnect' });
});

// ---------------------------------------------------------------- wall settings

test('validators follow the enumerations and ranges of the protocol', () => {
  assert.deepEqual(validateEffects({ drift: false }), { message: { type: 'setEffects', drift: false } });
  assert.deepEqual(validateEffects({ drift: true, transition: 'wipe', overlay: 'fireflies', ball: false, clock: false, window: true }), {
    message: { type: 'setEffects', drift: true, transition: 'wipe', overlay: 'fireflies', ball: false, clock: false, window: true },
  });
  for (const v of ['fade', 'wipe', 'wipe-left', 'wipe-down', 'wipe-up', 'slide', 'zoom', 'circle', 'random', 'none']) assert.ok(validateEffects({ transition: v }).message);
  for (const v of ['none', 'snow', 'rain', 'fireflies', 'sweep']) assert.ok(validateEffects({ overlay: v }).message);
  const bad = [
    {}, null, [], 'x', { drift: 'yes' }, { drift: 1 }, { mood: true }, { mood: false }, { drift: true, mood: false }, { ball: 'true' }, { clock: 'true' }, { clock: 1 }, { clock: null }, { audience: true }, { window: 'on' }, { transition: 'spin' }, { transition: true },
    { overlay: 'confetti' }, { overlay: 'Snow' }, { overlay: ['snow'] }, { type: 'setImage', url: 'http://x' }, { unknown: 1 },
    { drift: true, extra: 1 }, { __proto__: null, constructor: true }, { toString: 'x' },
  ];
  for (const b of bad) assert.ok(validateEffects(b).error, JSON.stringify(b));

  assert.deepEqual(validateView({ zoom: 1, cx: 0.5, cy: 0.5 }), { message: { type: 'setView', zoom: 1, cx: 0.5, cy: 0.5 } });
  assert.ok(validateView({ zoom: 8, cx: 0, cy: 1 }).message);
  for (const b of [{}, { zoom: 1 }, { zoom: 0.5, cx: 0.5, cy: 0.5 }, { zoom: 9, cx: 0.5, cy: 0.5 }, { zoom: 1, cx: -0.1, cy: 0.5 }, { zoom: 1, cx: 0.5, cy: 1.1 }, { zoom: '1', cx: 0.5, cy: 0.5 }, { zoom: NaN, cx: 0.5, cy: 0.5 }, null]) {
    assert.ok(validateView(b).error, JSON.stringify(b));
  }

  assert.deepEqual(validateBrightness({ value: 0.6 }), { message: { type: 'setBrightness', value: 0.6 } });
  assert.ok(validateBrightness({ value: 0.05 }).message);
  assert.ok(validateBrightness({ value: 1 }).message);
  for (const b of [{}, { value: 0 }, { value: 0.04 }, { value: 1.01 }, { value: '0.5' }, { value: null }, { value: Infinity }, null, 0.5]) {
    assert.ok(validateBrightness(b).error, JSON.stringify(b));
  }

  assert.deepEqual(readWallState({ brightness: 0.6 }), { brightness: 0.6, effects: null, view: null });
  assert.deepEqual(readWallState({}), { brightness: null, effects: null, view: null });
  assert.deepEqual(readWallState({ brightness: 0.3, effects: { drift: false, overlay: 'rain', transition: 'bogus' }, view: { zoom: 2 } }), {
    brightness: 0.3,
    effects: { drift: false, transition: 'fade', overlay: 'rain', ball: false, clock: false, window: false },
    view: { zoom: 2, cx: 0.5, cy: 0.5 },
  });
  assert.deepEqual(validateEffects({ clock: true }), { message: { type: 'setEffects', clock: true } });
  assert.equal(readWallState({ effects: { clock: true } }).effects.clock, true);
  assert.equal(readWallState({ effects: { clock: 'yes' } }).effects.clock, false);
  // `mood` is no longer an effect: ignored in state; `window` is read like the other switches.
  assert.deepEqual(readWallState({ effects: { mood: true, window: true, audience: true } }).effects, {
    drift: true, transition: 'fade', overlay: 'none', ball: false, clock: false, window: true,
  });
});

test('wall settings: the clock switch is sent as setEffects and reflected in the status', async (t) => {
  const c = await setup(t);
  let s = await c.showing('a.png');
  assert.equal(s.wall.effects.clock, false);
  const sent = () => c.host.lines.filter((l) => l.type === 'setEffects');

  let r = await c.post('/api/effects', { clock: true });
  assert.equal(r.status, 200);
  s = await c.until((st) => st.wall && st.wall.effects.clock === true && st, 'clock on in status');
  assert.equal(s.wall.effects.ball, false, 'the other effects are untouched');
  r = await c.post('/api/effects', { clock: false });
  assert.equal(r.status, 200);
  await c.until((st) => st.wall && st.wall.effects.clock === false && st, 'clock off in status');
  assert.deepEqual(sent(), [{ type: 'setEffects', clock: true }, { type: 'setEffects', clock: false }]);

  for (const v of ['true', 1, null, [true]]) {
    r = await c.post('/api/effects', { clock: v });
    assert.equal(r.status, 400, JSON.stringify(v));
    assert.equal(typeof r.json.error, 'string');
  }
  await new Promise((res) => setTimeout(res, 50));
  assert.equal(sent().length, 2);

  // A host that does not report the clock (an older app): off.
  delete c.host.effects.clock;
  await c.post('/api/effects', { drift: false });
  s = await c.until((st) => st.wall && st.wall.effects.drift === false && st, 'state from a host without the clock');
  assert.equal(s.wall.effects.clock, false);
});

test('wall settings: the endpoints send setEffects / setView / setBrightness and reflect the state', async (t) => {
  const c = await setup(t);
  let s = await c.showing('a.png');
  assert.deepEqual(s.wall, {
    brightness: 0.6,
    effects: { drift: true, transition: 'fade', overlay: 'none', ball: false, clock: false, window: false },
    view: { zoom: 1, cx: 0.5, cy: 0.5 },
  });
  assert.deepEqual(s.limits.transitions, ['fade', 'wipe', 'wipe-left', 'wipe-down', 'wipe-up', 'slide', 'zoom', 'circle', 'random', 'none']);
  assert.deepEqual(s.limits.overlays, ['none', 'snow', 'rain', 'fireflies', 'sweep']);
  const sent = () => c.host.lines.filter((l) => ['setEffects', 'setView', 'setBrightness'].includes(l.type));

  let r = await c.post('/api/effects', { drift: false, overlay: 'snow' });
  assert.equal(r.status, 200);
  s = await c.until((st) => st.wall && st.wall.effects.overlay === 'snow' && st, 'effects in status');
  assert.deepEqual(s.wall.effects, { drift: false, transition: 'fade', overlay: 'snow', ball: false, clock: false, window: false });
  await c.post('/api/effects', { transition: 'wipe', ball: true, window: true });
  await c.post('/api/brightness', { value: 0.35 });
  await c.post('/api/view', { zoom: 1, cx: 0.5, cy: 0.5 });
  s = await c.until((st) => st.wall && st.wall.brightness === 0.35 && st, 'brightness in status');
  assert.deepEqual(s.wall.effects, { drift: false, transition: 'wipe', overlay: 'snow', ball: true, clock: false, window: true });
  assert.deepEqual(sent(), [
    { type: 'setEffects', drift: false, overlay: 'snow' },
    { type: 'setEffects', transition: 'wipe', ball: true, window: true },
    { type: 'setBrightness', value: 0.35 },
    { type: 'setView', zoom: 1, cx: 0.5, cy: 0.5 },
  ]);

  // Invalid values never reach the host.
  const invalid = [
    ['/api/effects', {}],
    ['/api/effects', { overlay: 'confetti' }],
    ['/api/effects', { transition: 'spin' }],
    ['/api/effects', { drift: 'on' }],
    ['/api/effects', { drift: true, url: 'http://evil.example/x' }],
    ['/api/effects', { type: 'setImage' }],
    ['/api/view', { zoom: 20, cx: 0.5, cy: 0.5 }],
    ['/api/view', { zoom: 1 }],
    ['/api/view', { zoom: 1, cx: 2, cy: 0.5 }],
    ['/api/brightness', { value: 0 }],
    ['/api/brightness', { value: 5 }],
    ['/api/brightness', { value: '0.5' }],
    ['/api/brightness', {}],
  ];
  for (const [p, body] of invalid) {
    r = await c.post(p, body);
    assert.equal(r.status, 400, `${p} ${JSON.stringify(body)}`);
    assert.equal(typeof r.json.error, 'string');
  }
  for (const p of ['/api/effects', '/api/view', '/api/brightness']) {
    assert.equal((await c.req({ path: p })).status, 405, `GET ${p}`);
    assert.equal((await c.post(p, { value: 0.5, drift: true, zoom: 1, cx: 0.5, cy: 0.5 }, { Origin: 'http://evil.example' })).status, 403, p);
    assert.equal((await c.post(p, { value: 0.5 }, { 'Sec-Fetch-Site': 'cross-site' })).status, 403, p);
    assert.equal((await c.post(p, { value: 0.5 }, { Host: 'evil.example' })).status, 403, p);
  }
  await new Promise((res) => setTimeout(res, 50));
  assert.equal(sent().length, 4);

  // Without a connection there is nothing to send to.
  await c.host.close();
  await c.until((st) => !st.host.connected, 'host down');
  r = await c.post('/api/brightness', { value: 0.5 });
  assert.equal(r.status, 503);
  assert.match(r.json.error, /Not connected/);
  assert.equal((await c.post('/api/effects', { drift: true })).status, 503);
  assert.equal((await c.status()).wall, null);
});

test('wall settings: an older host reports no effects', async (t) => {
  const c = await setup(t, { appOptions: { stateWaitMs: 100 }, hostSetup: (h) => { h.legacyState = true; h.answerGetState = false; } });
  let s = await c.status();
  assert.equal(s.wall, null, 'nothing known yet');
  s = await c.showing('a.png');
  assert.deepEqual(s.wall, { brightness: 0.6, effects: null, view: null });
  // Brightness is part of v1 and still works.
  await c.post('/api/brightness', { value: 0.8 });
  s = await c.until((st) => st.wall && st.wall.brightness === 0.8 && st, 'brightness');
  assert.equal(s.wall.effects, null);
});

// ---------------------------------------------------------------- WebP

test('webp: an animated WebP is uploaded, converted and served as GIF', async (t) => {
  const gif = makeGif({ frames: 3, delays: [100, 200, 50] });
  const calls = [];
  const c = await setup(t, {
    pictures: ['a.png'],
    appOptions: {
      runFfmpeg: async (args) => {
        calls.push(args);
        fs.writeFileSync(args.at(-1), gif);
      },
    },
  });
  await c.showing('a.png');
  const webp = makeWebpContainer({ kind: 'animated', durations: [100, 200, 50] });
  const r = await c.post('/api/upload?name=giphy.webp', webp);
  assert.equal(r.status, 201);
  assert.deepEqual(r.json, { name: 'giphy.webp', listed: true });
  assert.equal(calls.length, 1);
  assert.ok(fs.readFileSync(path.join(c.dir, 'giphy.webp')).equals(webp), 'the original is kept');

  let s = await c.status();
  assert.deepEqual(s.items.map((i) => i.key), ['a.png', 'giphy.webp']);
  assert.deepEqual(s.skipped, []);
  await c.post('/api/show', { name: 'giphy.webp' });
  s = await c.showing('giphy.webp');
  const got = c.host.fetched.at(-1);
  assert.match(got.url, /\/img\/giphy\.webp\?v=\d+$/);
  assert.equal(got.headers['content-type'], 'image/gif', 'the host is given a GIF, not WebP');
  assert.ok(got.body.equals(gif));
});

test('webp: without a converter the upload is refused and nothing is offered to the wall', async (t) => {
  const c = await setup(t, { pictures: ['a.png'] });
  await c.showing('a.png');
  const animated = makeWebpContainer({ kind: 'animated' });

  let r = await c.post('/api/upload?name=giphy.webp', animated);
  assert.equal(r.status, 415);
  assert.match(r.json.error, /ffmpeg is not installed/);
  r = await c.post('/api/upload?name=still.webp', makeWebpContainer({ kind: 'lossy' }));
  assert.equal(r.status, 415);
  assert.match(r.json.error, /Could not convert this WebP picture/);
  assert.deepEqual(fs.readdirSync(c.dir), ['a.png'], 'refused uploads are not kept');
  let s = await c.status();
  assert.deepEqual(s.skipped, []);

  // Dropped straight into the folder: listed as not shown, with the reason.
  fs.writeFileSync(path.join(c.dir, 'dropped.webp'), animated);
  c.app.ctl.rescan();
  await c.app.library.idle();
  c.app.ctl.rescan();
  s = await c.status();
  assert.deepEqual(s.items.map((i) => i.key), ['a.png']);
  assert.deepEqual(s.pictures.map((p) => p.name), ['a.png']);
  assert.deepEqual(s.skipped, [
    { name: 'dropped.webp', pending: false, reason: 'Animated WebP has to be converted to GIF, and ffmpeg is not installed on this Mac' },
  ]);
  assert.equal((await c.req({ path: '/img/dropped.webp' })).status, 404);
  assert.equal((await c.post('/api/show', { name: 'dropped.webp' })).status, 404);
  assert.equal(c.host.setImages.length, 1, 'never sent to the host');

  // It can be removed from the page.
  r = await c.req({ method: 'DELETE', path: '/api/pictures/dropped.webp' });
  assert.equal(r.status, 200);
  assert.deepEqual(r.json.skipped, []);
  assert.ok(!fs.existsSync(path.join(c.dir, 'dropped.webp')));
});
