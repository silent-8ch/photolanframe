'use strict';

// Keeps the latest camera report per device and sends it live to the page as
// Server-Sent Events (GET /api/sense).
//
// Events (each `data:` is JSON with `now`, this server's clock in ms):
//   snapshot     { now, devices, reports, tilt, calibration }   once, on connecting
//   sense        { now, report }             a device reported
//   devices      { now, devices }            the wall's layout changed
//   tilt         { now, tilt }               the wall's lean changed (null: unknown)
//   calibration  { now, calibration }        the camera calibration changed (null: none)
// A report is `{ sense, seen }`: the tidied message and when we got it (our clock).

const { tidySense } = require('./sense');

const MAX_CLIENTS = 8;
const KEEPALIVE_MS = 15000;
const MAX_BUFFERED = 256 * 1024; // a client this far behind is dropped

class SenseHub {
  constructor({ now = Date.now, maxClients = MAX_CLIENTS, keepaliveMs = KEEPALIVE_MS, maxBuffered = MAX_BUFFERED } = {}) {
    this._now = now;
    this._max = maxClients;
    this._keepaliveMs = keepaliveMs;
    this._maxBuffered = maxBuffered;
    this._clients = new Set();
    this._reports = new Map(); // id -> { sense, seen }
    this._devices = [];
    this._devicesSig = '[]';
    this._tilt = null;
    this._calibration = null;
    this._keepalive = null;
  }

  get clients() {
    return this._clients.size;
  }

  /** The latest report per device, as a plain object. */
  reports() {
    return Object.fromEntries(this._reports);
  }

  /** A `sense` message from the host. Returns the tidied report, or null if unusable. */
  update(msg) {
    const sense = tidySense(msg);
    if (!sense) return null;
    const report = { sense, seen: this._now() };
    this._reports.set(sense.id, report);
    // Devices that left the wall do not pile up.
    if (this._reports.size > 64) this._reports.delete(this._reports.keys().next().value);
    this._broadcast('sense', { report });
    return report;
  }

  /** The wall's devices with their geometry (sense.readGeometry). Sent only when they change. */
  setDevices(devices) {
    const sig = JSON.stringify(devices);
    if (sig === this._devicesSig) return;
    this._devices = devices;
    this._devicesSig = sig;
    const ids = new Set(devices.map((d) => d.id));
    for (const id of this._reports.keys()) if (!ids.has(id)) this._reports.delete(id);
    this._broadcast('devices', { devices });
  }

  get tilt() {
    return this._tilt;
  }

  get calibration() {
    return this._calibration;
  }

  /** The wall's tilt from the host's state (sense.tidyTilt). Sent only when it changes. */
  setTilt(tilt) {
    if (JSON.stringify(tilt) === JSON.stringify(this._tilt)) return;
    this._tilt = tilt;
    this._broadcast('tilt', { tilt });
  }

  /** The camera calibration from the host's state (sense.tidyCalibration). Sent only when it changes. */
  setCalibration(calibration) {
    if (JSON.stringify(calibration) === JSON.stringify(this._calibration)) return;
    this._calibration = calibration;
    this._broadcast('calibration', { calibration });
  }

  /** The host is gone: nothing is known any more. */
  clear() {
    this._reports.clear();
    this.setDevices([]);
    this.setTilt(null);
    this.setCalibration(null);
  }

  /** Takes over a GET request as an event stream. False (nothing written) when there are too many. */
  attach(req, res) {
    if (this._clients.size >= this._max) return false;
    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-store',
      Connection: 'keep-alive',
      'X-Accel-Buffering': 'no',
    });
    if (req.socket && req.socket.setNoDelay) req.socket.setNoDelay(true);
    const client = { req, res };
    this._clients.add(client);
    const drop = () => this._drop(client);
    req.on('close', drop);
    res.on('close', drop);
    res.on('error', drop);
    res.write('retry: 2000\n\n');
    this._send(client, 'snapshot', { devices: this._devices, reports: this.reports(), tilt: this._tilt, calibration: this._calibration });
    this._startKeepalive();
    return true;
  }

  /** Ends every stream. */
  close() {
    for (const c of [...this._clients]) {
      this._drop(c);
      try {
        c.res.end();
      } catch {}
    }
  }

  _drop(client) {
    if (!this._clients.delete(client)) return;
    if (!this._clients.size && this._keepalive) {
      clearInterval(this._keepalive);
      this._keepalive = null;
    }
  }

  _startKeepalive() {
    if (this._keepalive || !(this._keepaliveMs > 0)) return;
    this._keepalive = setInterval(() => {
      for (const c of [...this._clients]) this._write(c, ': keepalive\n\n');
    }, this._keepaliveMs);
    if (this._keepalive.unref) this._keepalive.unref();
  }

  _broadcast(event, body) {
    if (!this._clients.size) return;
    const text = `event: ${event}\ndata: ${JSON.stringify({ now: this._now(), ...body })}\n\n`;
    for (const c of [...this._clients]) this._write(c, text);
  }

  _send(client, event, body) {
    this._write(client, `event: ${event}\ndata: ${JSON.stringify({ now: this._now(), ...body })}\n\n`);
  }

  _write(client, text) {
    const { res } = client;
    if (res.destroyed || res.writableEnded) return this._drop(client);
    if (res.writableLength > this._maxBuffered) {
      // Too slow to keep up: let it reconnect and start from a fresh snapshot.
      this._drop(client);
      res.destroy();
      return;
    }
    try {
      res.write(text);
    } catch {
      this._drop(client);
    }
  }
}

module.exports = { KEEPALIVE_MS, MAX_CLIENTS, SenseHub };
