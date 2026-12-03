'use strict';

// Just enough WebP and GIF container parsing to tell stills from animations
// and to count frames and their durations. No pixel decoding.

function isWebp(buf) {
  return (
    Buffer.isBuffer(buf) &&
    buf.length >= 12 &&
    buf.toString('latin1', 0, 4) === 'RIFF' &&
    buf.toString('latin1', 8, 12) === 'WEBP'
  );
}

function u24(buf, at) {
  return buf[at] | (buf[at + 1] << 8) | (buf[at + 2] << 16);
}

/**
 * Describes a WebP file, or returns null if `buf` is not one.
 *
 *   { animated, hasAlpha, width, height, frames, durations: [ms, ...] }
 *
 * A truncated buffer (for instance only the first kilobytes of a file) still
 * yields `animated` and the canvas size, since those are in the first chunk.
 */
function webpInfo(buf) {
  if (!isWebp(buf)) return null;
  const info = { animated: false, hasAlpha: false, width: 0, height: 0, frames: 0, durations: [] };
  let at = 12;
  let first = true;
  while (at + 8 <= buf.length) {
    const fourcc = buf.toString('latin1', at, at + 4);
    const size = buf.readUInt32LE(at + 4);
    const body = at + 8;
    const have = (n) => body + n <= buf.length;
    if (fourcc === 'VP8X' && have(10)) {
      const flags = buf[body];
      if (flags & 0x02) info.animated = true;
      if (flags & 0x10) info.hasAlpha = true;
      info.width = u24(buf, body + 4) + 1;
      info.height = u24(buf, body + 7) + 1;
    } else if (fourcc === 'ANIM') {
      info.animated = true;
    } else if (fourcc === 'ANMF') {
      info.animated = true;
      if (have(16)) {
        info.frames++;
        info.durations.push(u24(buf, body + 12));
      }
    } else if (fourcc === 'ALPH') {
      info.hasAlpha = true;
    } else if (first && fourcc === 'VP8 ' && have(10)) {
      // Lossy bitstream: 3-byte frame tag, start code 9d 01 2a, 14-bit sizes.
      if (buf[body + 3] === 0x9d && buf[body + 4] === 0x01 && buf[body + 5] === 0x2a) {
        info.width = buf.readUInt16LE(body + 6) & 0x3fff;
        info.height = buf.readUInt16LE(body + 8) & 0x3fff;
      }
    } else if (first && fourcc === 'VP8L' && have(5) && buf[body] === 0x2f) {
      const bits = buf.readUInt32LE(body + 1);
      info.width = (bits & 0x3fff) + 1;
      info.height = ((bits >>> 14) & 0x3fff) + 1;
      if ((bits >>> 28) & 1) info.hasAlpha = true;
    }
    first = false;
    at = body + size + (size & 1);
  }
  if (!info.animated) info.frames = 1;
  return info;
}

function isGif(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 6) return false;
  const sig = buf.toString('latin1', 0, 6);
  return sig === 'GIF87a' || sig === 'GIF89a';
}

/**
 * Describes a GIF, or returns null if `buf` is not a well-formed one.
 *
 *   { width, height, frames, delays: [ms, ...] }
 *
 * `delays` are the raw delays (hundredths x 10), one per frame.
 */
function gifInfo(buf) {
  if (!isGif(buf) || buf.length < 13) return null;
  const info = { width: buf.readUInt16LE(6), height: buf.readUInt16LE(8), frames: 0, delays: [] };
  let at = 13;
  const packed = buf[10];
  if (packed & 0x80) at += 3 * (1 << ((packed & 7) + 1));
  let delay = 0;
  const skipSubBlocks = () => {
    for (;;) {
      if (at >= buf.length) return false;
      const n = buf[at++];
      if (n === 0) return true;
      at += n;
    }
  };
  while (at < buf.length) {
    const block = buf[at++];
    if (block === 0x3b) return info; // trailer
    if (block === 0x21) {
      const label = buf[at++];
      if (label === 0xf9 && at + 5 <= buf.length && buf[at] === 4) delay = buf.readUInt16LE(at + 2) * 10;
      if (!skipSubBlocks()) return null;
    } else if (block === 0x2c) {
      if (at + 9 > buf.length) return null;
      const local = buf[at + 8];
      at += 9;
      if (local & 0x80) at += 3 * (1 << ((local & 7) + 1));
      at += 1; // LZW minimum code size
      if (!skipSubBlocks()) return null;
      info.frames++;
      info.delays.push(delay);
      delay = 0;
    } else {
      return null;
    }
  }
  // No trailer: tolerate if at least one complete frame was read.
  return info.frames ? info : null;
}

module.exports = { gifInfo, isGif, isWebp, webpInfo };
