'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { EventEmitter } = require('node:events');
const { createDiscovery, parseAddressLine, parseBrowseLine, parseResolveLine } = require('../lib/discovery');
const { parseArgs } = require('../lib/config');

const BROWSE = [
  'Browsing for _photowall._tcp.local.',
  'DATE: ---Tue 01 Dec 2026---',
  '14:46:06.920  ...STARTING...',
  'Timestamp     A/R    Flags  if Domain               Service Type         Instance Name',
  '14:46:06.921  Add        2  15 local.               _photowall._tcp.     Photo Wall',
];
const RESOLVE = [
  'Lookup Photo Wall._photowall._tcp.local.',
  '14:46:07.100  Photo\\032Wall._photowall._tcp.local. can be reached at Android.local.:47801 (interface 15)',
];
const ADDRESS = [
  'Timestamp     A/R  Flags         IF  Hostname                               Address                                      TTL',
  '14:46:08.934  Add  40000002      15  Android.local.                         192.168.7.20                                 120',
];

test('parseBrowseLine', () => {
  assert.deepEqual(parseBrowseLine(BROWSE[4]), { domain: 'local.', type: '_photowall._tcp.', name: 'Photo Wall' });
  for (const line of BROWSE.slice(0, 4)) assert.equal(parseBrowseLine(line), null, line);
  assert.equal(parseBrowseLine('14:46:06.921  Rmv        0  15 local.               _photowall._tcp.     Photo Wall'), null);
});

test('parseResolveLine', () => {
  assert.deepEqual(parseResolveLine(RESOLVE[1]), { target: 'Android.local.', port: 47801 });
  assert.equal(parseResolveLine(RESOLVE[0]), null);
  assert.equal(parseResolveLine('x can be reached at host.local.:99999 (interface 1)'), null);
});

test('parseAddressLine', () => {
  assert.equal(parseAddressLine(ADDRESS[1]), '192.168.7.20');
  assert.equal(parseAddressLine(ADDRESS[0]), null);
  assert.equal(parseAddressLine('14:46:08.934  Rmv  40000002      15  Android.local.   192.168.7.20   120'), null);
  assert.equal(parseAddressLine('14:46:08.934  Add  40000002      15  Android.local.   0.0.0.0   0   No Such Record'), null);
});

/** A stand-in for child_process.spawn that plays back canned dns-sd output. */
function fakeSpawn(script) {
  const calls = [];
  const spawn = (command, args) => {
    const child = new EventEmitter();
    child.stdout = new EventEmitter();
    child.killed = false;
    child.kill = () => {
      child.killed = true;
    };
    calls.push({ command, args, child });
    const lines = script(args) || [];
    setImmediate(() => {
      // Deliver in awkward chunks to exercise line buffering.
      const text = lines.map((l) => l + '\n').join('');
      const mid = Math.floor(text.length / 2);
      child.stdout.emit('data', Buffer.from(text.slice(0, mid)));
      child.stdout.emit('data', Buffer.from(text.slice(mid)));
    });
    return child;
  };
  return { spawn, calls };
}

test('discover: browse, resolve, look up the address', async () => {
  const { spawn, calls } = fakeSpawn((args) => ({ '-B': BROWSE, '-L': RESOLVE, '-G': ADDRESS })[args[0]]);
  const d = createDiscovery({ spawn, timeoutMs: 500 });
  assert.deepEqual(await d.discover(), { host: '192.168.7.20', port: 47801, name: 'Photo Wall' });
  assert.deepEqual(calls.map((c) => c.args), [
    ['-B', '_photowall._tcp', 'local.'],
    ['-L', 'Photo Wall', '_photowall._tcp', 'local.'],
    ['-G', 'v4', 'Android.local.'],
  ]);
  assert.ok(calls.every((c) => c.command === '/usr/bin/dns-sd'));
  assert.ok(calls.every((c) => c.child.killed), 'every dns-sd process is stopped');
});

test('discover: nothing on the network resolves to null after the timeout', async () => {
  const { spawn, calls } = fakeSpawn((args) => (args[0] === '-B' ? BROWSE.slice(0, 4) : []));
  const d = createDiscovery({ spawn, timeoutMs: 40 });
  assert.equal(await d.discover(), null);
  assert.equal(calls.length, 1);
  assert.ok(calls[0].child.killed);
});

test('discover: a failing step resolves to null', async () => {
  const noAddress = fakeSpawn((args) => ({ '-B': BROWSE, '-L': RESOLVE, '-G': ADDRESS.slice(0, 1) })[args[0]]);
  assert.equal(await createDiscovery({ spawn: noAddress.spawn, timeoutMs: 40 }).discover(), null);
  assert.equal(noAddress.calls.length, 3);

  const noResolve = fakeSpawn((args) => ({ '-B': BROWSE })[args[0]]);
  assert.equal(await createDiscovery({ spawn: noResolve.spawn, timeoutMs: 40 }).discover(), null);
  assert.equal(noResolve.calls.length, 2);
});

test('discover: dns-sd missing or crashing resolves to null', async () => {
  const throws = createDiscovery({
    spawn: () => {
      throw new Error('ENOENT');
    },
    timeoutMs: 40,
  });
  assert.equal(await throws.discover(), null);

  const errors = createDiscovery({
    spawn: () => {
      const child = new EventEmitter();
      child.stdout = new EventEmitter();
      child.kill = () => {};
      setImmediate(() => child.emit('error', new Error('ENOENT')));
      return child;
    },
    timeoutMs: 1000,
  });
  assert.equal(await errors.discover(), null);

  const real = createDiscovery({ command: '/nonexistent/dns-sd', timeoutMs: 1000 });
  assert.equal(await real.discover(), null);
});

test('close() stops a browse that is still running', async () => {
  const { spawn, calls } = fakeSpawn(() => []);
  const d = createDiscovery({ spawn, timeoutMs: 60 });
  const pending = d.discover();
  await new Promise((r) => setImmediate(r));
  d.close();
  assert.ok(calls[0].child.killed);
  assert.equal(await pending, null);
});

test('parseArgs: defaults, flags and environment', () => {
  assert.deepEqual(parseArgs([], {}), { help: false });
  assert.deepEqual(parseArgs(['--dir', '/p', '--port', '8080', '--host', '192.168.1.50'], {}), {
    help: false,
    dir: '/p',
    port: 8080,
    host: '192.168.1.50',
  });
  assert.deepEqual(parseArgs(['--port=0', '--host-port=5000', '--state=/s.json', '--cache', '/c'], {}), {
    help: false,
    port: 0,
    hostPort: 5000,
    stateFile: '/s.json',
    cacheDir: '/c',
  });
  const env = { PHOTOWALL_DIR: '/env', PHOTOWALL_PORT: '1234', PHOTOWALL_HOST: '10.0.0.9', PHOTOWALL_HOST_PORT: '4000' };
  assert.deepEqual(parseArgs([], env), { help: false, dir: '/env', port: 1234, host: '10.0.0.9', hostPort: 4000 });
  assert.equal(parseArgs(['--dir', '/flag'], env).dir, '/flag', 'flags win over the environment');
  assert.equal(parseArgs(['-h'], {}).help, true);
});

test('parseArgs: bad input is refused', () => {
  for (const bad of [['--port', 'abc'], ['--port', '70000'], ['--port'], ['--host-port', '0'], ['--nope'], ['stray'], ['--host', 'a b'], ['--host', 'http://x/'], ['--dir=']]) {
    assert.throws(() => parseArgs(bad, {}), Error, bad.join(' '));
  }
  assert.throws(() => parseArgs([], { PHOTOWALL_PORT: 'x' }));
});
