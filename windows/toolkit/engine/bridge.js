'use strict';
/*
 * bridge.js - run Telegram operations with the app's own engine.
 *
 * This is deliberately the *same* code the installed app uses (engine/src/telegram.js),
 * so everything we upload is byte-for-byte, caption-for-caption identical to an upload
 * made by the app itself. The app will therefore treat our files as its own.
 *
 * Credentials arrive through the environment (T2D_API_ID / T2D_API_HASH / T2D_SESSION),
 * never as command-line arguments, so they cannot leak into the process list or logs.
 *
 * Commands
 *   whoami                                   show the signed-in account
 *   upload  --file <p> --remote </a/b>       upload a local file to that drive path
 *           [--no-index]                     skip registering it in the drive index
 *           [--dry-run]                      do everything except send bytes
 *   exists  --ids 1,2,3                      check whether messages still exist
 *
 * Output is one JSON object on stdout. Never prints secrets.
 */

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');

const DATA_DIR = process.env.T2D_DATA_DIR
  || path.join(os.homedir(), 'AppData', 'Roaming', 'tele2drive-public', 'dados');

/*
 * GramJS logs colourised lines through console.log, including a banner printed the moment
 * the module is imported (before any logger level can be set). Our JSON reply goes out via
 * process.stdout.write, so filtering console.log keeps stdout machine-readable. Errors are
 * deliberately kept -- they are useful and the caller parses the JSON line, not the stream.
 */
const LIBRARY_NOISE = /\[(INFO|WARN|DEBUG)\]/;
const _consoleLog = console.log.bind(console);
console.log = (...parts) => {
  if (!LIBRARY_NOISE.test(parts.join(' '))) _consoleLog(...parts);
};

const UP_PARTE = 512 * 1024;                 // matches the app's UP_PARTE
const PART_SIZE = 1900 * 1024 * 1024;        // matches the app's PART_SIZE (< 2 GB per message)
const EMOJI = '\u{1F4C1}';                   // the folder emoji the app puts in captions

function out(obj) { process.stdout.write(JSON.stringify(obj) + '\n'); }
function fail(msg, extra) { out({ ok: false, error: msg, ...(extra || {}) }); finish(1); }

/**
 * Leave promptly once the work is done.
 *
 * GramJS keeps a background update loop alive, which would hold the process open for
 * a long time after our upload has already been acknowledged. A one-shot CLI has nothing
 * to wait for, so we flush stdout and exit. The disconnect is attempted first but never
 * awaited for longer than a moment.
 */
function finish(code) {
  const done = () => process.exit(code);
  const flush = () => {
    if (process.stdout.writableLength === 0) return done();
    process.stdout.write('', () => done());
  };
  Promise.race([
    (pendingStore ? pendingStore.disconnect().catch(() => {}) : Promise.resolve()),
    new Promise((r) => setTimeout(r, 2000)),
  ]).then(flush, flush);
}

let pendingStore = null;

/**
 * Keep GramJS quiet: it logs colourised INFO/WARN lines to stdout, which would corrupt
 * the JSON reply we print there. The app relies on setLogLevel('error') for this; we pin
 * that level so a later call cannot raise it again.
 */
function quietGramJs() {
  try {
    const L = require(require.resolve('telegram/extensions/Logger')).Logger;
    if (L && L.prototype && typeof L.prototype.setLevel === 'function') {
      const setLevel = L.prototype.setLevel;
      L.prototype.setLevel = function () { return setLevel.call(this, 'error'); };
      return true;
    }
  } catch { /* fall through */ }
  return false;
}

function parseArgs(argv) {
  const a = { _: [] };
  for (let i = 0; i < argv.length; i++) {
    const t = argv[i];
    if (t.startsWith('--')) {
      const k = t.slice(2);
      if (k === 'no-index' || k === 'dry-run' || k === 'register') a[k] = true;
      else { a[k] = argv[++i]; }
    } else a._.push(t);
  }
  return a;
}

/** Normalise a drive path the same way the app's index-store does. */
function norm(p) {
  const parts = [];
  for (const seg of String(p || '/').replace(/\\/g, '/').split('/')) {
    if (!seg || seg === '.') continue;
    if (seg === '..') parts.pop(); else parts.push(seg);
  }
  return '/' + parts.join('/');
}

function loadConfig() {
  try { return JSON.parse(fs.readFileSync(path.join(DATA_DIR, 'config.json'), 'utf8')); }
  catch { return {}; }
}

async function makeStore(log) {
  const { TelegramStorage } = require('./src/telegram');
  const cfg = loadConfig();
  const apiId = process.env.T2D_API_ID;
  const apiHash = process.env.T2D_API_HASH;
  const session = process.env.T2D_SESSION;
  if (!apiId || !apiHash || !session) {
    const e = new Error('missing credentials: set T2D_API_ID / T2D_API_HASH / T2D_SESSION');
    e.code = 'NO_CREDS';
    throw e;
  }
  const store = new TelegramStorage({
    apiId, apiHash, session, log,
    cacheDir: path.join(DATA_DIR, 'cache-previas'),
  });
  // constructor set it to 'error'; anything later that raises it would corrupt our JSON
  quietGramJs();
  await store.connect();
  if (!(await store.sessaoValida())) {
    const e = new Error('the saved Telegram session is no longer valid - open Tele2Drive and log in again');
    e.code = 'SESSION_DEAD';
    throw e;
  }
  const ch = await store.ensureChannel(cfg.channel || null);
  pendingStore = store;
  return { store, cfg, channel: ch };
}

/**
 * Register the uploaded parts in the drive's index file so the file appears on Z:.
 *
 * `telegram.py` (the app) serves the mounted drive from an in-memory index it rewrites
 * periodically, so this only sticks while the app is closed -- otherwise the app would
 * overwrite the change. Callers must therefore check that the app is not running; we
 * refuse instead of silently losing the edit.
 */
function registerInIndex(remotePath, parts, size, mtime) {
  if (isAppRunning()) {
    const e = new Error(
      'Tele2Drive is running, and it owns the drive index: it would overwrite this change. '
      + 'Close the app, then run the same upload again (or upload through the app).');
    e.code = 'APP_RUNNING';
    throw e;
  }
  const { IndexStore } = require('./src/index-store');
  const idxPath = path.join(DATA_DIR, 'indice.json');
  const idx = new IndexStore(idxPath);
  if (!idx.load()) throw new Error(`could not read the drive index at ${idxPath}`);
  const p = norm(remotePath);
  idx.mkdirp(path.posix.dirname(p), true);
  const old = idx.putFile(p, { size, parts, mtime: mtime || Date.now() });
  idx.saveNow();
  return { index: idxPath, replacedParts: (old || []).length, rev: idx.rev };
}

/** Is the installed app (or its WebDAV host) currently running? */
function isAppRunning() {
  try {
    const { execFileSync } = require('child_process');
    const txt = execFileSync('tasklist', ['/FO', 'CSV', '/NH'], { windowsHide: true }).toString();
    return /Tele2Drive/i.test(txt);
  } catch {
    return false; // cannot tell: let the write happen rather than block the user
  }
}

async function cmdWhoami() {
  const { store, channel } = await makeStore(() => {});
  const me = await store.me();
  out({
    ok: true, command: 'whoami',
    account: { name: me.name, username: me.username, idPresent: !!me.id },
    channel: { title: channel.title, created: !!channel.created },
    dataDir: DATA_DIR,
  });
  finish(0);
}

async function cmdUpload(args) {
  const file = args.file;
  const remote = args.remote;
  if (!file || !remote) fail('usage: upload --file <local> --remote </drive/path>');
  if (!fs.existsSync(file) || !fs.statSync(file).isFile()) fail(`local file not found: ${file}`);
  const size = fs.statSync(file).size;
  if (!size) fail('refusing to upload an empty file (Telegram cannot store one)');
  const p = norm(remote);
  if (p === '/') fail('--remote must be a path below the root, e.g. /Uploads/file.bin');

  const cfg = loadConfig();
  if (cfg.chaveCifraEnc || cfg.chaveCifra) {
    fail('this drive has encryption turned on; uploading plain files would break it. '
      + 'Turn encryption off in Tele2Drive Options, or upload through the app.', { code: 'ENCRYPTED_DRIVE' });
  }

  const { store, channel } = await makeStore((l) => process.stderr.write(String(l) + '\n'));
  const nParts = Math.max(1, Math.ceil(size / PART_SIZE));
  const name = path.posix.basename(p);
  const multi = nParts > 1;

  if (args['dry-run']) {
    out({
      ok: true, command: 'upload', dryRun: true, localFile: file, localSize: size,
      remotePath: p, parts: nParts, partSize: PART_SIZE,
      channel: channel.title, dataDir: DATA_DIR,
    });
    finish(0);
    return;
  }

  const fd = fs.openSync(file, 'r');
  const buf = Buffer.alloc(UP_PARTE);
  const parts = [];
  const started = Date.now();
  try {
    for (let i = 0; i < nParts; i++) {
      const partSize = Math.min(PART_SIZE, size - i * PART_SIZE);
      const tgName = multi ? `${name}.parte${String(i + 1).padStart(3, '0')}` : name;
      const caption = EMOJI + ' ' + p + (multi ? ` (part ${i + 1}/${nParts})` : '');
      const envio = store.novoEnvio({ nome: tgName, tamanho: partSize });
      let sent = 0;
      while (sent < partSize) {
        const want = Math.min(UP_PARTE, partSize - sent);
        const got = fs.readSync(fd, buf, 0, want, i * PART_SIZE + sent);
        if (!got) throw new Error(`short read at offset ${i * PART_SIZE + sent}`);
        await envio.escrever(got === want ? buf.subarray(0, got) : buf.subarray(0, got));
        sent += got;
        process.stderr.write(`\r  part ${i + 1}/${nParts}: ${(sent / 1048576).toFixed(1)} MB`);
      }
      const r = await envio.concluir(caption);
      parts.push({ msgId: r.msgId, size: r.size });
      process.stderr.write(`\r  part ${i + 1}/${nParts}: done (msg ${r.msgId})            \n`);
    }
  } finally {
    fs.closeSync(fd);
  }

  const total = parts.reduce((a, x) => a + x.size, 0);
  if (total !== size) {
    out({ ok: false, error: `incomplete upload: ${total} of ${size} bytes`, parts });
    finish(1);
    return;
  }

  const result = {
    ok: true, command: 'upload', localFile: file, localSize: size, remotePath: p,
    parts, channel: channel.title,
    seconds: Math.round((Date.now() - started) / 1000),
    mbps: Number((size / 1048576 / Math.max((Date.now() - started) / 1000, 1)).toFixed(3)),
  };

  if (!args['no-index'] && !args.register) {
    result.indexHint = 'not registered: only Telegram got the file. Re-run with --register '
      + 'while Tele2Drive is closed to make it appear on the mounted drive.';
  } else if (args.register) {
    try { result.registered = registerInIndex(p, parts, size, fs.statSync(file).mtimeMs); }
    catch (e) { result.registerError = e.message; result.registered = false; result.ok = false; }
  } else {
    result.registered = false;
  }

  out(result);
  finish(0);
}

async function cmdExists(args) {
  const ids = String(args.ids || '').split(',').map((s) => Number(s.trim())).filter(Boolean);
  if (!ids.length) fail('usage: exists --ids 1,2,3');
  const { store } = await makeStore(() => {});
  const res = await store.mensagensExistem(null, ids);
  out({ ok: true, command: 'exists', ids, present: res });
  finish(0);
}

/**
 * Delete channel messages whose caption contains a pattern (maintenance / cleanup).
 * Files registered in the drive index are not touched here -- remove those through the
 * mounted drive, or the index will still point at a missing message.
 */
async function cmdPurge(args) {
  const match = String(args.match || '');
  if (!match) fail('usage: purge --match <text> [--limit N]');
  const limit = Number(args.limit || 200);
  const { store } = await makeStore(() => {});
  const found = [];
  for await (const msg of store.client.iterMessages(store.peer, { limit })) {
    if (msg && msg.message && String(msg.message).includes(match)) found.push({ id: msg.id, caption: String(msg.message).slice(0, 80) });
  }
  if (!found.length) {
    out({ ok: true, command: 'purge', match, deleted: 0, messages: [] });
    finish(0);
    return;
  }
  await store.deleteMessages(found.map((f) => f.id));
  out({ ok: true, command: 'purge', match, deleted: found.length, messages: found });
  finish(0);
}

const COMMANDS = { whoami: cmdWhoami, upload: cmdUpload, exists: cmdExists, purge: cmdPurge };

(async () => {
  quietGramJs();
  const args = parseArgs(process.argv.slice(2));
  const cmd = args._[0];
  const fn = COMMANDS[cmd];
  if (!fn) fail(`unknown command ${JSON.stringify(cmd || '')}; known: ${Object.keys(COMMANDS).join(', ')}`);
  try {
    await fn(args);
  } catch (e) {
    fail(String(e && e.message ? e.message : e), { code: (e && e.code) || 'ERROR' });
  }
})();
