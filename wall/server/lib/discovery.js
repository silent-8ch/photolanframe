'use strict';

const { spawn: nodeSpawn } = require('node:child_process');

const SERVICE_TYPE = '_photowall._tcp';
// Part of macOS; on Windows it comes with Apple's Bonjour and is found on the PATH.
const DNS_SD = process.platform === 'win32' ? 'dns-sd' : '/usr/bin/dns-sd';

/**
 * `dns-sd -B` output line ->
 *   { name, type, domain } for an "Add" row, else null.
 *
 *   Timestamp     A/R    Flags  if Domain   Service Type      Instance Name
 *   14:02:11.123  Add        2  12 local.   _photowall._tcp.  Photo Wall
 */
function parseBrowseLine(line) {
  const m = /^\s*\S+\s+Add\s+\S+\s+\d+\s+(\S+)\s+(\S+)\s+(.*\S)\s*$/.exec(line);
  if (!m) return null;
  return { domain: m[1], type: m[2], name: m[3] };
}

/**
 * `dns-sd -L` output line ->
 *   { target, port } from "... can be reached at Jelly.local.:47801 (interface 12)"
 */
function parseResolveLine(line) {
  const m = /can be reached at\s+(\S+?):(\d+)(?:\s|$)/.exec(line);
  if (!m) return null;
  const port = Number(m[2]);
  if (!(port > 0 && port < 65536)) return null;
  return { target: m[1], port };
}

/**
 * `dns-sd -G v4` output line -> IPv4 address of an "Add" row, else null.
 *
 *   Timestamp     A/R  Flags  if Hostname       Address        TTL
 *   14:02:11.456  Add      2  12 Jelly.local.   192.168.1.50   120
 */
function parseAddressLine(line) {
  const m = /^\s*\S+\s+Add\s+\S+\s+\d+\s+\S+\s+(\d{1,3}(?:\.\d{1,3}){3})(?:\s|$)/.exec(line);
  if (!m) return null;
  if (m[1] === '0.0.0.0') return null;
  return m[1];
}

/**
 * Runs `dns-sd <args>` (which never exits by itself) until `parse` accepts a
 * line of its output or `timeoutMs` passes. Resolves to the parsed value or
 * null; never rejects.
 */
function runUntil({ spawn, command, args, parse, timeoutMs, track }) {
  return new Promise((resolve) => {
    let child;
    let done = false;
    let buf = '';
    let timer = null;
    const finish = (value) => {
      if (done) return;
      done = true;
      if (timer) clearTimeout(timer);
      if (track) track.delete(kill);
      kill();
      resolve(value);
    };
    const kill = () => {
      try {
        if (child) child.kill();
      } catch {}
    };
    try {
      child = spawn(command, args, { stdio: ['ignore', 'pipe', 'ignore'] });
    } catch {
      return resolve(null);
    }
    if (track) track.add(kill);
    timer = setTimeout(() => finish(null), timeoutMs);
    child.on('error', () => finish(null));
    child.on('exit', () => finish(null));
    child.stdout.on('data', (chunk) => {
      buf += chunk.toString('utf8');
      let i;
      while (!done && (i = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, i);
        buf = buf.slice(i + 1);
        const value = parse(line);
        if (value) finish(value);
      }
      if (buf.length > 65536) buf = '';
    });
  });
}

/**
 * Finds the wall host with `dns-sd`: browse -> resolve -> address.
 * `discover()` resolves to `{ host, port, name }` or null.
 */
function createDiscovery({ spawn = nodeSpawn, command = DNS_SD, timeoutMs = 3000 } = {}) {
  const active = new Set();
  const run = (args, parse) => runUntil({ spawn, command, args, parse, timeoutMs, track: active });

  async function discover() {
    const found = await run(['-B', SERVICE_TYPE, 'local.'], (line) => {
      const b = parseBrowseLine(line);
      return b && b.type.replace(/\.$/, '') === SERVICE_TYPE ? b : null;
    });
    if (!found) return null;
    const srv = await run(['-L', found.name, SERVICE_TYPE, found.domain], parseResolveLine);
    if (!srv) return null;
    const address = await run(['-G', 'v4', srv.target], parseAddressLine);
    if (!address) return null;
    return { host: address, port: srv.port, name: found.name };
  }

  function close() {
    for (const kill of [...active]) kill();
    active.clear();
  }

  return { discover, close };
}

module.exports = {
  DNS_SD,
  SERVICE_TYPE,
  createDiscovery,
  parseAddressLine,
  parseBrowseLine,
  parseResolveLine,
};
