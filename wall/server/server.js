#!/usr/bin/env node
'use strict';

const os = require('node:os');
const { createApp } = require('./lib/app');
const { parseArgs, USAGE } = require('./lib/config');

function log(message) {
  console.log(`${new Date().toISOString().slice(11, 19)} ${message}`);
}

function lanAddresses() {
  const out = [];
  for (const list of Object.values(os.networkInterfaces())) {
    for (const a of list || []) if (a.family === 'IPv4' && !a.internal) out.push(a.address);
  }
  return out;
}

async function main() {
  let options;
  try {
    options = parseArgs(process.argv.slice(2), process.env);
  } catch (e) {
    console.error(`${e.message}\n\n${USAGE}`);
    process.exit(2);
  }
  if (options.help) {
    console.log(USAGE);
    return;
  }

  const app = createApp({ ...options, log });
  let port;
  try {
    ({ port } = await app.start());
  } catch (e) {
    const why = e.code === 'EADDRINUSE' ? `port ${options.port ?? 47900} is already in use` : e.message;
    console.error(`could not start: ${why}`);
    await app.stop().catch(() => {});
    process.exit(1);
  }

  log(`pictures: ${app.ctl.dir}`);
  log(`control page: http://localhost:${port}/`);
  for (const a of lanAddresses()) log(`control page: http://${a}:${port}/`);
  log(options.host ? `wall host: ${options.host}` : 'looking for the wall host (_photowall._tcp)');
  if (options.giphyBase) log(`GIPHY API: ${options.giphyBase}`);

  let stopping = false;
  const shutdown = () => {
    if (stopping) process.exit(1);
    stopping = true;
    app.stop().then(
      () => process.exit(0),
      () => process.exit(1),
    );
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
}

main();
