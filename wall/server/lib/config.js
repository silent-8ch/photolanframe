'use strict';

const USAGE = `Photo Wall image feed

Usage: node server.js [options]

  --dir <path>        picture folder            (env PHOTOWALL_DIR, default ./pictures)
  --port <n>          HTTP port                 (env PHOTOWALL_PORT, default 47900)
  --host <ip>         wall host address         (env PHOTOWALL_HOST, default: find it with Bonjour)
  --host-port <n>     wall host control port    (env PHOTOWALL_HOST_PORT, default 47801)
  --state <file>      settings file             (default ./state.json)
  --cache <path>      cache for converted files (default ./.cache)
  --gif-max <px>      shrink animated GIFs to this longest side (default 720)
  --giphy-key <key>   GIPHY API key            (env GIPHY_API_KEY; or enter it on the page)
  --giphy-base <url>  GIPHY API address        (env PHOTOWALL_GIPHY_BASE, default https://api.giphy.com)
  --photos-db <file>  photo index database, for random pictures of a photo collection
                                                (env PHOTOWALL_PHOTOS_DB; remembered in the settings file)
  --photos-root <dir> the folder the paths in that index start from
                                                (env PHOTOWALL_PHOTOS_ROOT; remembered too)
  -h, --help          show this help
`;

const OPTIONS = {
  '--dir': 'dir',
  '--port': 'port',
  '--host': 'host',
  '--host-port': 'hostPort',
  '--state': 'stateFile',
  '--cache': 'cacheDir',
  '--gif-max': 'gifMax',
  '--giphy-key': 'giphyKey',
  '--giphy-base': 'giphyBase',
  '--photos-db': 'photosDb',
  '--photos-root': 'photosRoot',
};

function parsePort(value, what, allowZero) {
  const n = Number(value);
  if (!/^\d+$/.test(String(value).trim()) || n > 65535 || (n === 0 && !allowZero)) {
    throw new Error(`${what} must be a port number, got "${value}"`);
  }
  return n;
}

/** Command line + environment -> options for createApp. Throws on bad input. */
function parseArgs(argv, env = {}) {
  const out = { help: false };
  if (env.PHOTOWALL_DIR) out.dir = env.PHOTOWALL_DIR;
  if (env.PHOTOWALL_PORT) out.port = env.PHOTOWALL_PORT;
  if (env.PHOTOWALL_HOST) out.host = env.PHOTOWALL_HOST;
  if (env.PHOTOWALL_HOST_PORT) out.hostPort = env.PHOTOWALL_HOST_PORT;
  if (env.GIPHY_API_KEY) out.giphyKey = env.GIPHY_API_KEY;
  if (env.PHOTOWALL_GIPHY_BASE) out.giphyBase = env.PHOTOWALL_GIPHY_BASE;
  if (env.PHOTOWALL_PHOTOS_DB) out.photosDb = env.PHOTOWALL_PHOTOS_DB;
  if (env.PHOTOWALL_PHOTOS_ROOT) out.photosRoot = env.PHOTOWALL_PHOTOS_ROOT;

  for (let i = 0; i < argv.length; i++) {
    let arg = argv[i];
    if (arg === '-h' || arg === '--help') {
      out.help = true;
      continue;
    }
    let value;
    const eq = arg.indexOf('=');
    if (arg.startsWith('--') && eq > 0) {
      value = arg.slice(eq + 1);
      arg = arg.slice(0, eq);
    }
    const key = OPTIONS[arg];
    if (!key) throw new Error(`unknown option "${argv[i]}"`);
    if (value === undefined) {
      value = argv[++i];
      if (value === undefined) throw new Error(`${arg} needs a value`);
    }
    if (value === '') throw new Error(`${arg} needs a value`);
    out[key] = value;
  }

  if (out.port !== undefined) out.port = parsePort(out.port, 'port', true);
  if (out.hostPort !== undefined) out.hostPort = parsePort(out.hostPort, 'host port', false);
  if (out.host !== undefined && !/^[A-Za-z0-9.:_-]+$/.test(out.host)) {
    throw new Error(`host must be an IP address or host name, got "${out.host}"`);
  }
  if (out.gifMax !== undefined) {
    const n = Number(out.gifMax);
    if (!/^\d+$/.test(String(out.gifMax).trim()) || n < 16 || n > 2048) {
      throw new Error(`--gif-max must be a number of pixels from 16 to 2048, got "${out.gifMax}"`);
    }
    out.gifMax = n;
  }
  if (out.giphyKey !== undefined && !/^[A-Za-z0-9_-]{8,128}$/.test(out.giphyKey)) {
    // The value itself is deliberately not echoed.
    throw new Error('the GIPHY API key does not look right (letters and digits expected)');
  }
  if (out.giphyBase !== undefined) {
    let ok = false;
    try {
      const u = new URL(out.giphyBase);
      ok = (u.protocol === 'https:' || u.protocol === 'http:') && !u.username && !u.password && !u.search && !u.hash;
    } catch {}
    if (!ok) throw new Error('the GIPHY address must be an http(s) URL');
  }
  return out;
}

module.exports = { parseArgs, USAGE };
