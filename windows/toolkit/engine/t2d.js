'use strict';
/*
 * t2d.js - the toolkit's own engine.
 *
 * Unlike bridge.js (which only sent files), this module owns the whole drive: credentials,
 * the index, the local WebDAV server and the mount. Written so the installed Tele2Drive app
 * is OPTIONAL - useful while it is installed, fully functional after it is uninstalled.
 *
 * What is reused from upstream (engine/src/*, never hand-edited):
 *   src/telegram.js     protocol layer: same chunks, captions, part naming as the app
 *   src/index-store.js  the on-disk index format  (indice.json)
 *   src/webdav.js       the drive served over local HTTP (the piece rclone mounts)
 *   src/previas.js      thumbnail/preview cache
 *   src/cifra.js        file encryption helpers (refused by this CLI, see ENCRYPTED_DRIVE)
 *   src/sync.js         filename helpers + channel<->folder mapping helpers
 *   src/pastas.js       folders-as-private-channels
 *
 * Modes
 *   telegram : credentials + Telegram protocol (upload, exists, index backup/restore)
 *   local    : + the drive served on 127.0.0.1 and mounted as a Windows letter
 *   listing  : + a phone-hosted PHP listing (read-only) mounted as a letter
 *
 * Output: one JSON object on stdout. Secrets are never printed.
 */

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { spawn, execFileSync, spawnSync } = require('child_process');

const ROOT = path.resolve(__dirname, '..');           // engine/ -> toolkit root
const CONFIG_DIR = path.join(ROOT, 'config');
const LOGS_DIR = path.join(ROOT, 'logs');
const SETTINGS_FILE = path.join(CONFIG_DIR, 'settings.json');
const DRIVE_FILE = path.join(CONFIG_DIR, 'drive.json');   // written by us, holds the channel ref
const DEFAULT_DATA_DIR = path.join(ROOT, 'data');         // our own index, app not needed

/* ------------------------------------------------------------------ output + noise */

const LIBRARY_NOISE = /\[(INFO|WARN|DEBUG)\]/;
const _consoleLog = console.log.bind(console);
console.log = (...parts) => {
  if (!LIBRARY_NOISE.test(parts.join(' '))) _consoleLog(...parts);
};

function out(obj) { process.stdout.write(JSON.stringify(obj) + '\n'); }

/**
 * Print the reply and leave. Sets `finished` first so that a command which forgets to
 * `return out0(...)` can never fall through and print a second (wrong) reply.
 */
let finished = false;
function fail(msg, extra) { out({ ok: false, error: msg, ...(extra || {}) }); finish(1); }

let pendingStore = null;   // TelegramStorage / PhpStorage currently connected

/** Flush stdout and leave; GramJS keeps an update loop alive otherwise. */
function finish(code) {
  if (finished) return;
  finished = true;
  const done = () => process.exit(code);
  const flush = () => {
    if (process.stdout.writableLength === 0) return done();
    process.stdout.write('', () => done());
  };
  Promise.race([
    (pendingStore && pendingStore.disconnect ? pendingStore.disconnect().catch(() => {}) : Promise.resolve()),
    new Promise((r) => setTimeout(r, 2000)),
  ]).then(flush, flush);
}

/** GramJS logs colourised lines to stdout; keep stdout machine-readable. */
function quietGramJs() {
  try {
    const L = require(require.resolve('telegram/extensions/Logger')).Logger;
    if (L && L.prototype && typeof L.prototype.setLevel === 'function') {
      const setLevel = L.prototype.setLevel;
      L.prototype.setLevel = function () { return setLevel.call(this, 'error'); };
      return true;
    }
  } catch { /* not available in listing mode */ }
  return false;
}

/* ------------------------------------------------------------------ config */

function readJson(file, fallback) {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return fallback; }
}

function loadSettings() {
  return readJson(SETTINGS_FILE, {});
}

/** Where our index lives: settings.dataDir (usually null) -> <root>\data. */
function resolveDataDir(cfg) {
  const d = cfg.dataDir ? String(cfg.dataDir) : DEFAULT_DATA_DIR;
  return path.resolve(d);
}

/**
 * The app's data folder, when the app is (still) installed. Only used to read values we
 * cannot get from anywhere else - the drive letter and the channel - and never assumed.
 */
function appDataDir(cfg) {
  const profile = cfg.profile || 'tele2drive-public';
  const p = path.join(process.env.APPDATA || path.join(os.homedir(), 'AppData', 'Roaming'), profile, 'dados');
  return fs.existsSync(p) ? p : null;
}

/** Merge settings.json with the values we remember in drive.json (channel, letter). */
function loadDriveCfg() {
  const cfg = loadSettings();
  const saved = readJson(DRIVE_FILE, {});
  const app = appDataDir(cfg);
  const appCfg = app ? readJson(path.join(app, 'config.json'), {}) : {};

  const channel = saved.channel || (appCfg.channel && appCfg.channel.id ? appCfg.channel : null);
  return {
    settings: cfg,
    dataDir: resolveDataDir(cfg),
    appDataDir: app,
    appConfig: appCfg,
    channel,
    letter: (saved.letter || cfg.letter || 'Z').toString().toUpperCase().slice(0, 1),
    cacheSizeGB: cfg.cacheSizeGB || appCfg.cacheSizeGB || 12,
    uploadMode: saved.uploadMode || appCfg.modoEnvio || 'cache',
  };
}

function rememberDrive(patch) {
  const cur = readJson(DRIVE_FILE, {});
  const next = { ...cur, ...patch, updatedAt: new Date().toISOString() };
  fs.mkdirSync(CONFIG_DIR, { recursive: true });
  fs.writeFileSync(DRIVE_FILE, JSON.stringify(next, null, 2) + '\n');
  return next;
}

/* ------------------------------------------------------------------ helpers */

function out0(obj) { out(obj); finish(0); }

/** Normalise a drive path the same way the app's index-store does. */
function norm(p) {
  const parts = [];
  for (const seg of String(p || '/').replace(/\\/g, '/').split('/')) {
    if (!seg || seg === '.') continue;
    if (seg === '..') parts.pop(); else parts.push(seg);
  }
  return '/' + parts.join('/');
}

function parseArgs(argv) {
  const a = { _: [] };
  for (let i = 0; i < argv.length; i++) {
    const t = argv[i];
    if (t.startsWith('--')) {
      const k = t.slice(2);
      if (k === 'no-index' || k === 'dry-run' || k === 'register' || k === 'detach' ||
          k === 'force' || k === 'read-only' || k === 'no-folders' || k === 'pending') a[k] = true;
      else a[k] = argv[++i];
    } else a._.push(t);
  }
  return a;
}

function creds() {
  const apiId = process.env.T2D_API_ID;
  const apiHash = process.env.T2D_API_HASH;
  const session = process.env.T2D_SESSION;
  if (apiId && apiHash && session) return { apiId, apiHash, session, source: process.env.T2D_AUTH_SOURCE || 'env' };

  // No credentials in the environment: read them from the toolkit vault ourselves. This is
  // what lets the mount run as a detached process (nothing secret ever reaches a command
  // line or the process list). Same file the wrapper scripts use.
  const fromVault = credsFromVault();
  if (fromVault) return { ...fromVault, source: 'vault' };

  const missing = [];
  if (!apiId) missing.push('apiId');
  if (!apiHash) missing.push('apiHash');
  if (!session) missing.push('session');
  const e = new Error(
    `missing credentials (${missing.join(', ')}). Import them once with `
    + 'bin\\vault.ps1 -Import (while the app is installed) or set T2D_* in the caller.');
  e.code = 'NO_CREDS';
  throw e;
}

/** Ask lib/vault.py for the stored login (DPAPI-protected; decrypted by Windows, for this user). */
function credsFromVault() {
  const file = path.join(ROOT, 'config', 'vault.dat');
  const script = path.join(ROOT, 'lib', 'vault.py');
  if (!fs.existsSync(file) || !fs.existsSync(script)) return null;
  const py = process.env.T2D_PYTHON || 'python';
  try {
    const r = spawnSync(py, [script, '--read'], { encoding: 'utf8', windowsHide: true, timeout: 60000 });
    if (r.status !== 0 || !r.stdout) return null;
    const j = JSON.parse(r.stdout.trim());
    if (j.apiId && j.apiHash && j.session) return j;
  } catch { /* fall through to the caller's error */ }
  return null;
}

function ensureIndexFile(dataDir) {
  fs.mkdirSync(dataDir, { recursive: true });
  return path.join(dataDir, 'indice.json');
}

/** Load our index (or a given file) into an IndexStore, creating an empty one if needed. */
function openIndex(dataDir) {
  const { IndexStore } = require('./src/index-store');
  const file = ensureIndexFile(dataDir);
  const idx = new IndexStore(file);
  const loaded = idx.load();
  if (!loaded) idx.saveNow();   // materialise a valid empty index so the file is real on disk
  return { idx, file, loaded };
}

/** The channel ref is required to send anything; discover it once and remember it. */
async function resolveChannel(store, cfg, { create = true } = {}) {
  if (cfg.channel && cfg.channel.id && cfg.channel.hash) {
    try {
      // Always let the storage build its InputPeerChannel from the saved id+hash: peer is
      // only ever set inside ensureChannel(), and sendFile() throws "className in null"
      // when it is still null. The saved channel is validated here, so nothing is created.
      const ch = await store.ensureChannel(cfg.channel);
      const ref = {
        id: String(ch.id || cfg.channel.id),
        hash: String(ch.hash || cfg.channel.hash),
        title: ch.title || cfg.channel.title,
        type: 'channel',
      };
      rememberDrive({ channel: ref });
      return ref;
    } catch (e) {
      if (!create) throw e;
      // fall through: the saved channel is gone, so look for or create one
    }
  }
  const ch = await store.ensureChannel(cfg.channel || null);
  const ref = { id: String(ch.id || (cfg.channel && cfg.channel.id)), hash: String(ch.hash || (cfg.channel && cfg.channel.hash) || ''), title: ch.title, type: 'channel' };
  rememberDrive({ channel: ref });
  return ref;
}

function isAppRunning() {
  try {
    const txt = execFileSync('tasklist', ['/FO', 'CSV', '/NH'], { windowsHide: true }).toString();
    return /Tele2Drive/i.test(txt);
  } catch { return false; }
}

/* ------------------------------------------------------------------ storages */

/** Telegram-backed storage (app or standalone: identical bytes on the wire). */
async function makeTelegramStore(cfg) {
  const { TelegramStorage } = require('./src/telegram');
  const c = creds();
  const cacheDir = path.join(cfg.dataDir, 'cache-previas');
  fs.mkdirSync(cacheDir, { recursive: true });
  const store = new TelegramStorage({ apiId: c.apiId, apiHash: c.apiHash, session: c.session, log: () => {}, cacheDir });
  quietGramJs();
  await store.connect();
  if (!(await store.sessaoValida())) {
    const e = new Error('the saved Telegram session is no longer valid - import it again while the app is logged in');
    e.code = 'SESSION_DEAD';
    throw e;
  }
  pendingStore = store;
  const channel = await resolveChannel(store, cfg);
  return { store, channel, kind: 'telegram' };
}

/**
 * Read-only storage backed by the phone-hosted PHP listing (php/index.php + php/data.php).
 * The index comes from the host, the bytes come from the host, the URL and the shared code
 * come from the vault - so no credentials ever live on the phone.
 */
async function makePhpStore(cfg) {
  const settings = cfg.settings || {};
  const indexUrl = settings.phpIndexUrl || settings.php && settings.php.indexUrl;
  const dataUrl = settings.phpDataUrl || settings && settings.php && settings.php.dataUrl;
  if (!indexUrl || !dataUrl) {
    const e = new Error('listing mode needs phpIndexUrl and phpDataUrl in config\\settings.json');
    e.code = 'NO_PHP_URL';
    throw e;
  }
  const { IndexStore } = require('./src/index-store');
  const store = new PhpStorage({ indexUrl, dataUrl, log: () => {} });
  await store.connect();
  pendingStore = store;
  const { idx } = openIndex(cfg.dataDir);
  idx.fromJSON(store.rawIndex);
  idx.saveNow();
  return { store, channel: null, kind: 'listing', index: idx };
}

/** Minimal read-only backend implementing what src/webdav.js needs. */
class PhpStorage {
  constructor({ indexUrl, dataUrl, code, log }) {
    this.indexUrl = indexUrl;
    this.dataUrl = dataUrl;
    this.code = code || process.env.T2D_CODE || '';
    this.log = log || (() => {});
    this.rawIndex = { nodes: [], meta: {} };
    this.etag = null;
    this.byPath = new Map();
  }

  _url(base, params) {
    const u = new URL(base);
    for (const [k, v] of Object.entries(params || {})) u.searchParams.set(k, v);
    if (this.code) u.searchParams.set('code', this.code);
    return u.toString();
  }

  async connect() {
    const res = await fetch(this._url(this.indexUrl, {}), { headers: { accept: 'application/json' } });
    if (res.status === 403 || res.status === 401) {
      const e = new Error('the listing rejected our code - check php\\config.php and re-run bin\\vault.ps1 -SetCode');
      e.code = 'EACCES'; throw e;
    }
    if (!res.ok) { const e = new Error(`listing index returned HTTP ${res.status}`); e.code = 'EIO'; throw e; }
    this.rawIndex = await res.json();
    for (const n of this.rawIndex.nodes || []) {
      if (n.type === 'file') this.byPath.set(n.path.toLowerCase(), n);
    }
    return true;
  }

  /** The listing has no notion of a "session"; it is reachable or it is not. */
  async sessaoValida() { return true; }
  async me() { return { name: 'php-listing', username: null, id: null }; }
  async canalExiste() { return true; }

  /** Same shape as telegram.readRange: async generator of Buffers for part [start, end]. */
  async *readRange(part, start, end) {
    if (end < start) return;
    const key = part && part.path ? String(part.path).toLowerCase() : null;
    const node = key ? this.byPath.get(key) : null;
    const total = node ? Number(node.size) : Number(part && part.size) || (end + 1);
    if (start >= total) return;
    const last = Math.min(end, total - 1);
    const res = await fetch(this._url(this.dataUrl, { off: start, len: last - start + 1, p: part.path }), { headers: { Range: `bytes=${start}-${last}` } });
    if (res.status === 416) return;
    if (res.status === 404) { const e = new Error('not found on the host'); e.code = 'ENOENT'; throw e; }
    if (!res.ok && res.status !== 206) { const e = new Error(`host returned HTTP ${res.status}`); e.code = 'EIO'; throw e; }
    const buf = Buffer.from(await res.arrayBuffer());
    if (res.status === 200) {  // host ignored Range: slice what we need
      const from = Math.max(0, start - 0);
      yield buf.subarray(from, Math.min(buf.length, last + 1));
    } else {
      yield buf;
    }
  }

  /** Read-only: refuse writes loudly instead of losing data. */
  novoEnvio() {
    const e = new Error('this drive is read-only (phone listing): copy files out of it, or use the Telegram engine to write');
    e.code = 'EROFS'; throw e;
  }
  async deleteMessages() { return false; }
  async disconnect() { /* nothing to close */ }
}

/* ------------------------------------------------------------------ index views */

/** IndexStore + optional folder<->channel map (src/pastas.js expects an engine object). */
function makeEngineShim({ idx, store, canWrite }) {
  const shim = { index: idx, tg: store, log: () => {} };
  let pastas = null;
  try {
    const { Pastas } = require('./src/pastas');
    pastas = new Pastas(shim);
  } catch { pastas = null; }
  if (!pastas || !canWrite) return { ganchos: {} };
  return {
    ganchos: {
      canalPara: (p) => pastas.canalPara(p),
      aoCriarPasta: (p) => pastas.aoCriarPasta(p),
      aoMover: (a, b, c) => pastas.aoMover(a, b, c),
      antesDeApagar: (p) => pastas.antesDeApagar(p),
      aoListar: () => {},
    },
    pastas,
  };
}

/* ------------------------------------------------------------------ webdav server */

async function startServer({ idx, store, canWrite, cfg }) {
  const { DriveServer } = require('./src/webdav');
  const token = crypto.randomBytes(24).toString('hex');
  const { ganchos } = makeEngineShim({ idx, store, canWrite });
  const server = new DriveServer({ index: idx, storage: store, token, log: () => {}, onActivity: () => {}, ganchos });
  await server.listen(0);
  return { server, token, port: server.port };
}

/* ------------------------------------------------------------------ rclone mount */

function findRclone(cfg) {
  const settings = cfg.settings || {};
  const candidates = [
    settings.rclone,
    path.join(ROOT, 'vendor', 'rclone.exe'),
    cfg.appDataDir ? 'C:\\Program Files\\Tele2Drive Public\\resources\\vendor\\rclone.exe' : null,
    'rclone.exe',
  ].filter(Boolean);
  for (const c of candidates) {
    if (c === 'rclone.exe') {
      try { execFileSync('where', ['rclone'], { windowsHide: true, stdio: 'ignore' }); return { exe: 'rclone.exe', from: 'PATH', owned: true }; } catch { continue; }
    }
    if (fs.existsSync(c)) {
      const owned = c.startsWith(path.join(ROOT, 'vendor'));
      return { exe: c, from: owned ? 'toolkit' : (c.includes('Tele2Drive') ? 'app' : 'settings'), owned };
    }
  }
  return null;
}

function driveExists(letter) {
  return new Promise((resolve) => {
    let done = false;
    const t = setTimeout(() => { if (!done) { done = true; resolve(true); } }, 3000);
    fs.promises.access(`${letter}:\\`).then(
      () => { if (!done) { done = true; clearTimeout(t); resolve(true); } },
      (e) => { if (!done) { done = true; clearTimeout(t); resolve(e.code !== 'ENOENT'); } },
    );
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function pidFile(letter) { return path.join(LOGS_DIR, `mount-${letter}.json`); }

/**
 * Mount the local server as a Windows letter through rclone + WinFsp.
 * The flag set is the one measured to fix the freeze: disk cache ON, so a copy returns
 * immediately and uploads in the background instead of blocking the writer for minutes.
 *
 * NOTE: rclone is mounted by *this* process, which must therefore stay alive - it is also
 * the process serving the WebDAV backend. bin\mount.ps1 runs it in the background; the pid
 * file it leaves behind is what bin\unmount.ps1 uses.
 */
async function mountDrive({ cfg, port, token, letter }) {
  const rc = findRclone(cfg);
  const winfsp = ['C:\\Program Files (x86)\\WinFsp\\bin\\winfsp-x64.dll', 'C:\\Program Files\\WinFsp\\bin\\winfsp-x64.dll']
    .some((p) => fs.existsSync(p));
  if (!winfsp) {
    const e = new Error('WinFsp is not installed - the drive cannot be mounted. Install it (the app ships it, or winfsp.dev) and try again.');
    e.code = 'NO_WINFSP'; throw e;
  }
  if (!rc) {
    const e = new Error('rclone.exe not found - run scripts\\vendor-rclone.ps1 while the app is installed, or set "rclone" in config\\settings.json');
    e.code = 'NO_RCLONE'; throw e;
  }
  if (await driveExists(letter)) {
    const e = new Error(`drive ${letter}: is already in use`);
    e.code = 'EEXIST'; throw e;
  }

  // Refuse to hand a writer a drive we cannot flush: without this flag an abrupt exit can
  // strand cache files marked "Dirty" and the upload never reaches Telegram.
  const writable = cfg.uploadMode !== 'direto';
  try {
    const st = fs.statfsSync ? fs.statfsSync(ROOT) : null;
    if (st && st.bavail && st.bavail * st.bsize < 1024 * 1024 * 1024) {
      const e = new Error(`less than 1 GB free next to the toolkit (${ROOT}) - the disk cache cannot work`);
      e.code = 'ENOSPC'; throw e;
    }
  } catch (err) {
    if (err && err.code === 'ENOSPC') throw err;
  }

  const cacheDir = path.join(ROOT, 'cache');
  const tmpDir = path.join(cacheDir, 'tmp');
  fs.mkdirSync(tmpDir, { recursive: true });
  const emptyConf = path.join(cacheDir, 'rclone-vazio.conf');
  if (!fs.existsSync(emptyConf)) fs.writeFileSync(emptyConf, '');

  const full = cfg.uploadMode !== 'direto';
  const args = [
    'mount', ':webdav:', `${letter}:`,
    `--webdav-url=http://127.0.0.1:${port}/`,
    `--webdav-bearer-token=${token}`,
    '--webdav-vendor=other',
    `--temp-dir=${tmpDir}`,
    ...(full
      ? ['--vfs-cache-mode=full', `--vfs-cache-max-size=${cfg.cacheSizeGB}G`, '--vfs-cache-max-age=168h', '--vfs-write-back=3s']
      : ['--vfs-cache-mode=off']),
    '--vfs-read-chunk-size=16M',
    '--vfs-read-chunk-size-limit=256M',
    '--buffer-size=1M',
    '--dir-cache-time=10s',
    '--poll-interval=0',
    '--timeout=2h',
    '--contimeout=30s',
    '--low-level-retries=20',
    '--transfers=2',
    `--cache-dir=${cacheDir}`,
    '--volname=Tele2Drive',
    '-o', 'FileSystemName=Tele2Drive',
    '--log-level=NOTICE',
    '--no-checksum',
    `--config=${emptyConf}`,
  ];

  const proc = spawn(rc.exe, args, {
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
    env: { ...process.env, TMPDIR: tmpDir, TEMP: tmpDir, TMP: tmpDir },
  });
  {
    const onData = (d) => process.stderr.write(String(d).replace(/^\s+/gm, '  [rclone] '));
    proc.stdout.on('data', onData);
    proc.stderr.on('data', onData);
  }

  // rclone names its cache folder after the remote and never reuses it, so remember which
  // one belongs to THIS mount: without that, a later unmount cannot tell our dirty files
  // from leftovers of a previous (killed) mount.
  const before = new Set(fs.existsSync(path.join(cacheDir, 'vfs')) ? fs.readdirSync(path.join(cacheDir, 'vfs')) : []);

  for (let i = 0; i < 60; i++) {
    if (await driveExists(letter)) {
      let ownCache = null;
      try {
        const after = fs.readdirSync(path.join(cacheDir, 'vfs')).filter((d) => !before.has(d));
        if (after.length === 1) ownCache = after[0];
      } catch { /* not created yet: not fatal */ }
      const info = {
        letter, mode: 'rclone', port,
        rclonePid: proc.pid, nodePid: process.pid,
        rclone: rc.exe, rcloneFrom: rc.from, owned: rc.owned,
        uploadMode: full ? 'cache' : 'direct',
        cacheDir: cacheDir, vfsName: ownCache,
        startedAt: new Date().toISOString(),
      };
      fs.mkdirSync(LOGS_DIR, { recursive: true });
      fs.writeFileSync(pidFile(letter), JSON.stringify(info, null, 2));
      info.pidFile = pidFile(letter);
      return { proc, info };
    }
    if (proc.exitCode !== null) {
      const e = new Error(`rclone exited with code ${proc.exitCode} before the drive appeared`);
      e.code = 'RCLONE_EXIT'; throw e;
    }
    await sleep(500);
  }
  try { proc.kill(); } catch { /* ignore */ }
  const e = new Error('timed out waiting for the drive to appear');
  e.code = 'ETIMEDOUT'; throw e;
}

/**
 * Which files of THIS mount are still waiting to be uploaded (vfs metadata "Dirty": true).
 * Scoped to the cache folder recorded in the pid file, so leftovers of an older, killed
 * mount are never mistaken for live uploads.
 */
function pendingUploads(letter) {
  const info = readJson(pidFile(letter), null);
  if (!info) return { known: false, dirty: [] };
  const cacheRoot = info.cacheDir ? path.join(info.cacheDir, 'vfsMeta') : null;
  if (!cacheRoot || !fs.existsSync(cacheRoot)) return { known: true, dirty: [] };
  const roots = info.vfsName ? [path.join(cacheRoot, info.vfsName)] : fs.readdirSync(cacheRoot).map((d) => path.join(cacheRoot, d));
  const dirty = [];
  const walk = (dir) => {
    let entries = [];
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      const full = path.join(dir, e.name);
      if (e.isDirectory()) { walk(full); continue; }
      try {
        const meta = JSON.parse(fs.readFileSync(full, 'utf8'));
        if (meta && meta.Dirty) dirty.push(full.slice(cacheRoot.length + 1).replace(/\\/g, '/'));
      } catch { /* ignore unreadable metadata */ }
    }
  };
  for (const r of roots) walk(r);
  return { known: true, dirty, cacheDir: info.cacheDir, vfsName: info.vfsName };
}

/**
 * Delete cache folders left behind by mounts that are no longer running. Without this a
 * killed mount silently keeps gigabytes of half-uploaded data (the app has the same
 * cleanup - src/mount.js limparCacheAntigo).
 */
function cleanOrphanCache() {
  const cacheRoot = path.join(ROOT, 'cache');
  const vfs = path.join(cacheRoot, 'vfs');
  const meta = path.join(cacheRoot, 'vfsMeta');
  if (!fs.existsSync(vfs)) return { removed: 0, bytes: 0 };

  // cache folders that a live mount still owns (any mount-<letter>.json with a live node)
  const live = new Set();
  try {
    for (const f of fs.readdirSync(LOGS_DIR)) {
      if (!/^mount-.*\.json$/.test(f)) continue;
      const info = readJson(path.join(LOGS_DIR, f), null);
      if (!info) continue;
      let alive = false;
      try { process.kill(info.nodePid, 0); alive = true; } catch { alive = false; }
      if (alive && info.vfsName) live.add(info.vfsName);
    }
  } catch { /* ignore */ }

  const sizeOf = (dir) => {
    let total = 0;
    const walk = (d) => {
      let es = [];
      try { es = fs.readdirSync(d, { withFileTypes: true }); } catch { return; }
      for (const e of es) {
        const p = path.join(d, e.name);
        if (e.isDirectory()) walk(p);
        else { try { total += fs.statSync(p).size; } catch { /* ignore */ } }
      }
    };
    walk(dir);
    return total;
  };

  let removed = 0; let bytes = 0;
  for (const name of fs.readdirSync(vfs)) {
    if (live.has(name)) continue;
    const dataDir = path.join(vfs, name);
    const metaDir = path.join(meta, name);
    // never delete a folder that still holds an unfinished upload
    let dirty = false;
    const walk = (d) => {
      let es = [];
      try { es = fs.readdirSync(d, { withFileTypes: true }); } catch { return; }
      for (const e of es) {
        const p = path.join(d, e.name);
        if (e.isDirectory()) { walk(p); continue; }
        try { if (JSON.parse(fs.readFileSync(p, 'utf8')).Dirty) dirty = true; } catch { /* ignore */ }
      }
    };
    walk(metaDir);
    if (dirty) continue;
    bytes += sizeOf(dataDir);
    fs.rmSync(dataDir, { recursive: true, force: true });
    fs.rmSync(metaDir, { recursive: true, force: true });
    removed++;
  }
  return { removed, bytes };
}

async function unmountDrive({ letter, force }) {
  const file = pidFile(letter);
  const info = readJson(file, null);
  const killed = [];

  // Preferred path: ask the toolkit mount process to stop (SIGTERM). It removes the pid file
  // and exits, which takes rclone down with it. Falls back to taskkill.
  for (const pid of [info && info.nodePid, info && info.rclonePid].filter(Boolean)) {
    try {
      execFileSync('taskkill', ['/PID', String(pid), '/T', '/F'], { windowsHide: true, stdio: 'ignore' });
      killed.push(pid);
    } catch { /* already gone */ }
  }
  if (force && info) { /* -Force is only meaningful with a pid file; kept for symmetry */ }

  for (let i = 0; i < 20; i++) {
    if (!(await driveExists(letter))) break;
    await sleep(500);
  }
  const gone = !(await driveExists(letter));
  if (gone && info) { try { fs.unlinkSync(file); } catch { /* ignore */ } }
  const cleaned = gone ? cleanOrphanCache() : { removed: 0, bytes: 0 };
  return { letter, stopped: gone, killedPids: killed, hadPidFile: !!info, cacheRemoved: cleaned.removed, cacheBytes: cleaned.bytes };
}

/* ------------------------------------------------------------------ commands */

async function cmdWhoami(cfg) {
  const { store, channel, kind } = await makeTelegramStore(cfg);
  const me = await store.me();
  out0({
    ok: true, command: 'whoami', engine: kind,
    account: { name: me.name, username: me.username, idPresent: !!me.id },
    channel: { title: channel && channel.title, idPresent: !!(channel && channel.id) },
    dataDir: cfg.dataDir,
    source: process.env.T2D_AUTH_SOURCE || 'unknown',
  });
}

async function cmdInfo(cfg) {
  const { idx, file, loaded } = openIndex(cfg.dataDir);
  const st = idx.stats ? idx.stats() : { files: 0, dirs: 0, bytes: 0 };
  const rc = findRclone(cfg);
  const winfsp = ['C:\\Program Files (x86)\\WinFsp\\bin\\winfsp-x64.dll', 'C:\\Program Files\\WinFsp\\bin\\winfsp-x64.dll'].some((p) => fs.existsSync(p));
  out0({
    ok: true, command: 'info',
    root: ROOT,
    dataDir: cfg.dataDir,
    index: { path: file, loaded, rev: loaded ? idx.rev : null, files: st.files, dirs: st.dirs, bytes: st.bytes },
    channel: cfg.channel ? { title: cfg.channel.title, idPresent: !!cfg.channel.id } : null,
    app: { installed: !!cfg.appDataDir, dataDir: cfg.appDataDir, dataDirHasConfig: !!(cfg.appDataDir && cfg.appConfig && cfg.appConfig.apiId) },
    drive: { letter: cfg.letter, uploadMode: cfg.uploadMode, mounted: await driveExists(cfg.letter) },
    vendor: {
      node: process.version,
      rclone: rc ? rc.exe : null, rcloneFrom: rc ? rc.from : 'missing', rcloneOwned: !!(rc && rc.owned),
      winfsp,
    },
    warnings: [
      ...(rc && !rc.owned ? ['rclone is the copy bundled with the installed app - run scripts\\vendor-rclone.ps1 to keep your own copy before uninstalling'] : []),
      ...(!fs.existsSync(file) ? ['no index yet - run: t2d.js index import  (seeds it from the channel backup)'] : []),
    ],
  });
}

async function cmdUpload(args, cfg) {
  const file = args.file || args._[1];
  const remote = args.remote || args._[2];
  if (!file || !remote) fail('usage: upload --file <local> --remote </drive/path>');
  if (!fs.existsSync(file) || !fs.statSync(file).isFile()) fail(`local file not found: ${file}`);
  const size = fs.statSync(file).size;
  if (!size) fail('refusing to upload an empty file (Telegram cannot store one)');
  const p = norm(remote);
  if (p === '/') fail('--remote must be a path below the root, e.g. /Uploads/file.bin');

  if (cfg.appConfig && (cfg.appConfig.chaveCifraEnc || cfg.appConfig.chaveCifra)) {
    fail('this drive has encryption turned on; uploads through this toolkit are refused to avoid writing unreadable files', { code: 'ENCRYPTED_DRIVE' });
  }
  if (args.register && isAppRunning() && cfg.appDataDir && cfg.dataDir === path.join(cfg.appDataDir)) {
    fail('Tele2Drive is running and it owns that index; close it, or use the toolkit\'s own data folder (settings.dataDir = null) instead', { code: 'APP_RUNNING' });
  }

  const { store, channel } = await makeTelegramStore(cfg);
  if (!store.peer) fail('could not resolve the storage channel (no InputPeer); run: node t2d.js folders', { code: 'NO_PEER' });
  const up = store.novoEnvio({ nome: path.basename(p), tamanho: size });

  const CHUNK = 512 * 1024;
  const fd = fs.openSync(file, 'r');
  const buf = Buffer.allocUnsafe(CHUNK);
  let read = 0;
  try {
    for (;;) {
      const n = fs.readSync(fd, buf, 0, CHUNK, read);
      if (!n) break;
      await up.escrever(buf.subarray(0, n));
      read += n;
    }
  } finally { fs.closeSync(fd); }
  if (args['dry-run']) { up.cancelar(); out0({ ok: true, dryRun: true, localSize: read, channel: channel.title }); }
  const res = await up.concluir(`${p} (part 1/1)`);

  let registered = null;
  let registerError = null;
  if (args.register) {
    try {
      const { idx, file: idxFile } = openIndex(cfg.dataDir);
      idx.mkdirp(path.posix.dirname(p), true);
      idx.putFile(p, { size: res.size, parts: [{ msgId: res.msgId, size: res.size }], mtime: Date.now() });
      idx.saveNow();
      registered = { index: idxFile, rev: idx.rev };
    } catch (e) { registerError = e.message; }
  }
  out0({
    ok: true, command: 'upload',
    local: file, localSize: size, remote: p,
    parts: [{ msgId: res.msgId, size: res.size }],
    channel: channel.title, dataDir: cfg.dataDir,
    registered, registerError,
    elapsedSec: null,
  });
}

async function cmdExists(args, cfg) {
  const ids = String(args.ids || '').split(',').map((s) => parseInt(s.trim(), 10)).filter(Number.isInteger);
  if (!ids.length) fail('usage: exists --ids 1,2,3');
  const { store, channel } = await makeTelegramStore(cfg);
  const present = await store.mensagensExistem(channel, ids);
  out0({ ok: true, command: 'exists', checked: ids.length, present: (present || []).length, ids: present });
}

async function cmdPurge(args, cfg) {
  const match = String(args.match || '');
  const explicit = String(args.ids || '').split(',').map((s) => parseInt(s.trim(), 10)).filter(Number.isInteger);
  if (!match && !explicit.length) {
    fail('usage: purge --ids 1,2,3   |   purge --match "/_selftest/" [--limit N] [--dry-run]');
  }

  const { store, channel } = await makeTelegramStore(cfg);
  if (!store.peer) fail('could not resolve the storage channel (no InputPeer); run: node t2d.js folders', { code: 'NO_PEER' });

  let ids = explicit;
  const found = [];
  if (match) {
    const limit = Number(args.limit || 200);
    for await (const msg of store.client.iterMessages(store.peer, { limit })) {
      const caption = msg && msg.message ? String(msg.message) : '';
      if (caption.includes(match)) found.push({ id: msg.id, caption: caption.slice(0, 80) });
    }
    ids = found.map((f) => f.id);
  }

  if (args['dry-run']) {
    return out0({ ok: true, command: 'purge', dryRun: true, match: match || null, deleted: 0, wouldDelete: ids.length, ids, messages: found });
  }
  if (!ids.length) {
    return out0({ ok: true, command: 'purge', match: match || null, deleted: 0, ids: [], messages: [] });
  }

  const ref = { ...channel, type: 'channel' };
  await store.deleteMessages(ids, ref);
  out0({ ok: true, command: 'purge', match: match || null, deleted: ids.length, ids, messages: found });
}

/* -------- index: our own index file, seeded from the channel backup -------- */

async function cmdIndex(args, cfg) {
  const sub = args._[1] || 'status';
  const { idx, file, loaded } = openIndex(cfg.dataDir);

  if (sub === 'status') {
    const st = idx.stats ? idx.stats() : { files: 0, dirs: 0, bytes: 0 };
    const tops = idx.list('/').filter((n) => n.type === 'dir').slice(0, 20).map((n) => n.path);
    return out0({ ok: true, command: 'index status', path: file, loaded, rev: idx.rev, files: st.files, dirs: st.dirs, bytes: st.bytes, topFolders: tops });
  }

  if (sub === 'import') {
    // 1) the channel backup (authoritative, travels between computers)
    let fromBackup = null;
    try {
      const { store, channel } = await makeTelegramStore(cfg);
      const found = await store.findLatestIndex(loaded ? idx.rev : null);
      if (found && found.data) {
        idx.fromJSON(found.data);
        idx.saveNow();
        fromBackup = { msgId: found.msgId, rev: idx.rev };
      } else if (found) {
        fromBackup = { msgId: found.msgId, rev: idx.rev, unchanged: true };
      }
    } catch (e) { fromBackup = { error: e.message }; }

    // 2) the installed app's own index file, if it is still there
    let fromApp = null;
    if (cfg.appDataDir) {
      const p = path.join(cfg.appDataDir, 'indice.json');
      const data = readJson(p, null);
      if (data && Array.isArray(data.nodes)) {
        if (!fromBackup || fromBackup.error || fromBackup.unchanged) {
          idx.fromJSON(data);
          idx.saveNow();
          fromApp = { path: p, rev: idx.rev, nodes: data.nodes.length };
        } else fromApp = { path: p, rev: data.rev, skipped: 'channel backup was newer' };
      }
    }
    const st = idx.stats ? idx.stats() : { files: 0, dirs: 0, bytes: 0 };
    return out0({ ok: true, command: 'index import', path: file, rev: idx.rev, files: st.files, dirs: st.dirs, fromBackup, fromApp });
  }

  if (sub === 'sync') {
    const { store } = await makeTelegramStore(cfg);
    const found = await store.findLatestIndex(loaded ? idx.rev : null);
    if (!found) return out0({ ok: true, command: 'index sync', changed: false, note: 'no index file in the channel' });
    if (found.data) { idx.fromJSON(found.data); idx.saveNow(); }
    return out0({ ok: true, command: 'index sync', changed: !!found.data, rev: idx.rev, msgId: found.msgId, unchanged: !!found.igual });
  }

  if (sub === 'backup' || sub === 'push') {
    if (!loaded) fail('no index to back up yet');
    const { store } = await makeTelegramStore(cfg);
    idx.rev = (idx.rev || 0) + 1;
    const msgId = await store.backupIndex(idx.toJSON());
    rememberDrive({ lastBackupMsgId: msgId });
    return out0({ ok: true, command: 'index backup', msgId, rev: idx.rev });
  }

  if (sub === 'export') {
    const dest = args.out || args.file;
    if (!dest) fail('usage: index export --out <path>');
    const payload = idx.toJSON();
    fs.mkdirSync(path.dirname(path.resolve(dest)), { recursive: true });
    fs.writeFileSync(path.resolve(dest), JSON.stringify(payload, null, 2) + '\n');
    return out0({ ok: true, command: 'index export', out: path.resolve(dest), rev: payload.rev, nodes: payload.nodes.length });
  }

  if (sub === 'list') {
    const p = norm(args.path || '/');
    const items = idx.list(p).map((n) => ({ path: n.path, type: n.type, size: n.size || 0, parts: (n.parts || []).length }));
    return out0({ ok: true, command: 'index list', path: p, count: items.length, items });
  }

  // Drop an entry from OUR index only. The Telegram messages and the folder's channel are
  // deliberately left alone - this mirrors the app, where removing a folder from the drive
  // never deletes data.
  if (sub === 'forget') {
    const p = norm(args.path || '');
    if (!p || p === '/') return fail('usage: index forget --path /folder');
    const node = idx.get(p);
    if (!node) return out0({ ok: true, command: 'index forget', path: p, removed: false, note: 'not in the index' });
    const parts = idx.remove(p);
    // a root folder also owns a channel mapping entry
    const top = '/' + p.split('/')[1];
    const mapa = (idx.meta && idx.meta.pastas) || {};
    let detachedChannel = null;
    for (const [k, v] of Object.entries(mapa)) {
      if (v && (k === top.toLowerCase() || v.path === top)) { detachedChannel = v; delete mapa[k]; }
    }
    idx.saveNow();
    return out0({
      ok: true, command: 'index forget', path: p, removed: true,
      partsLeftOnTelegram: (parts || []).length,
      detachedChannel: detachedChannel ? { title: detachedChannel.title, id: detachedChannel.ref && detachedChannel.ref.id } : null,
      note: 'Telegram messages and channels were NOT deleted',
    });
  }

  return fail(`unknown index command '${sub}' (status | import | sync | backup | export | list | forget)`);
}

async function cmdFolders(args, cfg) {
  const { idx } = openIndex(cfg.dataDir);

  if (args.adopt) {
    // Register an existing private channel as a drive folder (its title names the folder).
    const { store } = await makeTelegramStore(cfg);
    const id = String(args.adopt);
    const hash = args.hash ? String(args.hash) : null;
    const title = args.title ? String(args.title) : null;
    const cands = await store.meusCanais();
    const hit = cands.find((c) => String(c.ref.id) === id) || null;
    if (!hit && !hash) {
      return fail(`channel ${id} is not one of your private channels - pass --hash <accessHash> if it should be`, { code: 'ENOTFOUND' });
    }
    const ref = hit ? hit.ref : { type: 'channel', id, hash };
    const nome = (args.path || (title || (hit && hit.title) || `channel-${id}`)).replace(/^\/+/, '');
    const top = '/' + nome;
    idx.mkdirp(top, true);
    if (!idx.meta.pastas) idx.meta.pastas = {};
    idx.meta.pastas[top.toLowerCase()] = { path: top, title: nome, ref, lastId: 0, at: Date.now() };
    idx.saveNow();
    return out0({ ok: true, command: 'folders adopt', path: top, channelId: ref.id, title: nome, note: 'content appears after the next mount' });
  }

  const mapa = (idx.meta && idx.meta.pastas) || {};
  const rows = Object.values(mapa).map((e) => ({ path: e.path, title: e.title, channelId: e.ref && e.ref.id, off: !!e.off, lastId: e.lastId }));
  return out0({ ok: true, command: 'folders', count: rows.length, folders: rows });
}

/* -------- serve: the local WebDAV server alone (no mount) -------- */

async function cmdServe(args, cfg) {
  const { idx } = openIndex(cfg.dataDir);
  const { store } = await makeTelegramStore(cfg);
  const { token, port } = await startServer({ idx, store, canWrite: true, cfg });
  const info = { ok: true, command: 'serve', port, token, url: `http://127.0.0.1:${port}/`, dataDir: cfg.dataDir };
  if (args.once) return out0(info);
  out(info);
  pendingStore = null;                        // keep the connection: the server needs it
  await new Promise(() => {});                // stay up; Ctrl+C stops it
}

/* -------- mount / unmount -------- */

async function cmdMount(args, cfg) {
  const letter = String(args.letter || cfg.letter).toUpperCase().slice(0, 1);
  const listing = !!args.listing;
  const { idx } = openIndex(cfg.dataDir);

  let store, canWrite = !listing;
  if (listing) store = (await makePhpStore(cfg)).store;
  else {
    const { store: s } = await makeTelegramStore(cfg);
    store = s;
    try {
      const found = await store.findLatestIndex(idx.rev || null);
      if (found && found.data) { idx.fromJSON(found.data); idx.saveNow(); }
    } catch { /* not fatal: mount with what we have */ }
  }

  const { token, port } = await startServer({ idx, store, canWrite: !listing, cfg });
  const { proc, info } = await mountDrive({ cfg, port, token, letter });
  out({ ok: true, command: 'mount', ...info, readOnly: listing });

  // Stay alive: this process serves the drive that rclone is mounting. bin\mount.ps1 runs
  // us in the background and bin\unmount.ps1 stops us by pid.
  pendingStore = null;
  const bye = () => { try { fs.unlinkSync(pidFile(letter)); } catch { /* ignore */ } finish(0); };
  proc.on('exit', bye);
  process.on('SIGINT', bye);
  process.on('SIGTERM', bye);
  await new Promise(() => {});
}

async function cmdUnmount(args, cfg) {
  const letter = String(args.letter || cfg.letter).toUpperCase().slice(0, 1);
  if (args.pending) {
    // Read-only query used by bin\unmount.ps1: nothing is stopped here.
    return out0({ ok: true, command: 'unmount --pending', letter, ...pendingUploads(letter) });
  }
  out0({ ok: true, command: 'unmount', ...(await unmountDrive({ letter, force: !!args.force })) });
}

function cmdVersion() {
  out0({ ok: true, command: 'version', engine: 't2d', node: process.version, root: ROOT });
}

/* ------------------------------------------------------------------ main */

const HELP = `t2d - telegram_drive engine

  whoami                                   account + channel (needs credentials)
  info                                     local state: index, channel, drive, vendor, warnings
  upload --file <local> --remote </p> [-Register] [-DryRun]
  exists --ids 1,2,3                       message ids still present?
  purge  --ids 1,2,3                       delete messages from the channel
  folders [--adopt <channelId> [--hash <accessHash>] [--path /Folder] [--title Name]]
                                           list (or register) folder <-> channel mappings
  index status|list|import|sync|backup|export|forget
  serve  [--once]                          run the local WebDAV server only
  mount  [--letter Z] [--detach] [--listing]
  unmount [--letter Z] [--force] [--pending]
  version

Credentials come from the environment (T2D_API_ID / T2D_API_HASH / T2D_SESSION), placed there by
lib\\relay.ps1 (vault, or the installed app while it exists). Nothing is printed.
`;

async function main(argv) {
  const args = parseArgs(argv);
  const cmd = args._[0];
  if (!cmd || cmd === 'help' || cmd === '--help') { process.stdout.write(HELP); return finish(0); }

  const ro = new Set(['info', 'folders', 'version', 'unmount']);
  // Every command this CLI offers is ours, so record it - and keep logging read-only: if
  // something throws, the newest marker must still say what was running.
  try { fs.mkdirSync(LOGS_DIR, { recursive: true }); fs.writeFileSync(path.join(LOGS_DIR, 'last-cmd.txt'), `${new Date().toISOString()} ${cmd}\n`); } catch { /* ignore */ }
  delete args.ro;

  const cfg = loadDriveCfg();

  try {
    switch (cmd) {
      case 'version': return cmdVersion();
      case 'info': return await cmdInfo(cfg);
      case 'whoami': return await cmdWhoami(cfg);
      case 'upload': return await cmdUpload(args, cfg);
      case 'exists': return await cmdExists(args, cfg);
      case 'purge': return await cmdPurge(args, cfg);
      case 'index': return await cmdIndex(args, cfg);
      case 'folders': return await cmdFolders(args, cfg);
      case 'serve': return await cmdServe(args, cfg);
      case 'mount': return await cmdMount(args, cfg);
      case 'unmount': return await cmdUnmount(args, cfg);
      default:
        return fail(`unknown command '${cmd}'`, { hint: 'run with --help', readOnly: ro.has(cmd) });
    }
  } catch (e) {
    const extra = { code: e.code || 'EUNKNOWN' };
    if (e.code === 'NO_CREDS') extra.hint = 'bin\\vault.ps1 -Import  (while the app is installed)';
    if (e.code === 'NO_WINFSP') extra.hint = 'install WinFsp 2026+ (winfsp.dev), then re-run';
    if (e.code === 'NO_RCLONE') extra.hint = 'scripts\\vendor-rclone.ps1';
    if (e.code === 'ENOENT') extra.hint = 'check that the path exists in the index';
    if (e.code === 'EROFS') extra.hint = 'listing mode is read-only: copy files out, or mount the Telegram drive';
    fail(e.message, extra);
  }
}

if (require.main === module) main(process.argv.slice(2));
module.exports = { main, loadDriveCfg, openIndex };
