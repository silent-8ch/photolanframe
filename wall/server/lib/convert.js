'use strict';

// Converting pictures the wall's old Android decoders cannot read into ones
// they can: animated WebP -> animated GIF (ffmpeg), still WebP / HEIC ->
// JPEG or PNG (sips). Tools are spawned with argument arrays and timeouts.

const fs = require('node:fs');
const path = require('node:path');
const { execFile } = require('node:child_process');
const { gifInfo } = require('./imageinfo');

/** What the wall host accepts as an animated GIF (PROTOCOL.md, "Animated GIFs"). */
const GIF_LIMITS = { bytes: 20 * 1024 * 1024, side: 2048, pixelFrames: 60000000 };

const FFMPEG_CANDIDATES = ['/opt/homebrew/bin/ffmpeg', '/usr/local/bin/ffmpeg', '/usr/bin/ffmpeg'];

/** The tool's file name on this system: `ffmpeg` -> `ffmpeg.exe` on Windows. */
function exeName(name, platform = process.platform) {
  return platform === 'win32' ? `${name}.exe` : name;
}

/** The usual Mac / Linux places first, then every directory on the PATH (which is how Windows finds it). */
function findFfmpeg({ platform = process.platform, env = process.env } = {}) {
  const win = platform === 'win32';
  const onPath = String(env.PATH || env.Path || '')
    .split(win ? ';' : ':')
    .map((d) => d.trim().replace(/^"|"$/g, ''))
    .filter(Boolean)
    .map((d) => (win ? path.win32 : path.posix).join(d, exeName('ffmpeg', platform)));
  for (const p of [...(win ? [] : FFMPEG_CANDIDATES), ...onPath]) {
    try {
      fs.accessSync(p, fs.constants.X_OK);
      if (fs.statSync(p).isFile()) return p;
    } catch {}
  }
  return null;
}

/** Returns `run(args)` for one tool: resolves on exit 0, rejects otherwise. */
function toolRunner(command, timeoutMs) {
  return (args) =>
    new Promise((resolve, reject) => {
      if (!command) return reject(Object.assign(new Error('tool not installed'), { code: 'ENOENT' }));
      execFile(command, args, { timeout: timeoutMs, maxBuffer: 1024 * 1024 }, (err) => (err ? reject(err) : resolve()));
    });
}

function fitsGifLimits(info, bytes, limits = GIF_LIMITS) {
  return (
    bytes <= limits.bytes &&
    Math.max(info.width, info.height) <= limits.side &&
    info.width * info.height * info.frames <= limits.pixelFrames
  );
}

/**
 * The size (and, if needed, frame rate) to convert an animation at so that it
 * lands inside the host's limits. `fps` null keeps every frame and its timing.
 */
function gifTarget(info, { fps = null, shrink = 1, limits = GIF_LIMITS } = {}) {
  const total = info.durations.reduce((a, d) => a + (d > 0 ? d : 100), 0);
  const frames = fps ? Math.min(info.frames, Math.ceil((total / 1000) * fps) + 1) : info.frames;
  const scale = Math.min(
    1,
    limits.side / Math.max(info.width, info.height),
    Math.sqrt((0.95 * limits.pixelFrames) / (info.width * info.height * frames)),
  ) * shrink;
  return {
    fps,
    frames,
    scaled: scale < 1,
    width: Math.max(1, Math.floor(info.width * scale)),
    height: Math.max(1, Math.floor(info.height * scale)),
  };
}

function ffmpegGifArgs(input, output, target) {
  const chain = [];
  if (target.fps) chain.push(`fps=${target.fps}`);
  if (target.scaled) chain.push(`scale=${target.width}:${target.height}:flags=lanczos`);
  chain.push('split[a][b]');
  const filter =
    `[0:v]${chain.join(',')};[a]palettegen=stats_mode=diff[p];` +
    '[b][p]paletteuse=dither=sierra2_4a:diff_mode=rectangle';
  return [
    '-hide_banner', '-loglevel', 'error', '-nostdin', '-y',
    // Local files only, whatever the file claims to be.
    '-protocol_whitelist', 'file',
    '-i', input,
    '-filter_complex', filter,
    // Keep each frame's own duration instead of resampling to a fixed rate.
    '-fps_mode', 'passthrough',
    '-loop', '0',
    '-f', 'gif', output,
  ];
}

/**
 * Converts the animated WebP at `input` (described by `info`, from webpInfo)
 * into a GIF at `output` that the wall host will play. Tries the full frame
 * rate first, then 10 and 5 frames per second, shrinking as needed.
 * Throws an Error whose message can be shown to the user.
 */
async function animatedWebpToGif({ input, output, info, runFfmpeg, limits = GIF_LIMITS }) {
  if (!(info.width > 0 && info.height > 0 && info.frames > 1)) throw new Error('This animated WebP is damaged');
  const total = info.durations.reduce((a, d) => a + (d > 0 ? d : 100), 0);
  const average = total / info.frames;
  let shrink = 1;
  let lastProblem = 'ffmpeg could not convert this animated WebP';
  const ladder = [null, 10, 5, 5];
  // So many frames that keeping them all would need a tiny picture: start lower.
  const full = gifTarget(info, { limits });
  if (full.width < info.width / 2 && Math.max(info.width, info.height) <= limits.side) ladder[0] = 10;
  for (const step of ladder) {
    // A lower frame rate only helps if the source is faster than that.
    const fps = step && average < 1000 / step ? step : null;
    const target = gifTarget(info, { fps, shrink, limits });
    try {
      await runFfmpeg(ffmpegGifArgs(input, output, target));
    } catch (e) {
      fs.rmSync(output, { force: true });
      if (e && e.code === 'ENOENT') {
        throw new Error('Animated WebP has to be converted to GIF, and ffmpeg is not installed on this Mac');
      }
      throw new Error('ffmpeg could not convert this animated WebP');
    }
    let out = null;
    let bytes = 0;
    try {
      const data = fs.readFileSync(output);
      bytes = data.length;
      out = gifInfo(data);
    } catch {}
    if (!out || out.frames < 2 || (!fps && out.frames !== info.frames)) {
      // An ffmpeg without the animated WebP decoder yields just one frame.
      fs.rmSync(output, { force: true });
      throw new Error('The ffmpeg on this Mac cannot read animated WebP');
    }
    if (fitsGifLimits(out, bytes, limits)) return { ...out, bytes };
    lastProblem = 'This animated WebP is too large to convert for the wall';
    shrink *= bytes > limits.bytes ? Math.min(0.8, Math.sqrt(limits.bytes / bytes) * 0.9) : 0.8;
    fs.rmSync(output, { force: true });
  }
  throw new Error(lastProblem);
}

const DEFAULT_GIF_MAX = 720;

/** True for an animation whose longest side is over `max` pixels. */
function needsShrink(info, max = DEFAULT_GIF_MAX) {
  return !!info && info.frames > 1 && Math.max(info.width, info.height) > max;
}

/** The size an animation is shrunk to: longest side exactly `max`. */
function shrinkSize(info, max = DEFAULT_GIF_MAX) {
  const k = max / Math.max(info.width, info.height);
  return { width: Math.max(1, Math.round(info.width * k)), height: Math.max(1, Math.round(info.height * k)) };
}

/**
 * Writes a copy of the animated GIF at `input` (described by `info`, from
 * gifInfo) to `output`, scaled so its longest side is `max`. Every frame and
 * its delay must survive, otherwise this throws and nothing is left behind.
 */
async function shrinkGif({ input, output, info, max = DEFAULT_GIF_MAX, runFfmpeg }) {
  const size = shrinkSize(info, max);
  const args = ffmpegGifArgs(input, output, { fps: null, scaled: true, ...size });
  // Read the GIF's own delays as they are (ffmpeg would raise very short ones).
  args.splice(args.indexOf('-i'), 0, '-min_delay', '0', '-max_gif_delay', '65535');
  try {
    await runFfmpeg(args);
  } catch (e) {
    fs.rmSync(output, { force: true });
    throw new Error(e && e.code === 'ENOENT' ? 'ffmpeg is not installed' : 'ffmpeg failed');
  }
  let out = null;
  try {
    out = gifInfo(fs.readFileSync(output));
  } catch {}
  const same =
    out &&
    out.frames === info.frames &&
    out.delays.every((d, i) => d === info.delays[i]) &&
    Math.max(out.width, out.height) <= max;
  if (!same) {
    fs.rmSync(output, { force: true });
    throw new Error('the frame timing did not survive');
  }
  return out;
}

/** sips arguments for a still conversion to JPEG or PNG. */
function sipsStillArgs(input, output, format) {
  return format === 'png'
    ? ['-s', 'format', 'png', input, '--out', output]
    : ['-s', 'format', 'jpeg', '-s', 'formatOptions', '90', input, '--out', output];
}

/**
 * The ffmpeg arguments that do what the given sips arguments ask for (Windows has no sips):
 * format jpeg/png, `formatOptions` quality, `-Z` longest side, input, `--out` output.
 * The output format follows the output file's extension.
 */
function sipsToFfmpegArgs(args) {
  let quality = 90;
  let side = 0;
  let output = null;
  let png = false;
  const inputs = [];
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === '-s') {
      const key = args[++i];
      const value = args[++i];
      if (key === 'format') png = value === 'png';
      else if (key === 'formatOptions') quality = Number(value) || quality;
    } else if (a === '-Z') side = Number(args[++i]) || 0;
    else if (a === '--out') output = args[++i];
    else inputs.push(a);
  }
  const out = ['-v', 'error', '-y', '-protocol_whitelist', 'file', '-i', inputs[0]];
  if (side > 0) out.push('-vf', `scale=w='if(gt(iw,ih),${side},-2)':h='if(gt(iw,ih),-2,${side})'`);
  out.push('-frames:v', '1', '-update', '1');
  // ffmpeg's JPEG scale runs from 2 (best) to 31: 90 -> 3, 75 -> 6
  if (!png) out.push('-q:v', String(Math.max(2, Math.min(31, Math.round((100 - quality) / 4.5) + 1))), '-pix_fmt', 'yuvj420p');
  out.push(output);
  return out;
}

module.exports = {
  DEFAULT_GIF_MAX,
  GIF_LIMITS,
  animatedWebpToGif,
  needsShrink,
  shrinkGif,
  shrinkSize,
  ffmpegGifArgs,
  findFfmpeg,
  fitsGifLimits,
  gifTarget,
  exeName,
  sipsStillArgs,
  sipsToFfmpegArgs,
  toolRunner,
};
