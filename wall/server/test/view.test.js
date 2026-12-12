'use strict';

// Remembered views: every folder picture comes back at the zoom and position
// it was left at. The real server against a fake wall host on 127.0.0.1.

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createApp, loadSettings } = require('../lib/app');
const { FakeHost, makePng, request, tmpDir, waitFor } = require('../support/fakes');

const DEFAULT = { zoom: 1, cx: 0.5, cy: 0.5 };

async function setup(t, { state, hostSetup } = {}) {
  const root = tmpDir();
  const dir = path.join(root, 'pictures');
  fs.mkdirSync(dir);
  ['a.png', 'b.png', 'c.png'].forEach((name, i) => fs.writeFileSync(path.join(dir, name), makePng(8 + i, 8, [i * 40, 100, 200])));
  const stateFile = path.join(root, 'state.json');
  fs.writeFileSync(stateFile, JSON.stringify({ shuffle: false, paused: true, ...state }));
  const host = new FakeHost();
  if (hostSetup) hostSetup(host);
  await host.listen();
  const options = {
    dir,
    port: 0,
    host: '127.0.0.1',
    hostPort: host.port,
    stateFile,
    cacheDir: path.join(root, 'cache'),
    sipsPath: path.join(root, 'no-sips'),
    ffmpegPath: null,
    linkOptions: { backoff: () => 25 },
    rescanMs: 0,
  };
  let app = createApp(options);
  const c = {
    dir,
    stateFile,
    host,
    port: (await app.start()).port,
    post: (p, body) =>
      request(c.port, { method: 'POST', path: p, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}) }),
    status: async () => (await request(c.port, { path: '/api/status' })).json,
    setViews: () => c.host.lines.filter((l) => l.type === 'setView'),
    restart: async () => {
      await app.stop();
      app = createApp(options);
      c.port = (await app.start()).port;
    },
  };
  t.after(async () => {
    await app.stop();
    await host.close();
    fs.rmSync(root, { recursive: true, force: true });
  });
  return c;
}

/** Waits until the host shows `name` and reports `view`. */
async function shows(c, name, view) {
  await waitFor(async () => {
    const s = await c.status();
    if (s.current !== name || !c.host.image || !c.host.image.url.includes(`/${name}`) || !s.wall || !s.wall.view) return false;
    const v = s.wall.view;
    return v.zoom === view.zoom && v.cx === view.cx && v.cy === view.cy && c.host.view.zoom === view.zoom;
  }, { what: `${name} at ${JSON.stringify(view)}` });
}

function saved(c, expected) {
  return waitFor(() => {
    try {
      assert.deepEqual(loadSettings(c.stateFile).views || {}, expected);
      return true;
    } catch {
      return false;
    }
  }, { what: `views ${JSON.stringify(expected)} in the state file` });
}

test('view: a picture comes back at the view it was left at, others start at the default', async (t) => {
  const c = await setup(t);
  await shows(c, 'a.png', DEFAULT);
  assert.deepEqual(c.setViews(), []); // nothing to restore: nothing is sent

  const moved = { zoom: 2.5, cx: 0.25, cy: 0.75 };
  assert.equal((await c.post('/api/view', moved)).status, 200);
  await shows(c, 'a.png', moved);
  await saved(c, { 'a.png': moved });

  // The next picture was never moved: it starts unzoomed, and that is not a's view now.
  await c.post('/api/next');
  await shows(c, 'b.png', DEFAULT);
  await saved(c, { 'a.png': moved });

  // A view set from a frame (the host just reports it) is remembered too.
  const pinched = { zoom: 4, cx: 0.1, cy: 0.9 };
  c.host.view = pinched;
  c.host.broadcast(c.host.stateLine());
  await saved(c, { 'a.png': moved, 'b.png': pinched });

  await c.post('/api/prev');
  await shows(c, 'a.png', moved);
  await c.post('/api/next');
  await shows(c, 'b.png', pinched);
  await saved(c, { 'a.png': moved, 'b.png': pinched });

  // Back to the default: forgotten.
  await c.post('/api/view', DEFAULT);
  await saved(c, { 'a.png': moved });
});

test('view: remembered across a restart, and forgotten with the file', async (t) => {
  const kept = { zoom: 3, cx: 0.4, cy: 0.6 };
  const c = await setup(t, { state: { current: 'b.png', views: { 'b.png': kept, 'c.png': { zoom: 2, cx: 0.5, cy: 0.5 }, 'bad.png': { zoom: 99, cx: 0.5, cy: 0.5 } } } });
  await shows(c, 'b.png', kept);
  await c.restart();
  await shows(c, 'b.png', kept);
  await saved(c, { 'b.png': kept, 'c.png': { zoom: 2, cx: 0.5, cy: 0.5 } });

  const r = await request(c.port, { method: 'DELETE', path: '/api/pictures/c.png' });
  assert.equal(r.status, 200);
  await saved(c, { 'b.png': kept });
});

test('view: a host that reports no view is left alone', async (t) => {
  const c = await setup(t, { state: { views: { 'a.png': { zoom: 2, cx: 0.5, cy: 0.5 } } }, hostSetup: (h) => { h.legacyState = true; } });
  await waitFor(async () => (await c.status()).showing, { what: 'a picture on the wall' });
  await c.post('/api/next');
  await waitFor(async () => (await c.status()).current === 'b.png' && c.host.image.url.includes('/b.png'), { what: 'b.png' });
  assert.deepEqual(c.setViews(), []);
  await saved(c, { 'a.png': { zoom: 2, cx: 0.5, cy: 0.5 } });
});
