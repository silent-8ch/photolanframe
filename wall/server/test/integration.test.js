'use strict';

// Starts the real server on ephemeral ports against a fake wall host.
// Nothing here uses Bonjour discovery or leaves 127.0.0.1.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp } = require('../lib/app');
const { isAllowedHost, isSameOrigin, decodeSegment } = require('../lib/http');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

const ODD = 'été photo #1 (2).png';

async function setup(t, { pictures = ['a.png', 'b.png', 'c.png'], state, appOptions = {}, hostSetup } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  pictures.forEach((name, i) => fs.writeFileSync(path.join(dir, name), makePng(8 + i, 8, [i * 40, 100, 200])));
  const stateFile = path.join(root, 'state.json');
  fs.writeFileSync(stateFile, JSON.stringify({ shuffle: false, ...state }));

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
    linkOptions: { backoff: () => 25 },
    rescanMs: 0,
    log: (m) => logs.push(m),
    ...appOptions,
  };
  let app = createApp(options);
  const { port } = await app.start();
  const ctx = {
    root,
    dir,
    stateFile,
    host,
    logs,
    port,
    options,
    get app() {
      return app;
    },
    req: (o) => request(ctx.port, o),
    post: (p, body, headers = {}) =>
      request(ctx.port, {
        method: 'POST',
        path: p,
        headers: body === undefined || Buffer.isBuffer(body) ? headers : { 'Content-Type': 'application/json', ...headers },
        body: body === undefined ? undefined : Buffer.isBuffer(body) ? body : JSON.stringify(body),
      }),
    status: async () => (await request(ctx.port, { path: '/api/status' })).json,
    urlFor: (name) => {
      const mtime = Math.trunc(fs.statSync(path.join(dir, name)).mtimeMs);
      return `http://127.0.0.1:${ctx.port}/img/${encodeURIComponent(name)}?v=${mtime}`;
    },
    showing: (name) => waitFor(async () => {
      const s = await ctx.status();
      return s.current === name && s.showing ? s : null;
    }, { what: `${name} on the wall` }),
    restart: async (extra = {}) => {
      await app.stop();
      app = createApp({ ...options, ...extra });
      ctx.port = (await app.start()).port;
    },
  };
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  return ctx;
}

test('shows the first picture on the wall and the host can download it', async (t) => {
  const c = await setup(t);
  const s = await c.showing('a.png');

  assert.deepEqual(c.host.setImages, [c.urlFor('a.png')]);
  assert.ok(!c.host.lines.some((l) => l.type === 'hello'), 'the feed never registers as a frame');
  assert.equal(c.host.lines[0].type, 'ping');

  // The fake host really fetched the announced URL.
  assert.equal(c.host.fetched.length, 1);
  const got = c.host.fetched[0];
  const file = fs.readFileSync(path.join(c.dir, 'a.png'));
  assert.equal(got.status, 200);
  assert.equal(got.headers['content-type'], 'image/png');
  assert.equal(Number(got.headers['content-length']), file.length);
  assert.ok(got.body.equals(file));

  assert.equal(s.host.connected, true);
  assert.equal(s.host.address, '127.0.0.1');
  assert.equal(s.host.port, c.host.port);
  assert.equal(s.host.discovery, false);
  assert.equal(s.pending, false);
  assert.equal(s.lastError, null);
  assert.equal(s.hostImage.url, c.urlFor('a.png'));
  assert.equal(s.hostImage.rev, 1);
  assert.deepEqual(s.pictures.map((p) => p.name), ['a.png', 'b.png', 'c.png']);
  assert.deepEqual(s.settings, { interval: 60, paused: false, shuffle: false });
  assert.ok(s.nextAt > s.now);
});

test('next, previous and picking a picture each tell the host', async (t) => {
  const c = await setup(t, { pictures: ['a.png', 'b.png', ODD] });
  await c.showing('a.png');

  let r = await c.post('/api/next');
  assert.equal(r.status, 200);
  assert.equal(r.json.current, 'b.png');
  await c.showing('b.png');

  r = await c.post('/api/prev');
  assert.equal(r.json.current, 'a.png');
  await c.showing('a.png');

  r = await c.post('/api/show', { name: ODD });
  assert.equal(r.status, 200);
  await c.showing(ODD);
  assert.deepEqual(c.host.setImages, [c.urlFor('a.png'), c.urlFor('b.png'), c.urlFor('a.png'), c.urlFor(ODD)]);
  // Odd names survive the round trip through the URL.
  const got = c.host.fetched.at(-1);
  assert.equal(got.status, 200);
  assert.ok(got.body.equals(fs.readFileSync(path.join(c.dir, ODD))));
  assert.ok(/^[\x21-\x7e]+$/.test(got.url));

  assert.equal((await c.post('/api/show', { name: 'missing.png' })).status, 404);
  assert.equal((await c.post('/api/show', { name: '../state.json' })).status, 404);
  assert.equal((await c.post('/api/show', {})).status, 400);
  assert.equal((await c.post('/api/show', Buffer.from('{not json'))).status, 400);
  assert.equal((await c.post('/api/show', Buffer.from('[1]'))).status, 400);
  assert.equal((await c.post('/api/show', Buffer.alloc(70000, 0x20))).status, 413);
  assert.equal(c.host.setImages.length, 4);
});

test('pause, resume and settings are applied and persisted', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');

  let r = await c.post('/api/pause');
  assert.equal(r.json.settings.paused, true);
  assert.equal(r.json.nextAt, null);
  r = await c.post('/api/resume');
  assert.equal(r.json.settings.paused, false);
  assert.ok(r.json.nextAt > r.json.now);

  r = await c.post('/api/settings', { interval: 120, shuffle: true });
  assert.deepEqual(r.json.settings, { interval: 120, paused: false, shuffle: true });
  r = await c.post('/api/settings', { interval: 0.5 });
  assert.equal(r.json.settings.interval, 3, 'clamped to the minimum');
  assert.equal((await c.post('/api/settings', { interval: 'fast' })).status, 400);
  assert.equal((await c.post('/api/settings', { interval: -1 })).status, 400);
  assert.equal((await c.post('/api/settings', { shuffle: 'yes' })).status, 400);
  r = await c.post('/api/settings', { interval: 90, shuffle: false });
  await c.post('/api/pause');

  assert.deepEqual(JSON.parse(fs.readFileSync(c.stateFile, 'utf8')), {
    interval: 90,
    paused: true,
    shuffle: false,
    current: 'a.png',
  });
});

test('a restart resumes the saved picture and settings', async (t) => {
  const c = await setup(t, { state: { interval: 45, paused: true, shuffle: false, current: 'b.png' } });
  let s = await c.showing('b.png');
  assert.deepEqual(s.settings, { interval: 45, paused: true, shuffle: false });
  assert.equal(s.nextAt, null);

  await c.post('/api/show', { name: 'c.png' });
  await c.showing('c.png');
  await c.restart();
  s = await c.showing('c.png');
  assert.deepEqual(s.settings, { interval: 45, paused: true, shuffle: false });
});

test('the slideshow advances by itself', async (t) => {
  const c = await setup(t, { state: { interval: 3 } });
  await c.showing('a.png');
  await c.showing('b.png');
  assert.deepEqual(c.host.setImages, [c.urlFor('a.png'), c.urlFor('b.png')]);
});

test('state-changing endpoints cannot be triggered by GET', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  for (const p of ['/api/next', '/api/prev', '/api/pause', '/api/resume', '/api/show', '/api/settings', '/api/upload?name=x.png']) {
    const r = await c.req({ path: p });
    assert.equal(r.status, 405, p);
    assert.equal(r.headers.allow, 'POST');
  }
  const del = await c.req({ path: '/api/pictures/a.png' });
  assert.equal(del.status, 405);
  assert.equal(del.headers.allow, 'DELETE');
  assert.equal((await c.req({ method: 'POST', path: '/api/pictures/a.png' })).status, 405);
  assert.equal((await c.req({ method: 'POST', path: '/api/status' })).status, 405);
  assert.equal((await c.req({ method: 'POST', path: '/' })).status, 405);
  assert.equal((await c.req({ method: 'DELETE', path: '/img/a.png' })).status, 405);
  assert.equal((await c.req({ path: '/api/nope' })).status, 404);
  const s = await c.status();
  assert.equal(s.current, 'a.png');
  assert.equal(s.settings.paused, false);
  assert.ok(fs.existsSync(path.join(c.dir, 'a.png')));
});

test('cross-origin browser requests are refused', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  const own = `127.0.0.1:${c.port}`;
  const refused = [
    { Origin: 'http://evil.example' },
    { Origin: `http://evil.example:${c.port}` },
    { Origin: `http://localhost:${c.port}` }, // a different origin than the Host used
    { Origin: `https://${own}` },
    { Origin: 'null' },
    { Origin: '' },
    { 'Sec-Fetch-Site': 'cross-site' },
    { 'Sec-Fetch-Site': 'same-site' },
  ];
  for (const headers of refused) {
    for (const [method, p] of [['POST', '/api/next'], ['POST', '/api/pause'], ['POST', '/api/upload?name=x.png'], ['DELETE', '/api/pictures/a.png']]) {
      const r = await c.req({ method, path: p, headers, body: method === 'POST' ? makePng() : undefined });
      assert.equal(r.status, 403, `${method} ${p} ${JSON.stringify(headers)}`);
    }
  }
  let s = await c.status();
  assert.equal(s.current, 'a.png');
  assert.equal(s.settings.paused, false);
  assert.deepEqual(s.pictures.map((p) => p.name), ['a.png', 'b.png', 'c.png']);
  assert.equal(c.host.setImages.length, 1);

  // The page itself (same origin) and non-browser clients are fine.
  let r = await c.post('/api/next', undefined, { Origin: `http://${own}`, 'Sec-Fetch-Site': 'same-origin' });
  assert.equal(r.status, 200);
  r = await c.post('/api/next', undefined, { Origin: `HTTP://${own}` });
  assert.equal(r.status, 200);
  r = await c.post('/api/next');
  assert.equal(r.status, 200);

  // DNS rebinding: a foreign name pointed at this machine.
  for (const Host of ['evil.example', `evil.example:${c.port}`, 'photos.example.com', `127.0.0.1.evil.example:${c.port}`]) {
    r = await c.req({ method: 'POST', path: '/api/next', headers: { Host, Origin: `http://${Host}` } });
    assert.equal(r.status, 403, Host);
    assert.equal((await c.req({ path: '/api/status', headers: { Host } })).status, 403, Host);
    assert.equal((await c.req({ path: '/', headers: { Host } })).status, 403, Host);
  }
  for (const Host of [`localhost:${c.port}`, `192.168.1.20:${c.port}`, `My-Mac.local:${c.port}`, `[::1]:${c.port}`]) {
    assert.equal((await c.req({ path: '/api/status', headers: { Host } })).status, 200, Host);
    r = await c.req({ method: 'POST', path: '/api/pause', headers: { Host, Origin: `http://${Host}` } });
    assert.equal(r.status, 200, Host);
  }
  // No CORS headers are ever sent.
  r = await c.req({ method: 'OPTIONS', path: '/api/next', headers: { Origin: 'http://evil.example', 'Access-Control-Request-Method': 'POST' } });
  assert.equal(r.status, 405);
  assert.equal(r.headers['access-control-allow-origin'], undefined);
  s = await c.req({ path: '/api/status', headers: { Origin: 'http://evil.example' } });
  assert.equal(s.headers['access-control-allow-origin'], undefined);
});

test('origin and host helpers', () => {
  assert.ok(isSameOrigin({ host: 'mac.local:47900', origin: 'http://mac.local:47900' }));
  assert.ok(isSameOrigin({ host: 'Mac.local:47900', origin: 'http://mac.LOCAL:47900' }));
  assert.ok(isSameOrigin({ host: '10.0.0.2' }));
  assert.ok(isSameOrigin({ host: '10.0.0.2', 'sec-fetch-site': 'none' }));
  assert.ok(!isSameOrigin({ host: '10.0.0.2', 'sec-fetch-site': 'cross-site' }));
  assert.ok(!isSameOrigin({ host: '10.0.0.2:47900', origin: 'http://10.0.0.2:47901' }));
  assert.ok(!isSameOrigin({ host: '10.0.0.2:47900', origin: 'http://10.0.0.2.evil.example:47900' }));
  assert.ok(!isSameOrigin({ origin: 'http://10.0.0.2' }));
  assert.ok(isAllowedHost('10.0.0.2:47900'));
  assert.ok(isAllowedHost('[fe80::1]:47900'));
  assert.ok(isAllowedHost('LOCALHOST'));
  assert.ok(isAllowedHost('studio.local:47900'));
  assert.ok(isAllowedHost('studio:47900', ['Studio']));
  assert.ok(!isAllowedHost('studio:47900', []));
  assert.ok(!isAllowedHost('10.0.0.2.evil.example'));
  assert.ok(!isAllowedHost('evil.example/x.local'));
  assert.ok(!isAllowedHost('user@localhost'));
  assert.ok(!isAllowedHost(undefined));
  assert.equal(decodeSegment('a%20b.png'), 'a b.png');
  for (const bad of ['', 'a/b', '%2e%2e%2fx', '..%5cx', '%00', '%zz', '%ff']) assert.equal(decodeSegment(bad), null, bad);
});

test('only pictures in the listing are served: traversal, dotfiles, symlinks', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  fs.writeFileSync(path.join(c.root, 'secret.png'), makePng());
  fs.writeFileSync(path.join(c.dir, '.hidden.png'), makePng());
  fs.writeFileSync(path.join(c.dir, 'notes.txt'), 'text');
  fs.mkdirSync(path.join(c.dir, 'sub'));
  fs.writeFileSync(path.join(c.dir, 'sub', 'deep.png'), makePng());
  fs.symlinkSync(path.join(c.root, 'secret.png'), path.join(c.dir, 'link.png'));
  fs.symlinkSync(c.stateFile, path.join(c.dir, 'state.png'));
  c.app.ctl.rescan();

  const attempts = [
    '/img/../secret.png',
    '/img/../../secret.png',
    '/img/..%2Fsecret.png',
    '/img/..%2fstate.json',
    '/img/%2e%2e/secret.png',
    '/img/%2e%2e%2fsecret.png',
    '/img/..%5Csecret.png',
    '/img/....//secret.png',
    '/img/%252e%252e%252fsecret.png',
    '/img//etc/passwd',
    '/img/%2Fetc%2Fpasswd',
    '/img/' + encodeURIComponent(path.join(c.root, 'secret.png')),
    '/img/a.png%00.txt',
    '/img/a.png/',
    '/img/a.png/../../state.json',
    '/img/sub/deep.png',
    '/img/sub%2Fdeep.png',
    '/img/.hidden.png',
    '/img/notes.txt',
    '/img/link.png',
    '/img/state.png',
    '/img/',
    '/img/.',
    '/img/..',
    '/img/%zz',
    '/img/nothing.png',
    '/thumb/..%2Fsecret.png',
    '/thumb/link.png',
    '/thumb/../state.json',
    '/../state.json',
    '/%2e%2e/state.json',
    '/state.json',
    '/server.js',
    '/img',
  ];
  for (const p of attempts) {
    for (const method of ['GET', 'HEAD']) {
      const r = await c.req({ method, path: p });
      assert.equal(r.status, 404, `${method} ${p}`);
      assert.ok(!r.body.includes('secret'), p);
    }
  }
  for (const p of ['/api/pictures/..%2Fstate.json', '/api/pictures/..%2F..%2Fsecret.png', '/api/pictures/link.png', '/api/pictures/.hidden.png', '/api/pictures/notes.txt', '/api/pictures/sub', '/api/pictures/', '/api/pictures/%2e%2e']) {
    const r = await c.req({ method: 'DELETE', path: p });
    assert.equal(r.status, 404, p);
  }
  for (const f of [c.stateFile, path.join(c.root, 'secret.png'), path.join(c.dir, '.hidden.png'), path.join(c.dir, 'notes.txt'), path.join(c.dir, 'sub', 'deep.png')]) {
    assert.ok(fs.existsSync(f), f);
  }
  assert.ok(fs.lstatSync(path.join(c.dir, 'link.png')).isSymbolicLink());

  // ...while the real ones are served, with and without the cache-buster.
  const file = fs.readFileSync(path.join(c.dir, 'b.png'));
  for (const p of ['/img/b.png', '/img/b.png?v=123', '/img/%62.png']) {
    const r = await c.req({ path: p });
    assert.equal(r.status, 200, p);
    assert.equal(r.headers['content-type'], 'image/png');
    assert.equal(r.headers['x-content-type-options'], 'nosniff');
    assert.equal(Number(r.headers['content-length']), file.length);
    assert.ok(r.body.equals(file));
  }
  const head = await c.req({ method: 'HEAD', path: '/img/b.png' });
  assert.equal(head.status, 200);
  assert.equal(Number(head.headers['content-length']), file.length);
  assert.equal(head.body.length, 0);
  // Thumbnails fall back to the picture itself when sips is unavailable.
  const thumb = await c.req({ path: '/thumb/b.png?v=1' });
  assert.equal(thumb.status, 200);
  assert.ok(thumb.body.equals(file));
});

test('upload: stores pictures, never overwrites, sanitises names', async (t) => {
  const c = await setup(t, { pictures: ['a.png'] });
  await c.showing('a.png');
  const original = fs.readFileSync(path.join(c.dir, 'a.png'));
  const fresh = makePng(20, 10, [1, 2, 3]);

  let r = await c.post('/api/upload?name=new.png', fresh);
  assert.equal(r.status, 201);
  assert.deepEqual(r.json, { name: 'new.png', listed: true });
  assert.ok(fs.readFileSync(path.join(c.dir, 'new.png')).equals(fresh));

  // Same name as an existing picture: stored next to it, not over it.
  r = await c.post('/api/upload?name=a.png', fresh);
  assert.equal(r.status, 201);
  assert.equal(r.json.name, 'a-1.png');
  r = await c.post('/api/upload?name=a.png', fresh, { 'Transfer-Encoding': 'chunked' });
  assert.equal(r.json.name, 'a-2.png');
  assert.ok(fs.readFileSync(path.join(c.dir, 'a.png')).equals(original));

  // Names are reduced to a safe file name inside the folder.
  r = await c.post('/api/upload?name=' + encodeURIComponent('../../escape.png'), fresh);
  assert.equal(r.json.name, 'escape.png');
  assert.ok(!fs.existsSync(path.join(c.root, 'escape.png')));
  assert.ok(!fs.existsSync(path.join(c.root, '..', 'escape.png')));
  r = await c.post('/api/upload?name=' + encodeURIComponent('/etc/cron.d/x.PNG'), fresh);
  assert.equal(r.json.name, 'x.png');
  r = await c.post('/api/upload?name=' + encodeURIComponent('.hidden.png'), fresh);
  assert.equal(r.json.name, 'hidden.png');
  r = await c.post('/api/upload?name=' + encodeURIComponent('<img src=x onerror=alert(1)>.png'), fresh);
  assert.equal(r.json.name, '_img src_x onerror_alert(1)_.png');
  r = await c.post('/api/upload?name=' + encodeURIComponent(ODD), fresh);
  assert.equal(r.json.name, 'été photo _1 (2).png');

  // Not pictures.
  for (const name of ['', 'evil.html', 'evil.svg', 'evil.png.sh', 'noext', '..', 'x.txt']) {
    r = await c.post('/api/upload?name=' + encodeURIComponent(name), fresh);
    assert.equal(r.status, 400, name);
  }
  assert.equal((await c.post('/api/upload', fresh)).status, 400);
  r = await c.post('/api/upload?name=fake.png', Buffer.from('<html><script>alert(1)</script></html>'));
  assert.equal(r.status, 400);
  r = await c.post('/api/upload?name=fake.jpg', fresh);
  assert.equal(r.status, 400, 'contents must match the extension');
  r = await c.post('/api/upload?name=empty.png', Buffer.alloc(0));
  assert.equal(r.status, 400);

  const names = fs.readdirSync(c.dir).sort();
  assert.deepEqual(names, ['_img src_x onerror_alert(1)_.png', 'a-1.png', 'a-2.png', 'a.png', 'escape.png', 'hidden.png', 'new.png', 'x.png', 'été photo _1 (2).png'].sort());
  assert.deepEqual(fs.readdirSync(c.root).sort(), ['pictures', 'state.json']);
  const s = await c.status();
  assert.equal(s.pictures.length, 9);
  assert.equal(s.current, 'a.png', 'uploading does not change what is showing');

  // Uploaded pictures can be shown.
  await c.post('/api/show', { name: 'été photo _1 (2).png' });
  await c.showing('été photo _1 (2).png');
  assert.ok(c.host.fetched.at(-1).body.equals(fresh));
});

test('upload: oversized bodies are refused and leave nothing behind', async (t) => {
  const c = await setup(t, { pictures: ['a.png'], appOptions: { maxUploadBytes: 4096 } });
  await c.showing('a.png');
  const big = Buffer.concat([makePng(), Buffer.alloc(8192, 1)]);

  let r = await c.post('/api/upload?name=big.png', big);
  assert.equal(r.status, 413, 'refused from Content-Length');
  assert.equal(r.headers.connection, 'close');

  // Chunked: no declared length, so it is cut off while streaming.
  r = await c.post('/api/upload?name=big.png', big, { 'Transfer-Encoding': 'chunked' }).catch((e) => ({ error: e }));
  assert.ok(r.status === 413 || r.error, 'refused while streaming');

  await waitFor(() => fs.readdirSync(c.dir).length === 1, { what: 'temp files cleaned up' });
  assert.deepEqual(fs.readdirSync(c.dir), ['a.png']);
  assert.equal((await c.status()).limits.maxUploadBytes, 4096);

  r = await c.post('/api/upload?name=ok.png', makePng());
  assert.equal(r.status, 201);
});

test('delete: removes the file; deleting the current picture moves on', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');

  let r = await c.req({ method: 'DELETE', path: '/api/pictures/c.png' });
  assert.equal(r.status, 200);
  assert.ok(!fs.existsSync(path.join(c.dir, 'c.png')));
  assert.equal(r.json.current, 'a.png');
  assert.equal(c.host.setImages.length, 1, 'the wall is left alone');
  assert.equal((await c.req({ method: 'DELETE', path: '/api/pictures/c.png' })).status, 404);

  r = await c.req({ method: 'DELETE', path: '/api/pictures/a.png' });
  assert.equal(r.status, 200);
  assert.equal(r.json.current, 'b.png');
  await c.showing('b.png');
  assert.equal((await c.req({ path: '/img/a.png' })).status, 404);

  // The last one: nothing left to show; the wall keeps its picture.
  r = await c.req({ method: 'DELETE', path: '/api/pictures/b.png' });
  assert.equal(r.status, 200);
  assert.equal(r.json.current, null);
  assert.deepEqual(r.json.pictures, []);
  assert.equal(r.json.nextAt, null);
  assert.equal(c.host.setImages.length, 2);
  assert.equal((await c.post('/api/next')).status, 200);
  assert.equal((await c.post('/api/prev')).status, 200);
  assert.equal(JSON.parse(fs.readFileSync(c.stateFile, 'utf8')).current, null);
});

test('a picture removed from the folder behind our back', async (t) => {
  const c = await setup(t, { appOptions: { rescanMs: 100 } });
  await c.showing('a.png');
  fs.rmSync(path.join(c.dir, 'a.png'));
  // No API call: the folder watcher / periodic re-scan notices.
  const s = await c.showing('b.png');
  assert.deepEqual(s.pictures.map((p) => p.name), ['b.png', 'c.png']);
  assert.equal((await c.req({ path: '/img/a.png' })).status, 404);

  // A file that vanishes between listing and serving is a 404, not a crash.
  fs.rmSync(path.join(c.dir, 'c.png'));
  const r = await c.req({ path: '/img/c.png' });
  assert.equal(r.status, 404);
});

test('a picture replaced under the same name is shown again', async (t) => {
  const c = await setup(t, { pictures: ['a.png'] });
  await c.showing('a.png');
  const first = c.host.setImages[0];
  const replacement = makePng(30, 30, [9, 9, 9]);
  fs.writeFileSync(path.join(c.dir, 'a.png'), replacement);
  fs.utimesSync(path.join(c.dir, 'a.png'), new Date(), new Date(Date.now() + 5000));
  c.app.ctl.rescan();
  await waitFor(() => c.host.setImages.length === 2, { what: 'second setImage' });
  assert.notEqual(c.host.setImages[1], first);
  assert.equal(c.host.setImages[1], c.urlFor('a.png'));
  await c.showing('a.png');
  assert.ok(c.host.fetched.at(-1).body.equals(replacement));
});

test('empty folder: connects, stays quiet, and starts when a picture arrives', async (t) => {
  const c = await setup(t, { pictures: [] });
  await waitFor(async () => (await c.status()).host.connected, { what: 'host connection' });
  await waitFor(() => c.host.lines.filter((l) => l.type === 'ping').length >= 1);
  await new Promise((r) => setTimeout(r, 100));
  let s = await c.status();
  assert.equal(s.current, null);
  assert.equal(s.showing, false);
  assert.equal(s.nextAt, null);
  assert.deepEqual(s.pictures, []);
  assert.equal(s.lastError, null);
  assert.deepEqual(c.host.setImages, []);
  for (const p of ['/api/next', '/api/prev', '/api/pause', '/api/resume']) assert.equal((await c.post(p)).status, 200);
  assert.deepEqual(c.host.setImages, []);

  const r = await c.post('/api/upload?name=first.png', makePng());
  assert.equal(r.status, 201);
  await c.showing('first.png');
});

test('host errors are surfaced, retried once, and cleared by the next success', async (t) => {
  const c = await setup(t, { hostSetup: (h) => { h.mode = 'error'; } });
  const s = await waitFor(async () => {
    const st = await c.status();
    return st.lastError ? st : null;
  }, { what: 'error in status' });
  assert.equal(s.lastError.message, 'Image failed: could not decode image');
  assert.equal(s.lastError.picture, 'a.png');
  assert.equal(typeof s.lastError.at, 'number');
  assert.equal(s.showing, false);
  assert.equal(s.pending, false);
  assert.equal(s.host.connected, true);

  c.host.mode = 'ok';
  await c.post('/api/next');
  const ok = await c.showing('b.png');
  assert.equal(ok.lastError, null);
});

test('the host rejecting a URL it cannot fetch shows up as an error', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  // Simulate the picture vanishing between setImage and the host's download.
  await c.post('/api/pause');
  fs.rmSync(path.join(c.dir, 'b.png'));
  c.app.library.scan = () => c.app.library.names; // the feed has not noticed yet
  c.app.slideshow.show('b.png');
  const s = await waitFor(async () => {
    const st = await c.status();
    return st.lastError ? st : null;
  }, { what: 'error in status' });
  assert.equal(s.lastError.message, 'Image failed: HTTP 404');
  assert.equal(c.host.fetched.at(-1).status, 404);
});

test('reconnect: the current picture is sent again when the host comes back', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  assert.equal(c.host.setImages.length, 1);

  // Host restarts and has lost / changed its picture.
  c.host.image = null;
  c.host.dropAll();
  await waitFor(async () => !(await c.status()).host.connected || c.host.connections >= 2, { what: 'disconnect' });
  await waitFor(() => c.host.setImages.length === 2, { what: 'picture re-sent' });
  assert.equal(c.host.setImages[1], c.urlFor('a.png'));
  const s = await c.showing('a.png');
  assert.equal(s.host.connected, true);
  assert.ok(c.host.connections >= 2);
  assert.ok(c.logs.some((l) => l.startsWith('lost wall host')));
});

test('reconnect: nothing is re-sent when the host already shows the picture', async (t) => {
  // A host that volunteers its state on connect (as it does after `hello`).
  const c = await setup(t);
  await c.showing('a.png');
  c.host.server.on('connection', (socket) => socket.write(c.host.stateLine()));
  c.host.dropAll();
  await waitFor(() => c.host.connections >= 2, { what: 'reconnect' });
  await c.showing('a.png');
  await waitFor(() => c.host.lines.filter((l) => l.type === 'ping').length >= 2);
  await new Promise((r) => setTimeout(r, 100));
  assert.equal(c.host.setImages.length, 1);
});

test('the host going away mid-send loses nothing', async (t) => {
  const c = await setup(t, { hostSetup: (h) => { h.mode = 'silent'; } });
  await waitFor(() => c.host.setImages.length === 1, { what: 'first setImage' });
  let s = await c.status();
  assert.equal(s.pending, true);
  assert.equal(s.showing, false);
  // The host dies while "downloading"; the feed must not crash and tries again.
  c.host.mode = 'ok';
  c.host.dropAll();
  await c.showing('a.png');
  assert.equal(c.host.setImages.length, 2);
  s = await c.status();
  assert.equal(s.pending, false);
  // Changing pictures while the host is down is remembered for later.
  const port = c.host.port;
  await c.host.close();
  await waitFor(async () => !(await c.status()).host.connected, { what: 'host down' });
  const r = await c.post('/api/next');
  assert.equal(r.status, 200);
  assert.equal(r.json.current, 'b.png');
  assert.equal(r.json.showing, false);
  await new Promise((res) => c.host.server.listen(port, '127.0.0.1', res));
  await c.showing('b.png');
});

test('the control page is one self-contained file', async (t) => {
  const c = await setup(t);
  const r = await c.req({ path: '/' });
  assert.equal(r.status, 200);
  assert.match(r.headers['content-type'], /^text\/html; charset=utf-8/);
  assert.equal(Number(r.headers['content-length']), r.body.length);
  assert.match(r.headers['content-security-policy'], /default-src 'none'/);
  assert.equal(r.headers['x-frame-options'], 'DENY');
  const html = r.body.toString('utf8');
  assert.match(html, /<title>Photo Wall<\/title>/);
  assert.match(html, /name="viewport"/);
  assert.ok(!/(?:src|href)\s*=\s*["']?(?:https?:)?\/\//i.test(html), 'no external assets');
  assert.ok(!/<link\b|@import|\burl\(/i.test(html), 'no external stylesheets or fonts');
  assert.ok(!/\binnerHTML\b|document\.write|\beval\(/.test(html), 'file names are never inserted as HTML');
  for (const api of ['/api/status', '/api/show', '/api/next', '/api/prev', '/api/pause', '/api/resume', '/api/settings', '/api/upload', '/api/pictures/']) {
    assert.ok(html.includes(api), api);
  }
  // The inline scripts at least parse (the camera view's module has no static imports).
  const scripts = [...html.matchAll(/<script(?: type="module")?>([\s\S]*?)<\/script>/g)].map((m) => m[1]);
  assert.equal(scripts.length, 2);
  for (const script of scripts) assert.doesNotThrow(() => new Function(script));
  // Scripts from elsewhere on this server: only these.
  assert.deepEqual([...html.matchAll(/<script[^>]*\bsrc="([^"]+)"/g)].map((m) => m[1]), ['/sense.js']);
  assert.deepEqual(JSON.parse(/<script type="importmap">([\s\S]*?)<\/script>/.exec(html)[1]), { imports: { three: '/vendor/three.module.js' } });
  assert.equal((await c.req({ path: '/index.html' })).status, 200);
  assert.equal((await c.req({ method: 'HEAD', path: '/' })).body.length, 0);
});

test('stale upload leftovers are removed at start; stop() is clean and repeatable', async (t) => {
  const c = await setup(t);
  await c.showing('a.png');
  fs.writeFileSync(path.join(c.dir, '.upload-0123456789abcdef.tmp'), 'partial');
  fs.writeFileSync(path.join(c.dir, '.keepme'), 'mine');
  await c.restart();
  assert.ok(!fs.existsSync(path.join(c.dir, '.upload-0123456789abcdef.tmp')));
  assert.ok(fs.existsSync(path.join(c.dir, '.keepme')));
  await c.showing('a.png');
  await c.app.stop();
  await c.app.stop();
  await assert.rejects(request(c.port, { path: '/api/status' }));
  await waitFor(() => c.host.sockets.size === 0, { what: 'control socket closed' });
});
