#!/usr/bin/env node
'use strict';
// TeleDrive S3 gateway for Linux / macOS (Ubuntu, Debian, ...).
// Exposes the Telegram drive over the S3 protocol so other apps and scripts can store data on
// Telegram (AWS CLI, boto3, rclone, ...). The files land in the same Telegram drive as the apps.
const fs = require('fs');
const os = require('os');
const path = require('path');
const https = require('https');
const readline = require('readline');
const { spawnSync } = require('child_process');

// Dependencies (telegram, qrcode, big-integer) are installed in unix/node_modules by install.sh;
// the shared drive modules live in windows/src (copied to unix/app-src by install.sh).
const NODE_MODULES = path.join(__dirname, 'node_modules');
process.env.NODE_PATH = [NODE_MODULES, process.env.NODE_PATH].filter(Boolean).join(path.delimiter);
require('module').Module._initPaths();

const SRC_DIR = [path.join(__dirname, 'app-src'), path.join(__dirname, '..', 'windows', 'src')]
  .find((p) => fs.existsSync(path.join(p, 'engine.js')));

function fail(msg) { console.error('ERROR: ' + msg); process.exit(1); }
if (!SRC_DIR) fail('TeleDrive drive modules not found (run install.sh from this folder).');
const { Engine } = require(path.join(SRC_DIR, 'engine.js'));

const args = process.argv.slice(2);
function arg(name) {
  const withEq = args.find((a) => a.startsWith(name + '='));
  if (withEq) return withEq.slice(name.length + 1);
  const i = args.indexOf(name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : null;
}
function has(name) { return args.includes(name); }

if (has('--help') || has('-h')) {
  console.log(`TeleDrive S3 gateway (Telegram storage)

Usage: ./teledrive-s3.sh [options]

Options:
  --port <port>         S3 port (default 9000)
  --bind <address>      127.0.0.1 (this machine only, default) or 0.0.0.0 (all interfaces)
  --access-key <key>    S3 access key (auto-generated on first run)
  --secret-key <key>    S3 secret key (auto-generated on first run)
  --home <folder>       Data folder (default ~/.config/teledrive)
  --rclone <path>       rclone binary (default unix/vendor/rclone or rclone in PATH)
  -h, --help            Show this help

First run: enter your Telegram api_id / api_hash (my.telegram.org) and sign in with your phone.
After that it signs in automatically and keeps the S3 endpoint running until Ctrl+C.
`);
  process.exit(0);
}

const dataDir = arg('--home') || process.env.TELEDRIVE_HOME ||
  path.join(process.env.XDG_CONFIG_HOME || path.join(os.homedir(), '.config'), 'teledrive');
const configFile = path.join(dataDir, 'config.json');

let config = {};
try { config = JSON.parse(fs.readFileSync(configFile, 'utf8')); } catch { config = {}; }

function persist(c) {
  config = c;
  try {
    fs.mkdirSync(dataDir, { recursive: true });
    const tmp = configFile + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(c, null, 2), { mode: 0o600 });
    fs.renameSync(tmp, configFile);
    try { fs.chmodSync(configFile, 0o600); } catch { }
  } catch (e) { console.error('Could not save config:', e.message); }
}

function findRclone() {
  const cands = [arg('--rclone'), process.env.TELEDRIVE_RCLONE, process.env.RCLONE_PATH, path.join(__dirname, 'vendor', 'rclone')];
  const w = spawnSync('which', ['rclone'], { encoding: 'utf8' });
  if (w.status === 0 && w.stdout && w.stdout.trim()) cands.push(w.stdout.trim());
  cands.push('/usr/bin/rclone', '/usr/local/bin/rclone');
  for (const c of cands) {
    if (!c) continue;
    try { fs.accessSync(c, fs.constants.X_OK); return c; } catch { }
  }
  return null;
}

const REPO = 'alok0248/teledrive';
function localVersion() {
  try { return fs.readFileSync(path.join(__dirname, 'VERSION'), 'utf8').trim(); } catch { }
  try { return JSON.parse(fs.readFileSync(path.join(__dirname, 'package.json'), 'utf8')).version || '0.0.0'; } catch { }
  return '0.0.0';
}
function verParts(v) {
  const m = String(v || '').trim().replace(/^v/i, '').match(/^(\d+)\.(\d+)\.(\d+)/);
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : null;
}
function newerVersion(remote, local) {
  const a = verParts(remote), b = verParts(local);
  if (!a || !b) return false;
  for (let i = 0; i < 3; i++) if (a[i] !== b[i]) return a[i] > b[i];
  return false;
}
function checkUpdates() {
  return new Promise((resolve) => {
    const req = https.get(`https://api.github.com/repos/${REPO}/releases/latest`, {
      headers: { 'User-Agent': 'TeleDrive-Unix', Accept: 'application/vnd.github+json' },
      timeout: 8000,
    }, (res) => {
      if (res.statusCode !== 200) { res.resume(); return resolve(null); }
      let body = '';
      res.setEncoding('utf8');
      res.on('data', (c) => { body += c; if (body.length > 256 * 1024) req.destroy(); });
      res.on('end', () => {
        try {
          const j = JSON.parse(body);
          if (j.draft || j.prerelease || !j.tag_name) return resolve(null);
          resolve(String(j.tag_name).replace(/^v/i, ''));
        } catch { resolve(null); }
      });
    });
    req.on('timeout', () => { req.destroy(); resolve(null); });
    req.on('error', () => resolve(null));
  });
}

let rl = null;
function ask(question) {
  if (!rl) rl = readline.createInterface({ input: process.stdin, output: process.stdout });
  return new Promise((resolve) => rl.question(question, (a) => resolve(a.trim())));
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  const version = localVersion();
  console.log('TeleDrive S3 gateway v' + version + ' (Telegram storage)');
  console.log('Data folder:', dataDir);
  checkUpdates().then((latest) => {
    if (latest && newerVersion(latest, version)) {
      console.log('');
      console.log(`[update] Version ${latest} is available (you have ${version}). Run ./update.sh to update.`);
      console.log('');
    }
  }).catch(() => { });

  const rclone = findRclone();
  if (!rclone) fail('rclone not found. Run ./install.sh first (it downloads a current rclone with "serve s3"), or install rclone 1.66+ and run again.');

  if (!config.apiId || !config.apiHash) {
    console.log('');
    console.log('TeleDrive needs a Telegram app key: create one (free) at https://my.telegram.org -> API development tools.');
    config.apiId = await ask('api_id: ');
    config.apiHash = (await ask('api_hash: ')).toLowerCase();
    if (!/^\d{5,12}$/.test(config.apiId) || !/^[0-9a-f]{32}$/.test(config.apiHash)) fail('Invalid api_id or api_hash.');
    persist(config);
  }

  // The CLI always runs the S3 gateway.
  config.s3Enabled = true;
  if (!config.s3Bind) config.s3Bind = '127.0.0.1';
  if (!Number.isFinite(Number(config.s3Port)) || Number(config.s3Port) <= 0) config.s3Port = 9000;
  const portArg = arg('--port');
  if (portArg) {
    const n = Number(portArg);
    if (!Number.isInteger(n) || n < 1 || n > 65535) fail('Invalid port: ' + portArg);
    config.s3Port = n;
  }
  const bindArg = arg('--bind');
  if (bindArg) config.s3Bind = bindArg === '0.0.0.0' ? '0.0.0.0' : '127.0.0.1';
  const ak = arg('--access-key');
  if (ak) {
    if (/[,\s]/.test(ak.trim())) fail('Access key cannot contain commas or spaces.');
    config.s3AccessKey = ak.trim();
  }
  const sk = arg('--secret-key');
  if (sk) {
    if (sk.trim().length < 8 || /[,\s]/.test(sk.trim())) fail('Secret key must be at least 8 characters, no commas or spaces.');
    config.s3SecretKey = sk.trim();
  }
  persist(config);

  const engine = new Engine({
    dataDir,
    rclonePath: rclone,
    config,
    saveConfig: (c) => persist(c),
    log: (line) => console.log(line),
    onState: () => { },
  });

  let signedIn = false;
  try { signedIn = await engine.resume(); }
  catch (e) { console.error('Saved sign-in failed:', e.message || e); }

  if (!signedIn) {
    console.log('');
    console.log('Sign in to Telegram:');
    const phone = await ask('Phone number with country code (e.g. +1 555 000 0000): ');
    let sent;
    try { sent = await engine.sendCode(phone); }
    catch (e) { fail('Could not send the code: ' + (e.errorMessage || e.message || e)); }
    console.log(sent && sent.viaApp ? 'The login code arrived in your Telegram app.' : 'The login code was sent by SMS.');
    const code = await ask('Login code: ');
    let r;
    try { r = await engine.signIn(code); }
    catch (e) { fail('Sign-in failed: ' + (e.errorMessage || e.message || e)); }
    if (r && r.needPassword) {
      const pw = await ask('Two-step verification password: ');
      try { await engine.checkPassword(pw); }
      catch (e) { fail('Wrong password: ' + (e.errorMessage || e.message || e)); }
    }
  }
  if (rl) { try { rl.close(); } catch { } rl = null; }

  // Wait for the S3 server that starts right after sign-in / resume.
  let info = engine.s3Info();
  for (let i = 0; i < 80 && !info.running && !info.error; i++) {
    await sleep(250);
    info = engine.s3Info();
  }
  if (!info.running) {
    info = await engine.startS3();
  }
  if (!info.running) {
    fail('The S3 server could not start: ' + (info.error || 'unknown error') + ' (is port ' + info.port + ' already in use?)');
  }

  console.log('');
  console.log('TeleDrive S3 gateway is running.');
  console.log('  Endpoint   : http://127.0.0.1:' + info.port +
    (info.bind === '0.0.0.0' ? "  (all interfaces: use this machine's IP from other devices)" : '  (this machine only)'));
  console.log('  Access key : ' + info.accessKey);
  console.log('  Secret key : ' + info.secretKey);
  console.log('  Buckets    : ' + (info.buckets.length ? info.buckets.join(', ') : 'none yet (create one with CreateBucket / aws s3 mb / boto3)'));
  console.log('  Notes      : use path-style addressing; the region can be anything (e.g. us-east-1).');
  console.log('  Data dir   : ' + dataDir);
  console.log('');
  console.log('Example (rclone):');
  console.log('  rclone copy ./data :s3:my-bucket/backups --s3-provider Other --s3-endpoint http://127.0.0.1:' + info.port +
    ' --s3-access-key-id ' + info.accessKey + ' --s3-secret-access-key ' + info.secretKey +
    ' --s3-region us-east-1 --s3-force-path-style');
  console.log('');
  console.log('Press Ctrl+C to stop.');

  let stopping = false;
  const stop = async () => {
    if (stopping) return;
    stopping = true;
    console.log('');
    console.log('Stopping...');
    try { await engine.shutdown(); } catch { }
    process.exit(0);
  };
  process.on('SIGINT', stop);
  process.on('SIGTERM', stop);
  await new Promise(() => { });
}

main().catch((e) => { console.error('Fatal:', e && (e.stack || e.message) || e); process.exit(1); });
