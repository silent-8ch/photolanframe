'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const net = require('node:net');
const {
  HostLink,
  LineFramer,
  backoffMs,
  buildImageUrl,
  encodeMessage,
  normalizeAddress,
  parseMessage,
} = require('../lib/hostlink');
const { FakeHost, waitFor } = require('../support/fakes');

test('backoff is 1, 2, 4, 8, 10, 10... seconds', () => {
  assert.deepEqual([0, 1, 2, 3, 4, 5, 6, 100].map(backoffMs), [1000, 2000, 4000, 8000, 10000, 10000, 10000, 10000]);
  assert.equal(backoffMs(-1), 1000);
});

test('LineFramer splits lines across arbitrary chunk boundaries', () => {
  const f = new LineFramer();
  assert.deepEqual(f.push(Buffer.from('{"a":1}\n{"b"')), ['{"a":1}']);
  assert.deepEqual(f.push(Buffer.from(':2}')), []);
  assert.deepEqual(f.push(Buffer.from('\n\n{"c":3}\r\n')), ['{"b":2}', '{"c":3}']);
  assert.deepEqual(f.push('x\ny\n'), ['x', 'y']);
});

test('LineFramer keeps multi-byte characters split between chunks intact', () => {
  const f = new LineFramer();
  const bytes = Buffer.from('{"name":"été 日本"}\n');
  const out = [];
  for (const b of bytes) out.push(...f.push(Buffer.from([b])));
  assert.deepEqual(out, ['{"name":"été 日本"}']);
});

test('LineFramer refuses endless lines', () => {
  const f = new LineFramer(100);
  assert.deepEqual(f.push('a'.repeat(100) + '\n'), ['a'.repeat(100)]);
  assert.throws(() => f.push('a'.repeat(101)), /too long/);
  const g = new LineFramer(100);
  assert.throws(() => g.push('a'.repeat(150) + '\n'), /too long/);
});

test('parseMessage accepts only JSON objects with a string type', () => {
  assert.deepEqual(parseMessage('{"type":"pong"}'), { type: 'pong' });
  assert.deepEqual(parseMessage('{"type":"x","extra":[1]}'), { type: 'x', extra: [1] });
  for (const bad of ['', 'hello', '42', 'null', '[]', '"str"', '{"type":5}', '{}', '{"type":"x"']) {
    assert.equal(parseMessage(bad), null, bad);
  }
});

test('encodeMessage writes one line', () => {
  assert.equal(encodeMessage({ type: 'setImage', url: 'http://x/a\nb' }), '{"type":"setImage","url":"http://x/a\\nb"}\n');
});

test('normalizeAddress', () => {
  assert.equal(normalizeAddress('192.168.1.5'), '192.168.1.5');
  assert.equal(normalizeAddress('::ffff:192.168.1.5'), '192.168.1.5');
  assert.equal(normalizeAddress('fe80::1%en0'), 'fe80::1');
  assert.equal(normalizeAddress(undefined), null);
});

test('buildImageUrl encodes the name and appends the mtime', () => {
  assert.equal(buildImageUrl('192.168.1.5', 47900, 'a.jpg', 1700000000123), 'http://192.168.1.5:47900/img/a.jpg?v=1700000000123');
  assert.equal(buildImageUrl('::ffff:10.0.0.2', 8080, 'a.jpg', 5.9), 'http://10.0.0.2:8080/img/a.jpg?v=5');
  assert.equal(buildImageUrl('fe80::1%en0', 1, 'a.jpg', 1), 'http://[fe80::1]:1/img/a.jpg?v=1');
  const odd = 'été photo #1?&%+=/..\\.png';
  const url = buildImageUrl('10.0.0.2', 47900, odd, 1);
  const u = new URL(url);
  assert.equal(u.host, '10.0.0.2:47900');
  assert.equal(u.search, '?v=1');
  assert.equal(u.hash, '');
  const segments = u.pathname.split('/');
  assert.equal(segments.length, 3, 'the name stays one path segment');
  assert.equal(decodeURIComponent(segments[2]), odd);
  assert.ok(/^[\x21-\x7e]+$/.test(url), 'pure ASCII');
});

function makeLink(host, extra = {}) {
  const messages = [];
  const events = [];
  const link = new HostLink({
    resolveHost: async () => ({ host: '127.0.0.1', port: host.port }),
    pingMs: 40,
    silenceMs: 300,
    backoff: () => 20,
    ...extra,
  });
  link.on('message', (m) => messages.push(m));
  link.on('connect', (i) => events.push(['connect', i]));
  link.on('disconnect', (r) => events.push(['disconnect', r]));
  return { link, messages, events };
}

test('HostLink connects, pings at once and then periodically, and reports messages', async (t) => {
  const host = new FakeHost();
  await host.listen();
  const { link, messages, events } = makeLink(host);
  t.after(async () => {
    link.stop();
    await host.close();
  });
  assert.equal(link.send({ type: 'ping' }), false, 'not connected yet');
  link.start();
  await waitFor(() => messages.length >= 3, { what: 'three pongs' });
  assert.ok(link.connected);
  assert.equal(link.localAddress, '127.0.0.1');
  assert.equal(events[0][0], 'connect');
  assert.deepEqual(events[0][1], { localAddress: '127.0.0.1', remoteAddress: '127.0.0.1', remotePort: host.port });
  assert.ok(host.lines.every((l) => l.type === 'ping'));
  assert.ok(!host.lines.some((l) => l.type === 'hello'), 'never registers as a frame');
  assert.deepEqual(messages[0], { type: 'pong' });

  assert.equal(link.send({ type: 'setImage', url: 'http://127.0.0.1:1/img/x.png?v=1' }), true);
  await waitFor(() => messages.some((m) => m.type === 'state'), { what: 'state' });
  assert.deepEqual(host.setImages, ['http://127.0.0.1:1/img/x.png?v=1']);
  const state = messages.find((m) => m.type === 'state');
  assert.equal(state.image.url, 'http://127.0.0.1:1/img/x.png?v=1');
  assert.equal(host.connections, 1);
});

test('HostLink ignores garbage lines and unknown message types', async (t) => {
  const host = new FakeHost();
  await host.listen();
  const { link, messages } = makeLink(host);
  t.after(async () => {
    link.stop();
    await host.close();
  });
  link.start();
  await waitFor(() => link.connected && host.sockets.size === 1);
  host.broadcast('not json\n\n[1,2]\n{"type":"somethingNew","x":1}\n');
  await waitFor(() => messages.some((m) => m.type === 'somethingNew'));
  assert.ok(link.connected);
});

test('HostLink reconnects after the host drops the connection', async (t) => {
  const host = new FakeHost();
  await host.listen();
  const { link, events } = makeLink(host);
  t.after(async () => {
    link.stop();
    await host.close();
  });
  link.start();
  await waitFor(() => link.connected && host.sockets.size === 1);
  host.dropAll();
  await waitFor(() => events.some((e) => e[0] === 'disconnect'), { what: 'disconnect' });
  assert.equal(link.send({ type: 'ping' }), false);
  await waitFor(() => host.connections === 2 && link.connected, { what: 'reconnect' });
  host.dropAll();
  await waitFor(() => host.connections === 3 && link.connected, { what: 'second reconnect' });
});

test('HostLink drops a silent host after the silence timeout', async (t) => {
  const host = new FakeHost();
  host.replyToPing = false;
  await host.listen();
  const { link, events } = makeLink(host, { silenceMs: 120 });
  t.after(async () => {
    link.stop();
    await host.close();
  });
  const started = Date.now();
  link.start();
  await waitFor(() => events.some((e) => e[0] === 'disconnect'), { what: 'silence drop' });
  assert.deepEqual(events.find((e) => e[0] === 'disconnect'), ['disconnect', 'host silent']);
  assert.ok(Date.now() - started >= 100);
  await waitFor(() => host.connections >= 2, { what: 'reconnect after silence' });
});

test('HostLink backs off while the host is away and resets once it talks', async (t) => {
  // Find a port with nothing listening on it.
  const probe = net.createServer();
  await new Promise((r) => probe.listen(0, '127.0.0.1', r));
  const port = probe.address().port;
  await new Promise((r) => probe.close(r));

  const attempts = [];
  let resolved = 0;
  const link = new HostLink({
    resolveHost: async () => {
      resolved++;
      return { host: '127.0.0.1', port };
    },
    backoff: (n) => {
      attempts.push(n);
      return 5;
    },
  });
  t.after(() => link.stop());
  link.start();
  await waitFor(() => attempts.length >= 6, { what: 'six failed attempts' });
  assert.deepEqual(attempts.slice(0, 6), [0, 1, 2, 3, 4, 5]);
  assert.ok(resolved >= 6, 'the host is looked up again for every attempt');

  // Now the host appears on that port.
  const host = new FakeHost();
  await host.listen(port);
  t.after(() => host.close());
  await waitFor(() => link.connected, { what: 'connect' });
  await waitFor(() => host.lines.length > 0);
  await new Promise((r) => setTimeout(r, 30));
  const before = attempts.length;
  host.dropAll();
  await waitFor(() => attempts.length > before, { what: 'retry after drop' });
  assert.equal(attempts[before], 0, 'backoff starts over after a working connection');
});

test('HostLink keeps trying when the host cannot be found', async (t) => {
  let calls = 0;
  const attempts = [];
  const link = new HostLink({
    resolveHost: async () => {
      calls++;
      if (calls === 2) throw new Error('lookup blew up');
      return null;
    },
    backoff: () => 5,
  });
  link.on('attempt', (target) => attempts.push(target));
  t.after(() => link.stop());
  link.start();
  await waitFor(() => calls >= 4, { what: 'repeated lookups' });
  assert.ok(!link.connected);
  assert.ok(attempts.every((a) => a === null));
});

test('HostLink.stop() ends everything and no reconnect follows', async () => {
  const host = new FakeHost();
  await host.listen();
  const { link, events } = makeLink(host);
  link.start();
  await waitFor(() => link.connected && host.sockets.size === 1);
  link.stop();
  assert.ok(!link.connected);
  assert.equal(link.send({ type: 'ping' }), false);
  await waitFor(() => host.sockets.size === 0, { what: 'socket closed' });
  await new Promise((r) => setTimeout(r, 80));
  assert.equal(host.connections, 1);
  assert.deepEqual(events.map((e) => e[0]), ['connect', 'disconnect']);
  await host.close();
});
