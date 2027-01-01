'use strict';
// Liga tudo: Telegram + índice + servidor local + montagem da unidade.
const path = require('path');
const fs = require('fs');
const crypto = require('crypto');
const http = require('http');
const { IndexStore, norm, keyOf, parentOf, tagParte } = require('./index-store');
const { TelegramStorage } = require('./telegram');
const { DriveServer } = require('./webdav');
const { Mounter, winfspInstalled, freeLetters, limparCacheAntigo } = require('./mount');
const { lerChaveEmbutida } = require('./chave-api');
const QRCode = require('qrcode');
const { importarConversas, mesclarIndices, migrarCategorias, reconciliarMensagensPrincipal, recuperarCanalPrincipal, PASTA_RAIZ, estaExcluido, pastaDaConversa, caminhoLivre, nomeSeguro } = require('./sync');
const { Pastas } = require('./pastas');
const { Miniaturas } = require('./miniaturas');
const cifra = require('./cifra');
const { TransferManager } = require('./transfers');
const { FtpServer, makePassword, publicUser } = require('./ftp');
const { enviarArquivo, PART_SIZE } = require('./upload');
const { S3Gateway } = require('./s3gateway');
const os = require('os');

const MIN_FTP_PASSWORD = 8; // new and changed FTP passwords; existing users can still log in
const STAGE_MAX_ATTEMPTS = 5; // failed background uploads stop retrying after this
const STAGE_BACKOFF_MS = 20000;

function normalizaTelefone(p) {
  let s = String(p || '').trim();
  let d = s.replace(/[^0-9]/g, '');
  if (s.startsWith('00')) d = d.slice(2); // 00xx -> +xx
  if (d.length < 8) throw new Error('Incomplete number. Include the country code, e.g. +1 555 000 0000');
  return '+' + d;
}

const comTempo = (p, ms) => {
  let timer;
  const timeout = new Promise((_, rej) => { timer = setTimeout(() => rej(new Error('timed out')), ms); });
  return Promise.race([Promise.resolve(p).finally(() => clearTimeout(timer)), timeout]);
};
const encodePath = (p) => String(p).split('/').map(encodeURIComponent).join('/');

class Engine {
  /**
   * @param {object} o
   * @param {string} o.dataDir  pasta de dados (índice, cache, temporários)
   * @param {string} o.rclonePath
   * @param {(cfg:object)=>void} o.saveConfig  persiste config (segredos já cifrados pelo main)
   * @param {object} o.config   config atual {apiId, apiHash, session, channel, letter, cacheSizeGB, lastBackupMsgId}
   */
  constructor({ dataDir, rclonePath, config, saveConfig, log, onState }) {
    this.dataDir = dataDir;
    this.config = config || {};
    this.saveConfig = saveConfig || (() => {});
    this.logLines = [];
    this.log = (...a) => {
      const line = `[${new Date().toLocaleTimeString('en-US')}] ` + a.map((x) => (typeof x === 'string' ? x : JSON.stringify(x))).join(' ');
      this.logLines.push(line); if (this.logLines.length > 300) this.logLines.shift();
      if (log) log(line);
      this._emit();
    };
    this.onState = onState || (() => {});
    this.tg = null;
    this.index = new IndexStore(path.join(dataDir, 'indice.json'), { log: (...a) => this.log(...a) });
    this.server = null;
    this.mounter = new Mounter({ rclonePath, cacheDir: path.join(this._pastaCache(), 'cache'), log: this.log });
    this.mounter.onUnexpectedExit = () => { this.miniaturas.parar(); this.log('The drive was unmounted unexpectedly.'); this._emit(); };
    this.miniaturas = new Miniaturas({ dir: dataDir, index: this.index, letra: () => (this.mounter.mode === 'rclone' ? this.mounter.letter : null), log: this.log, onChange: () => this._emit() });
    this.user = null;
    // reconectando | desconectado | aguardando-qr | aguardando-codigo | aguardando-senha | conectado | montado
    this.status = this.config.session && this._api() ? 'reconectando' : 'desconectado';
    this._backupTimer = null;
    this._backingUp = false;
    this._setupPendente = false; // first sign-in: ask what to sync before touching the drive
    this.index.onChange = () => { this._scheduleBackup(); this._emit(); };
    this.pastas = new Pastas(this);
    this.transfers = new TransferManager({ engine: this, log: this.log });
    // One-time: switch to the resume-safe upload mode (keeps a temp copy so interrupted uploads
    // continue after the app is closed). Users who picked the full cache keep it.
    if (this.config.modoEnvioMigrado !== true) {
      if (this.config.modoEnvio !== 'cache') this.config.modoEnvio = 'resume';
      this.config.modoEnvioMigrado = true;
      this.saveConfig(this.config);
    }
    this.ftp = null;         // FtpServer instance when running
    this._ftpError = null;
    this._stageQueue = [];   // files waiting to be uploaded to Telegram (already on disk)
    this._stageWorking = false;
    this._rclonePending = [];    // files copied onto the mounted drive still waiting in rclone's cache
    this._rcloneSeen = new Map(); // meta file -> { mtimeMs, dirty, size } (avoids re-reading unchanged files)
    this._rcloneScanBusy = false;
    this.s3gw = new S3Gateway({ rclonePath, cacheDir: path.join(this._pastaCache(), 'cache'), log: this.log });
    this.s3gw.onExit = () => this._emit();
    this._s3Error = null;
    this._s3Starting = null;
    if (!this.config.s3AccessKey || !this.config.s3SecretKey) {
      this.config.s3AccessKey = this.config.s3AccessKey || ('td' + crypto.randomBytes(8).toString('hex'));
      this.config.s3SecretKey = this.config.s3SecretKey || crypto.randomBytes(24).toString('hex');
      this.saveConfig(this.config);
    }
    this._rcloneTimer = setInterval(() => { this._scanRclonePending().catch(() => {}); }, 3000);
    if (this._rcloneTimer.unref) this._rcloneTimer.unref();
  }

  /** Onde ficam os caches (padrão: pasta de dados; a pessoa pode escolher outro disco em Opções). */
  _pastaCache() { return this.config.pastaCache || this.dataDir; }
  _limitePrevias() { const mb = this.config.cachePreviasMB; return mb === undefined || mb === null ? 1024 : Math.max(0, Number(mb) || 0); }

  async refreshLetters() { this._letters = await freeLetters(this.mounter.letter); this._emit(); return this._letters; }

  // ----- transfer queue (the Transfers card) -----
  enqueueUploads(paths, folder) { return this.transfers.addUploads(paths, folder); }
  enqueueDownload(remote, dest) { return this.transfers.addDownload(remote, dest); }
  transferAction(id, what) { return this.transfers.action(id, what); }
  setTransfersConcurrency(n) {
    this.transfers.setConcurrency(n);
    this.config.transfersConcurrency = this.transfers.concurrency;
    this.saveConfig(this.config);
    return this.transfers.concurrency;
  }
  pauseAllTransfers() { if (this.server) this.server.pauseAll(); this.transfers.pauseAll(); this._emit(); }
  resumeAllTransfers() { if (this.server) this.server.resumeAll(); this.transfers.resumeAll(); this._emit(); }
  setActivityPaused(id, value) { if (this.server) this.server.setPaused(id, value); this._emit(); }
  setPlaybackPriority(on) { this.config.playbackPriority = !!on; this.saveConfig(this.config); if (this.server) this.server.setPlaybackPriority(!!on); this._emit(); }

  // ----- FTP (LAN access with per-user read/write permissions) -----
  _ftpPort() { return Math.max(1, Math.min(65535, Math.round(Number(this.config.ftpPort) || 2121))); }
  _ftpBind() { return this.config.ftpBind === '127.0.0.1' ? '127.0.0.1' : '0.0.0.0'; }

  _ftpAddresses(port) {
    const out = [];
    const ifs = os.networkInterfaces();
    for (const name of Object.keys(ifs)) {
      for (const a of ifs[name] || []) {
        if (a.family === 'IPv4' && !a.internal) out.push(`ftp://${a.address}:${port}`);
      }
    }
    return out;
  }

  ftpInfo() {
    return {
      enabled: !!this.config.ftpEnabled,
      running: !!this.ftp,
      port: this._ftpPort(),
      bind: this._ftpBind(),
      error: this._ftpError || null,
      users: (this.config.ftpUsers || []).map(publicUser),
      sessions: this.ftp ? this.ftp.sessionsList() : [],
      addresses: this._ftpAddresses(this._ftpPort()),
      shares: [...(this.config.ftpShares || [])],
      drives: this.ftpDrives(),
    };
  }

  /** Local drives that can be shared over FTP (excluding the drive letter TeleDrive itself uses). */
  ftpDrives() {
    const shares = this.config.ftpShares || [];
    const mount = this.mounter && this.mounter.letter ? this.mounter.letter.toUpperCase() : null;
    const sys = String(process.env.SystemDrive || 'C:').replace(':', '').toUpperCase();
    const out = [];
    for (let c = 67; c <= 90; c++) {
      const L = String.fromCharCode(c);
      if (mount && L === mount) continue;
      let ok = false;
      try { ok = fs.existsSync(`${L}:\\`); } catch { }
      if (ok) out.push({ letter: L, selected: shares.includes(L), system: L === sys });
    }
    return out;
  }

  setFtpShares(list) {
    const arr = Array.isArray(list) ? list.map((x) => String(x).toUpperCase()).filter((x) => /^[A-Z]$/.test(x)) : [];
    this.config.ftpShares = [...new Set(arr)];
    this.saveConfig(this.config);
    this.log(`FTP shared drives: ${this.config.ftpShares.length ? this.config.ftpShares.join(', ') : 'none'}.`);
    this._emit();
    return this.ftpInfo();
  }

  async startFtp() {
    if (this.ftp) return this.ftpInfo();
    this._ftpError = null;
    const srv = new FtpServer({
      port: this._ftpPort(), bindHost: this._ftpBind(), index: this.index,
      davPort: this.server ? this.server.port : 0, token: this.token || '',
      getUsers: () => this.config.ftpUsers || [],
      getShares: () => (this.config.ftpShares || []).filter((L) => !this.mounter.letter || String(L).toUpperCase() !== this.mounter.letter.toUpperCase()),
      stageDir: this._stageDir(),
      onStaged: (dest, tmp, size) => this._enqueueStagedUpload(dest, tmp, size),
      log: this.log, onActivity: () => this._emit(),
      onClosed: () => { if (this.ftp === srv) { this.ftp = null; this._emit(); } },
    });
    try {
      await srv.start();
      this.ftp = srv;
      this.log(`FTP server listening on ${this._ftpBind()}:${srv.port} (${(this.config.ftpUsers || []).length} user(s), ${(this.config.ftpShares || []).length} shared drive(s)).`);
    } catch (e) {
      this._ftpError = e.message;
      this.log('FTP could not start:', e.message);
    }
    this._emit();
    return this.ftpInfo();
  }

  /** Keep the FTP service alive: if it is enabled and not running, start it again. */
  iniciarFtpWatchdog() {
    if (this._ftpWatchdog) return;
    this._ftpWatchdog = setInterval(() => {
      if (this.config.ftpEnabled && !this.ftp) this.startFtp().catch(() => { });
      if (this.config.s3Enabled && this.server && this.tg && this.tg.peer && !this._s3Starting && !this.s3gw.info().running) this.startS3().catch(() => { });
    }, 10000);
    if (this._ftpWatchdog.unref) this._ftpWatchdog.unref();
  }

  stopFtp() {
    if (this.ftp) { this.ftp.stop(); this.ftp = null; this.log('FTP server stopped.'); }
    this._emit();
  }

  async setFtpConfig({ enabled, port, bind } = {}) {
    if (port !== undefined) this.config.ftpPort = Math.max(1, Math.min(65535, Math.round(Number(port) || 2121)));
    if (bind !== undefined) this.config.ftpBind = bind === '127.0.0.1' ? '127.0.0.1' : '0.0.0.0';
    if (enabled !== undefined) this.config.ftpEnabled = !!enabled;
    this.saveConfig(this.config);
    this.stopFtp(); // apply new port/bind by restarting
    if (this.config.ftpEnabled) await this.startFtp();
    return this.ftpInfo();
  }

  ftpUsers() { return (this.config.ftpUsers || []).map(publicUser); }

  ftpAddUser({ username, password, readOnly } = {}) {
    const name = String(username || '').trim();
    const pw = String(password || '');
    if (!/^[A-Za-z0-9._-]{1,32}$/.test(name)) throw new Error('Username must be 1-32 characters: letters, numbers, dot, dash or underscore.');
    if (pw.length < MIN_FTP_PASSWORD) throw new Error(`The password must be at least ${MIN_FTP_PASSWORD} characters.`);
    const list = this.config.ftpUsers || [];
    if (list.some((u) => String(u.username).toLowerCase() === name.toLowerCase())) throw new Error('That username already exists.');
    const { salt, hash } = makePassword(pw);
    const u = { id: crypto.randomBytes(6).toString('hex'), username: name, salt, hash, readOnly: !!readOnly, createdAt: Date.now() };
    this.config.ftpUsers = [...list, u];
    this.saveConfig(this.config);
    this.log(`FTP user added: ${name}${readOnly ? ' (read-only)' : ''}.`);
    this._emit();
    return publicUser(u);
  }

  ftpRemoveUser(id) {
    const list = this.config.ftpUsers || [];
    const u = list.find((x) => x.id === id);
    if (!u) return false;
    this.config.ftpUsers = list.filter((x) => x.id !== id);
    this.saveConfig(this.config);
    // drop live sessions for that user
    if (this.ftp) for (const s of this.ftp.sessionsList()) if (s.user === u.username) this.ftp.kick(s.id);
    this.log(`FTP user removed: ${u.username}.`);
    this._emit();
    return true;
  }

  ftpUpdateUser(id, { username, password, readOnly } = {}) {
    const list = this.config.ftpUsers || [];
    const u = list.find((x) => x.id === id);
    if (!u) throw new Error('User not found.');
    if (username !== undefined) {
      const name = String(username || '').trim();
      if (!/^[A-Za-z0-9._-]{1,32}$/.test(name)) throw new Error('Username must be 1-32 characters.');
      if (list.some((x) => x.id !== id && String(x.username).toLowerCase() === name.toLowerCase())) throw new Error('That username already exists.');
      u.username = name;
    }
    if (password !== undefined && String(password) !== '') {
      if (String(password).length < MIN_FTP_PASSWORD) throw new Error(`The password must be at least ${MIN_FTP_PASSWORD} characters.`);
      const { salt, hash } = makePassword(password);
      u.salt = salt; u.hash = hash;
    }
    if (readOnly !== undefined) u.readOnly = !!readOnly;
    this.saveConfig(this.config);
    this._emit();
    return publicUser(u);
  }

  ftpKick(id) { return this.ftp ? this.ftp.kick(id) : false; }

  // ----- S3 gateway: expose the drive to other apps/scripts with the S3 protocol -----
  _s3Port() { return Math.max(1, Math.min(65535, Math.round(Number(this.config.s3Port) || 9000))); }
  _s3Bind() { return this.config.s3Bind === '0.0.0.0' ? '0.0.0.0' : '127.0.0.1'; }

  s3Info() {
    const gw = this.s3gw ? this.s3gw.info() : { running: false, error: null };
    const buckets = [];
    try { for (const n of this.index.list('/')) if (n.type === 'dir') buckets.push(n.path.replace(/^\//, '')); } catch { }
    const port = this._s3Port();
    return {
      enabled: !!this.config.s3Enabled,
      running: !!gw.running,
      port,
      bind: this._s3Bind(),
      endpoint: `http://127.0.0.1:${gw.running ? gw.port : port}`,
      accessKey: this.config.s3AccessKey || '',
      secretKey: this.config.s3SecretKey || '',
      error: gw.error || this._s3Error || null,
      buckets: buckets.sort((a, b) => a.localeCompare(b)),
    };
  }

  async startS3() {
    if (!this.server || !this.tg || !this.tg.peer) return this.s3Info();
    if (this.s3gw.info().running) return this.s3Info();
    if (this._s3Starting) return this._s3Starting;
    this._s3Error = null;
    this._s3Starting = this.s3gw.start({
      port: this._s3Port(), bind: this._s3Bind(),
      accessKey: this.config.s3AccessKey, secretKey: this.config.s3SecretKey,
      davPort: this.server.port, davToken: this.token,
    }).then(() => {
      this.log(`S3 server listening on ${this._s3Bind()}:${this._s3Port()} (buckets = folders in the drive).`);
    }).catch((e) => {
      this._s3Error = e.message;
      this.log('S3 server could not start:', e.message);
    }).finally(() => { this._s3Starting = null; this._emit(); });
    await this._s3Starting;
    return this.s3Info();
  }

  stopS3(silent) {
    const was = this.s3gw && this.s3gw.info().running;
    if (this.s3gw) this.s3gw.stop();
    this._s3Error = null;
    if (was && !silent) this.log('S3 server stopped.');
    this._emit();
  }

  async setS3Config({ enabled, port, bind, accessKey, secretKey } = {}) {
    if (port !== undefined) this.config.s3Port = Math.max(1, Math.min(65535, Math.round(Number(port) || 9000)));
    if (bind !== undefined) this.config.s3Bind = bind === '0.0.0.0' ? '0.0.0.0' : '127.0.0.1';
    if (accessKey !== undefined) {
      const v = String(accessKey).trim();
      if (!v) throw new Error('The access key cannot be empty.');
      if (/[,\s]/.test(v)) throw new Error('The access key cannot contain commas or spaces.');
      this.config.s3AccessKey = v;
    }
    if (secretKey !== undefined) {
      const v = String(secretKey).trim();
      if (v.length < 8) throw new Error('The secret key must be at least 8 characters.');
      if (/[,\s]/.test(v)) throw new Error('The secret key cannot contain commas or spaces.');
      this.config.s3SecretKey = v;
    }
    if (enabled !== undefined) this.config.s3Enabled = !!enabled;
    this.saveConfig(this.config);
    this.s3gw.stop();
    this._s3Error = null;
    if (this.config.s3Enabled) await this.startS3();
    this._emit();
    return this.s3Info();
  }

  async s3NewKeys() {
    this.config.s3AccessKey = 'td' + crypto.randomBytes(8).toString('hex');
    this.config.s3SecretKey = crypto.randomBytes(24).toString('hex');
    this.saveConfig(this.config);
    this.s3gw.stop();
    this._s3Error = null;
    if (this.config.s3Enabled) await this.startS3();
    this._emit();
    return this.s3Info();
  }

  // ----- staged uploads: the client writes to disk first, Telegram upload happens in the background -----
  _stageDir() { return path.join(this._pastaCache(), 'stage'); }

  _enqueueStagedUpload(dest, tmp, size) {
    if (this.server) this.server.marcarStaged(dest, tmp, size);
    if (!this._stageQueue) this._stageQueue = [];
    const d = norm(dest);
    this._stageQueue = this._stageQueue.filter((j) => j.dest !== d);
    this._stageQueue.push({ dest: d, temp: tmp, size, attempts: 0, failed: false, error: null });
    this._gravaStageJournal();
    this.log(`Queued upload: ${dest} (${(size / 1048576).toFixed(1)} MB) - copy done, uploading in the background.`);
    this._emit();
    this._rodarStage();
  }

  _gravaStageJournal() {
    try {
      const dir = this._stageDir();
      fs.mkdirSync(dir, { recursive: true });
      fs.writeFileSync(path.join(dir, 'uploads.json'), JSON.stringify((this._stageQueue || []).map((j) => ({
        dest: j.dest, temp: j.temp, size: j.size, attempts: j.attempts || 0, failed: !!j.failed, error: j.error || null,
      }))));
    } catch { }
  }

  /** Scan the rclone cache for uploads that were interrupted ("Dirty": true) and resume them. */
  _retomarCacheSujo() {
    try {
      const dirs = new Set([path.join(this.mounter.cacheDir), path.join(this.dataDir, 'cache')]);
      const vistos = new Set(); // remote path -> true, to dedupe across mount sessions
      for (const base of dirs) {
        const vfsMeta = path.join(base, 'vfsMeta');
        if (!fs.existsSync(vfsMeta)) continue;
        const walk = (d) => {
          let entries; try { entries = fs.readdirSync(d, { withFileTypes: true }); } catch { return; }
          for (const e of entries) {
            const p = path.join(d, e.name);
            if (e.isDirectory()) { walk(p); continue; }
            if (!e.isFile()) continue;
            let meta; try { meta = JSON.parse(fs.readFileSync(p, 'utf8')); } catch { continue; }
            if (!meta || meta.Dirty !== true) continue;
            const size = Number(meta.Size) || 0;
            if (!size) continue;
            // remote path = everything after the "：webdav{...}/" prefix
            const rel = path.relative(vfsMeta, p).replace(/\\/g, '/');
            const m = rel.match(/^：webdav\{[^}]+\}\/(.+)$/);
            if (!m) continue;
            const remote = '/' + m[1];
            if (vistos.has(remote)) continue;
            const dataFile = path.join(base, 'vfs', rel);
            if (!fs.existsSync(dataFile)) continue;
            vistos.add(remote);
            // mark clean now so rclone does not also upload (avoid duplicates)
            try { meta.Dirty = false; fs.writeFileSync(p, JSON.stringify(meta)); } catch { }
            this._enqueueStagedUpload(remote, dataFile, size);
          }
        };
        walk(vfsMeta);
      }
      if (vistos.size) this.log(`Resuming ${vistos.size} interrupted upload(s) from the cache.`);
    } catch (e) { this.log('Could not resume cached uploads:', e.message); }
  }

  _retomarStaged() {
    try {
      const f = path.join(this._stageDir(), 'uploads.json');
      if (!fs.existsSync(f)) { this._rodarStage(); return; }
      const list = JSON.parse(fs.readFileSync(f, 'utf8'));
      if (!Array.isArray(list)) return;
      if (!this._stageQueue) this._stageQueue = [];
      for (const j of list) {
        if (!j || !j.temp || !fs.existsSync(j.temp)) continue;
        let size = j.size || 0;
        if (!size) { try { size = fs.statSync(j.temp).size; } catch { } }
        const dest = norm(j.dest);
        if (this.server) this.server.marcarStaged(dest, j.temp, size);
        if (!this._stageQueue.some((x) => x.dest === dest)) {
          this._stageQueue.push({ dest, temp: j.temp, size, attempts: j.attempts || 0, failed: !!j.failed, error: j.error || null });
        }
      }
      this._gravaStageJournal();
      this._rodarStage();
    } catch (e) { this.log('Could not resume staged uploads:', e.message); }
  }

  /** Retry (reset a failed job) or remove a queued background upload from the Transfers card. */
  stageAction(dest, what) {
    const p = norm(dest);
    const job = (this._stageQueue || []).find((j) => j.dest === p);
    if (!job) return false;
    if (what === 'retry') {
      if (!job.failed) return false;
      job.failed = false; job.attempts = 0; job.error = null;
      this._gravaStageJournal();
      this.log(`Retrying background upload: ${p}`);
      this._emit();
      this._rodarStage();
      return true;
    }
    if (what === 'remove') {
      if (job._busy) return false; // wait until the attempt in progress ends
      this._stageQueue = (this._stageQueue || []).filter((j) => j !== job);
      if (this.server) { try { this.server.limparStaged(p); } catch { } }
      try { if (fs.existsSync(job.temp)) fs.rmSync(job.temp, { force: true }); } catch { }
      try { const node = this.index.get(p); if (node && node.staged) { this.index.remove(p); this.index.saveNow(); this.index.changed(); } } catch { }
      this._gravaStageJournal();
      this.log(`Removed queued upload: ${p}`);
      this._emit();
      return true;
    }
    return false;
  }

  async _rodarStage() {
    if (this._stageWorking) return;
    this._stageWorking = true;
    try {
      while (this._stageQueue && this._stageQueue.length) {
        if (!this.tg || !this.tg.peer || !this.server) break; // wait for Telegram and the local server
        const job = this._stageQueue.find((j) => !j.failed);
        if (!job) break; // everything left has failed: the user can Retry or Remove it
        if (!fs.existsSync(job.temp)) {
          this._stageQueue = this._stageQueue.filter((j) => j !== job);
          this._gravaStageJournal();
          continue;
        }
        if (!job.size) { // empty files cannot be stored in Telegram
          try { this.server.limparStaged(job.dest); } catch { }
          this._stageQueue = this._stageQueue.filter((j) => j !== job);
          this._gravaStageJournal();
          continue;
        }
        job._busy = true;
        try {
          await this._putStaged(job);
          this._stageQueue = this._stageQueue.filter((j) => j !== job);
          this._gravaStageJournal();
          this.log(`Background upload done: ${job.dest}`);
          this._emit();
        } catch (e) {
          job.attempts = (job.attempts || 0) + 1;
          job.error = e.message || String(e);
          if (job.attempts >= STAGE_MAX_ATTEMPTS) {
            job.failed = true;
            this.log(`Background upload failed after ${job.attempts} attempts: ${job.dest} (${job.error}). Open the Transfers card to retry or remove it.`);
            this._gravaStageJournal();
            this._emit();
            continue; // do not block the files behind it
          }
          const wait = Math.min(STAGE_BACKOFF_MS * job.attempts, 10 * 60 * 1000);
          this.log(`Background upload will retry in ${Math.round(wait / 1000)}s (attempt ${job.attempts}/${STAGE_MAX_ATTEMPTS}): ${job.dest} (${job.error})`);
          this._gravaStageJournal();
          this._emit();
          await new Promise((r) => setTimeout(r, wait));
        } finally { delete job._busy; }
      }
    } finally { this._stageWorking = false; }
  }

  _putStaged(job) {
    return new Promise((resolve, reject) => {
      const req = http.request({
        host: '127.0.0.1', port: this.server.port, method: 'PUT', path: encodePath(job.dest),
        headers: { Authorization: `Bearer ${this.token}`, 'Content-Type': 'application/octet-stream', 'Content-Length': job.size },
      }, (res) => {
        res.resume();
        if (res.statusCode < 300) { try { this.server.limparStaged(job.dest); } catch { } resolve(); }
        else reject(new Error('HTTP ' + res.statusCode));
      });
      req.on('error', reject);
      const rs = fs.createReadStream(job.temp, { highWaterMark: 512 * 1024 });
      rs.on('error', reject);
      rs.pipe(req);
    });
  }

  _emit() { clearTimeout(this._emitT); this._emitT = setTimeout(() => this.onState(this.state()), 100); }

  /** rclone keeps files copied onto the mounted drive in its cache until Telegram confirms them (Dirty meta). */
  _rcloneMetaDirs() {
    const dirs = [];
    try { if (this.mounter && this.mounter.cacheDir) dirs.push(path.join(this.mounter.cacheDir, 'vfsMeta')); } catch { }
    try { dirs.push(path.join(this.dataDir, 'cache', 'vfsMeta')); } catch { }
    return [...new Set(dirs)];
  }

  async _scanRclonePending() {
    if (this._rcloneScanBusy) return;
    this._rcloneScanBusy = true;
    try {
      const mountedRclone = this.mounter && this.mounter.mode === 'rclone';
      if (!mountedRclone || this.config.modoEnvio === 'direto') {
        if (this._rclonePending.length) { this._rclonePending = []; this._rcloneSeen.clear(); this._emit(); }
        return;
      }
      const out = [];
      const seenDest = new Set();
      const newSeen = new Map();
      for (const root of this._rcloneMetaDirs()) {
        let entries = [];
        try { entries = await fs.promises.readdir(root, { recursive: true, withFileTypes: true }); } catch { continue; }
        for (const e of entries) {
          if (!e.isFile()) continue;
          const full = path.join(e.parentPath || e.path, e.name);
          const rel = path.relative(root, full).replace(/\\/g, '/');
          const m = rel.match(/^：webdav\{[^}]+\}\/(.+)$/);
          if (!m) continue;
          let st; try { st = await fs.promises.stat(full); } catch { continue; }
          let cached = this._rcloneSeen.get(full);
          let dirty, size;
          if (cached && cached.mtimeMs === st.mtimeMs) {
            dirty = cached.dirty; size = cached.size;
          } else {
            let meta = null;
            try { meta = JSON.parse(await fs.promises.readFile(full, 'utf8')); } catch { meta = null; }
            dirty = !!(meta && meta.Dirty === true);
            size = meta && Number(meta.Size) ? Number(meta.Size) : 0;
          }
          newSeen.set(full, { mtimeMs: st.mtimeMs, dirty, size });
          if (!dirty) continue;
          const dest = norm('/' + m[1]);
          if (seenDest.has(dest)) continue;
          seenDest.add(dest);
          if (!size) {
            try { size = (await fs.promises.stat(path.join(path.dirname(root), 'vfs', rel))).size; } catch { }
          }
          out.push({ dest, size });
        }
      }
      this._rcloneSeen = newSeen;
      if (JSON.stringify(out) !== JSON.stringify(this._rclonePending)) {
        this._rclonePending = out;
        this._emit();
      }
    } catch { } finally { this._rcloneScanBusy = false; }
  }

  /** All files waiting to be uploaded: mount-drive queue (rclone cache), background/staged queue and active uploads. */
  _pendingUploads() {
    const out = [];
    const seen = new Set();
    const actByPath = new Map();
    const actByName = new Map();
    if (this.server) {
      for (const a of this.server.active.values()) {
        if (a.type !== 'enviando') continue;
        if (a.path) actByPath.set(a.path, a);
        actByName.set(a.name, a);
      }
    }
    const pushActive = (dest, a) => {
      out.push({
        dest: dest || a.path || a.name, name: a.name || path.posix.basename(dest || ''),
        size: a.total || 0, done: a.done || 0, total: a.total || 0,
        source: 'drive', status: 'uploading', attempts: 0, failed: false, error: null,
        busy: true, id: a.id, paused: !!a.paused,
      });
      seen.add(dest || a.path || a.name);
    };
    for (const j of (this._stageQueue || [])) {
      const a = actByPath.get(j.dest) || actByName.get(path.posix.basename(j.dest));
      const status = j.failed ? 'failed' : j._busy ? 'uploading' : ((j.attempts || 0) > 0 ? 'retrying' : 'queued');
      out.push({
        dest: j.dest, name: path.posix.basename(j.dest), size: j.size || 0,
        done: a ? (a.done || 0) : 0, total: (a && a.total) || j.size || 0,
        source: 'background', status, attempts: j.attempts || 0, failed: !!j.failed, error: j.error || null,
        busy: !!j._busy, id: a ? a.id : null, paused: !!(a && a.paused),
      });
      seen.add(j.dest);
    }
    for (const p of (this._rclonePending || [])) {
      if (seen.has(p.dest)) continue;
      const a = actByPath.get(p.dest) || actByName.get(path.posix.basename(p.dest));
      out.push({
        dest: p.dest, name: path.posix.basename(p.dest), size: p.size || (a ? a.total : 0) || 0,
        done: a ? (a.done || 0) : 0, total: (a && a.total) || p.size || 0,
        source: 'drive', status: a ? 'uploading' : 'queued', attempts: 0, failed: false, error: null,
        busy: !!a, id: a ? a.id : null, paused: !!(a && a.paused),
      });
      seen.add(p.dest);
    }
    for (const a of (this.server ? this.server.active.values() : [])) {
      if (a.type !== 'enviando') continue;
      const key = a.path || a.name;
      if (seen.has(key)) continue;
      pushActive(a.path || a.name, a);
    }
    return out;
  }

  state() {
    const s = this.index.stats();
    return {
      status: this.status,
      semRede: !!this._semRede,
      user: this.user,
      hasApi: !!this._api(),
      apiKey: this.apiKeySource(),
      phone: this._phone || '',
      qr: this.qr,
      channel: this.config.channel ? { title: this.config.channel.title } : null,
      mounted: this.mounter.letter ? { letter: this.mounter.letter, mode: this.mounter.mode } : null,
      letter: this.config.letter || 'T',
      cacheSizeGB: this.config.cacheSizeGB || 10,
      modoEnvio: this.config.modoEnvio === 'cache' ? 'cache' : this.config.modoEnvio === 'direto' ? 'direto' : 'resume',
      pastaCache: this._pastaCache(),
      cachePreviasMB: this._limitePrevias(),
      cifra: this._cifraInfo(),
      freeLetters: this._letters || [],
      winfsp: winfspInstalled(),
      rclone: this.mounter.hasRclone(),
      stats: s,
      activity: this._atividadeVisivel(),
      log: this.logLines.slice(-80),
      dataDir: this.dataDir,
      sync: this._syncInfo(),
      previas: this.tg && this.tg.previas ? this.tg.previas.info() : null,
      miniaturas: { ...this.miniaturas.info(), ligado: this.config.miniaturas !== false },
      transfers: this.transfers.list(),
      pendingUploads: this._pendingUploads(),
      stagedUploads: (this._stageQueue || []).map((j) => ({ dest: j.dest, size: j.size || 0, attempts: j.attempts || 0, failed: !!j.failed, error: j.error || null, busy: !!j._busy })),
      transfersConcurrency: this.transfers.concurrency,
      transfersPaused: this.server ? this.server.isPaused() : false,
      playbackPriority: this.config.playbackPriority !== false,
      uploadHeld: this.server ? this.server.isUploadHeld() : false,
      ftp: this.ftpInfo(),
      s3: this.s3Info(),
    };
  }

  /**
   * Transferências mostradas na tela. Leituras pequenas (o Windows montando ícones/miniaturas e o
   * pré-carregador) ficam ocultas: só aparece download de verdade (cópia, abrir arquivo grande).
   */
  _atividadeVisivel() {
    if (!this.server) return [];
    const mini = this.miniaturas.atual ? this.miniaturas.atual.split('/').pop() : null;
    return [...this.server.active.values()].filter((a) => a.type !== 'baixando' || (a.name !== mini && a.done >= 8 * 1024 * 1024));
  }

  _newClient(session) {
    if (this.tg) this.tg.disconnect();
    const k = this._api();
    if (!k) throw new Error('App key not configured.');
    const lim = this._limitePrevias();
    this.tg = new TelegramStorage({ apiId: k.apiId, apiHash: k.apiHash, session: session === undefined ? this.config.session : session, log: this.log, cacheDir: lim > 0 ? path.join(this._pastaCache(), 'previas') : null });
    if (this.tg.previas) this.tg.previas.limite = lim * 1024 * 1024;
    this._carregarChave();
  }

  // ---------- Criptografia opcional dos arquivos ----------
  _carregarChave() {
    if (!this.tg) return;
    this.tg.chave = null;
    if (!this.config.chaveCifra) return;
    try {
      const k = Buffer.from(this.config.chaveCifra, 'base64');
      const cofre = this.index.meta.cifra;
      if (k.length === 32 && (!cofre || !cofre.id || cofre.id === cifra.idChave(k))) this.tg.chave = k;
    } catch {}
  }

  _cifraInfo() {
    const cofre = this.index.meta.cifra;
    const temChave = !!(this.tg && this.tg.chave);
    return { ligado: !!this.config.cifrar && temChave, existe: !!cofre, desbloqueada: temChave, precisaSenha: !!cofre && !temChave };
  }

  _guardarChave(k) {
    this.config.chaveCifra = k.toString('base64');
    if (this.tg) this.tg.chave = k;
  }

  /** Liga a criptografia dos próximos envios. 1ª vez cria a chave; depois só confere a senha. */
  async ligarCifra(senha) {
    if (!this.tg) throw new Error('Sign in to Telegram first.');
    await this.buscarMudancas().catch(() => {}); // outro PC pode já ter criado a chave
    let k;
    if (this.index.meta.cifra && this.tg.chave && !senha) k = this.tg.chave; // já desbloqueada neste PC
    else if (this.index.meta.cifra) k = cifra.abrirCofre(this.index.meta.cifra, senha);
    else {
      const r = cifra.criarCofre(senha);
      k = r.chave;
      this.index.meta.cifra = r.cofre;
      this.index.changed();
      this.log('Encryption key created. Keep the password: without it nobody can open the encrypted files.');
    }
    this._guardarChave(k);
    this.config.cifrar = true;
    this.saveConfig(this.config);
    this.log('Encryption on: the next uploaded files are encrypted.');
    this._emit();
    return this._cifraInfo();
  }

  desligarCifra() {
    this.config.cifrar = false;
    this.saveConfig(this.config);
    this.log('Encryption off for the next uploads (files already encrypted still open).');
    this._emit();
    return this._cifraInfo();
  }

  /** Outro computador: digita a senha para abrir os arquivos cifrados. */
  desbloquearCifra(senha) {
    if (!this.index.meta.cifra) throw new Error('No encrypted files in this account.');
    this._guardarChave(cifra.abrirCofre(this.index.meta.cifra, senha));
    this.saveConfig(this.config);
    this.log('Encryption password accepted: the encrypted files open on this computer now.');
    this._emit();
    return this._cifraInfo();
  }

  trocarSenhaCifra(atual, nova) {
    if (!this.index.meta.cifra) throw new Error('Encryption is not turned on yet.');
    const k = cifra.abrirCofre(this.index.meta.cifra, atual);
    this.index.meta.cifra = cifra.embrulhar(k, nova);
    this.index.changed();
    this._guardarChave(k);
    this.saveConfig(this.config);
    this.log('Encryption password changed.');
    this._emit();
    return this._cifraInfo();
  }

  /** Chave própria (avançado) tem prioridade; senão usa a embutida no app. */
  _api() {
    if (this.config.apiId && this.config.apiHash) return { apiId: this.config.apiId, apiHash: this.config.apiHash };
    return lerChaveEmbutida();
  }

  /** Which app key this install uses: one the user typed in, or the one embedded in the build. */
  apiKeySource() {
    if (this.config.apiId && this.config.apiHash) return { source: 'user', apiId: String(this.config.apiId) };
    const k = lerChaveEmbutida();
    return k ? { source: 'builtin', apiId: String(k.apiId) } : { source: 'none', apiId: null };
  }

  /**
   * Saves a user-supplied Telegram app key. The existing session was created with the old
   * key, so it is dropped: the next login uses the new one. Returns { apiId }.
   */
  async setApiKey(apiId, apiHash) {
    const id = String(apiId || '').trim();
    const hash = String(apiHash || '').trim().toLowerCase();
    if (!/^\d{5,12}$/.test(id)) throw new Error('api_id must be 5 to 12 digits.');
    if (!/^[0-9a-f]{32}$/.test(hash)) throw new Error('api_hash must be 32 hexadecimal characters (0-9, a-f).');
    const mudou = String(this.config.apiId || '') !== id || String(this.config.apiHash || '') !== hash;
    this.config.apiId = id;
    this.config.apiHash = hash;
    if (mudou && this.config.session) await this.logout();
    else { this.saveConfig(this.config); this._emit(); }
    return { apiId: id };
  }

  /** Goes back to the key embedded in this build (if any). Drops the session when it changes. */
  async clearApiKey() {
    if (!this.config.apiId && !this.config.apiHash) return true;
    delete this.config.apiId;
    delete this.config.apiHash;
    if (this.config.session) await this.logout();
    else { this.saveConfig(this.config); this._emit(); }
    return true;
  }

  // ---------- Login por QR Code ----------
  async startQr() {
    if (this._qrCancel) return; // já rodando
    if (this.status === 'reconectando') return; // ainda entrando com o login salvo
    const cancel = { cancelled: false };
    this._qrCancel = cancel;
    try {
      this._newClient('');
      await this.tg.connect();
      this.status = 'aguardando-qr';
      this._emit();
      const r = await this.tg.qrLogin(async (url, expires) => {
        if (cancel.cancelled) return;
        const dataUrl = await QRCode.toDataURL(url, { margin: 1, width: 320, color: { dark: '#04121a', light: '#ffffff' } });
        this.qr = { dataUrl, expires };
        this._emit();
      }, cancel);
      this.qr = null;
      if (r.needPassword) { this.status = 'aguardando-senha'; this._emit(); return r; }
      await this._afterLogin();
      return r;
    } catch (e) {
      this.qr = null;
      if (e.cancelled) return { cancelled: true };
      if (this.status === 'aguardando-qr') this.status = 'desconectado';
      this._emit();
      throw e;
    } finally {
      if (this._qrCancel === cancel) this._qrCancel = null;
    }
  }

  cancelQr() {
    const c = this._qrCancel;
    if (!c) return;
    c.cancelled = true;
    if (c.wake) c.wake();
    this._qrCancel = null;
    this.qr = null;
    if (this.status === 'aguardando-qr') this.status = 'desconectado';
    this._emit();
  }

  /**
   * Ao abrir o app: entra com o login salvo. Sem internet (PC acabou de ligar), tenta de novo sozinho
   * até conseguir. Só pede login de novo se o Telegram disser que a sessão foi encerrada.
   */
  async resume() {
    if (!this._api() || !this.config.session) { this.log(`No saved login (key: ${this._api() ? 'ok' : 'missing'}, session: ${this.config.session ? 'ok' : 'empty'}). Showing login.`); this.status = 'desconectado'; this._emit(); return false; }
    this.log('Signing in with the saved login...');
    this.status = 'reconectando';
    this._emit();
    for (let t = 0; this.status === 'reconectando'; t++) {
      try {
        this._newClient();
        await comTempo(this.tg.connect(), 25000);
        const r = await comTempo(this.tg.sessaoValida(), 25000);
        if (r === false) {
          this.log('Telegram ended this session (removed under Devices?). Sign in again.');
          this.config.session = ''; this.saveConfig(this.config);
          this.status = 'desconectado'; this._emit();
          return false;
        }
        if (this.status !== 'reconectando') return false;
        await this._afterLogin();
        return true;
      } catch (e) {
        if (this.status !== 'reconectando') return false;
        const seg = Math.min(5 * (t + 1), 30);
        this._semRede = true;
        this.log(`No connection to Telegram (${e.errorMessage || e.message}). Retrying in ${seg}s...`);
        this._emit();
        await new Promise((res) => { this._acordar = res; setTimeout(res, seg * 1000); });
      } finally { this._semRede = this.status === 'reconectando' && this._semRede; }
    }
    return false;
  }

  /** "Entrar com outra conta" enquanto reconecta. */
  pararReconexao() {
    if (this.status !== 'reconectando') return;
    this.status = 'desconectado';
    if (this._acordar) this._acordar();
    if (this.tg) this.tg.disconnect();
    this._emit();
  }

  async sendCode(phone) {
    phone = normalizaTelefone(phone);
    this.cancelQr();
    this._newClient('');
    await this.tg.connect();
    const r = await this.tg.sendCode(phone);
    this.status = 'aguardando-codigo';
    this.log('Code sent to', phone, r.viaApp ? '(in the Telegram app)' : '(by SMS)');
    this._emit();
    return r;
  }

  async signIn(code) {
    const r = await this.tg.signIn(code);
    if (r.needPassword) { this.status = 'aguardando-senha'; this._emit(); return r; }
    await this._afterLogin();
    return r;
  }

  async checkPassword(pw) {
    await this.tg.checkPassword(pw);
    await this._afterLogin();
    return { ok: true };
  }

  async _afterLogin() {
    this.qr = null;
    this.config.session = this.tg.sessionString();
    // com tempo limite: se o Telegram não responder (ex.: app fechado à força há pouco), tenta de novo
    this.user = await comTempo(this.tg.me(), 30000);
    this.log('Signed in as', this.user.name || this.user.phone);
    const ch = await comTempo(this.tg.ensureChannel(this.config.channel), 60000);
    if (ch.created) this.log('Private channel created:', ch.title);
    else this.log('Using channel:', ch.title || this.config.channel?.title);
    this.config.channel = { id: ch.id, hash: ch.hash, title: ch.title || this.config.channel?.title || 'TeleDrive' };
    this.saveConfig(this.config);
    await this._loadIndex(ch.created);
    this._carregarChave();
    if (this.index.meta.cifra && !this.tg.chave) this.log('This account has encrypted files: enter the password in Options > Encryption to open them on this computer.');
    this._definirSetupPendente();
    this.status = 'conectado';
    await this._startServer();
    this._iniciarTimers();
    this._emit();
    if (this.onLoggedIn) this.onLoggedIn();
  }

  async _loadIndex(fresh) {
    let hasLocal = false;
    const contaAtual = this.user && this.user.id ? String(this.user.id) : null;
    const contaAnterior = this.config.lastAccountId ? String(this.config.lastAccountId) : null;
    if (contaAtual && contaAnterior && contaAtual !== contaAnterior) {
      // A different Telegram account is signing in: never mix its drive with the previous one,
      // and forget the old channel's index message ids so they can never be deleted here.
      this._arquivarIndiceAnterior();
      this.config.lastBackupMsgId = null;
      this.config.indexBackupIds = [];
    } else {
      hasLocal = this.index.load();
      // Signing back into the same account: the safety copy made at sign-out may be newer than
      // the channel backup, so it wins over starting empty.
      if (!hasLocal && this._restaurarCopiaSeguranca()) hasLocal = true;
    }
    if (contaAtual && contaAtual !== contaAnterior) { this.config.lastAccountId = contaAtual; this.saveConfig(this.config); }
    if (fresh) { if (!hasLocal) this.index.saveNow(); return; }
    try {
      const remoto = await this.tg.findLatestIndex(hasLocal ? this.config.lastBackupMsgId : null);
      if (remoto && !remoto.igual) {
        if (!hasLocal) {
          this.index.fromJSON(remoto.data);
          this.index.saveNow();
          this._gravarBase(remoto.data);
          this.config.lastBackupMsgId = remoto.msgId;
          this.saveConfig(this.config);
          this.log(`Index restored from Telegram (${this.index.stats().files} files).`);
        } else this._aplicarRemoto(remoto);
      }
    } catch (e) { this.log('Could not read the index from the channel:', e.message); }
    migrarCategorias(this.index, this.log);
    this.log(`Index: ${this.index.stats().files} files, ${this.index.stats().dirs} folders.`);
  }

  /** Local safety copy of the index taken on sign-out (restored when the same account signs back in). */
  _copiaSegurancaIndice() {
    try {
      const src = path.join(this.dataDir, 'indice.json');
      if (!fs.existsSync(src)) return false;
      fs.mkdirSync(this.dataDir, { recursive: true });
      fs.copyFileSync(src, path.join(this.dataDir, 'indice-anterior.json'));
      const base = this._arqBase();
      if (fs.existsSync(base)) fs.copyFileSync(base, path.join(this.dataDir, 'indice-anterior-base.json'));
      return true;
    } catch { return false; }
  }

  _restaurarCopiaSeguranca() {
    const id = this.user && this.user.id ? String(this.user.id) : null;
    const de = this.config.copiaIndiceDe ? String(this.config.copiaIndiceDe) : null;
    if (!id || !de || id !== de) return false;
    const arq = path.join(this.dataDir, 'indice-anterior.json');
    if (!fs.existsSync(arq)) return false;
    try {
      const data = JSON.parse(fs.readFileSync(arq, 'utf8'));
      if (!data || typeof data !== 'object' || !Array.isArray(data.nodes)) return false;
      this.index.fromJSON(data);
      this.index.saveNow();
      const base = path.join(this.dataDir, 'indice-anterior-base.json');
      try { if (fs.existsSync(base)) fs.copyFileSync(base, this._arqBase()); } catch { }
      this.log(`Index restored from the local safety copy (${this.index.stats().files} files).`);
      return true;
    } catch { return false; }
  }

  /** Moves the previous account's index files aside so another account starts with a clean drive. */
  _arquivarIndiceAnterior() {
    try {
      const src = path.join(this.dataDir, 'indice.json');
      if (fs.existsSync(src)) fs.copyFileSync(src, path.join(this.dataDir, 'indice-outra-conta.json'));
      const base = this._arqBase();
      if (fs.existsSync(base)) fs.copyFileSync(base, path.join(this.dataDir, 'indice-outra-conta-base.json'));
      for (const f of [src, this._arqBase(), path.join(this.dataDir, 'indice.json.bak'), path.join(this.dataDir, 'indice.json.bak1')]) {
        try { fs.rmSync(f, { force: true }); } catch { }
      }
      this.index._reset();
      this.log('A different Telegram account signed in: the previous index was set aside (indice-outra-conta.json).');
    } catch { }
  }

  // ---------- First setup: ask what to sync before anything touches the drive ----------
  /**
   * A brand-new account (empty index, no chats or folders chosen) needs the setup screen.
   * A drive that already has files or choices is marked as set up and never asked again.
   */
  _definirSetupPendente() {
    const meta = this.index.meta || {};
    this._setupPendente = false;
    if (meta.setup && meta.setup.done) return false;
    const chats = Object.values(meta.sync?.chats || {});
    const pastas = Object.values(meta.pastas || {});
    if (chats.length || pastas.length || this.index.stats().files > 0) {
      meta.setup = { done: true, at: Date.now(), automatic: true };
      this.index.changed();
      return false;
    }
    this._setupPendente = true;
    return true;
  }

  get setupNeeded() { return !!this._setupPendente; }

  /**
   * What the setup screen offers: private channels created by the user (each becomes a drive
   * folder) and the chats whose files can be shown under \Telegram\<chat>. Nothing is changed here.
   */
  async listarSetup() {
    if (!this.tg || !this.tg.peer) throw new Error('Sign in to Telegram first.');
    const todas = await this.listarConversas();
    const pastas = [], conversas = [];
    for (const c of todas) {
      const base = { key: c.key, title: c.title, kind: c.kind, ref: c.ref, criador: !!c.criador, arquivado: !!c.arquivado };
      if (c.kind === 'canal' && c.criador && c.privado) {
        const path = '/' + nomeSeguro(c.title, 'Channel');
        pastas.push({ ...base, path, on: !c.excluido });
      } else {
        conversas.push({ ...base, pasta: c.pasta, on: !c.excluido && !!c.on });
      }
    }
    return { needed: !!this._setupPendente, pastas, conversas };
  }

  /** Saves the setup choice: unchecked Telegram folders are excluded (kept on Telegram) and the first import starts. */
  async concluirSetup({ pastas, conversas } = {}) {
    if (!this.tg || !this.tg.peer) throw new Error('Sign in to Telegram first.');
    const meta = this.index.meta;
    if (meta.setup && meta.setup.done) return this._syncInfo(); // already done (double click)
    meta.exclude = meta.exclude || {};
    for (const p of pastas || []) {
      if (!p || !p.ref) continue;
      const path = '/' + nomeSeguro(p.title, 'Channel');
      const k = keyOf(path);
      if (p.on) { if (meta.exclude[k]) meta.exclude[k] = { path, on: false, at: Date.now() }; }
      else meta.exclude[k] = { path, on: true, at: Date.now() };
    }
    this.salvarSync({ conversas: (conversas || []).filter((c) => c && c.key && c.ref).map((c) => ({ key: c.key, title: c.title, kind: c.kind, ref: c.ref, on: !!c.on })) });
    meta.setup = { done: true, at: Date.now() };
    this._setupPendente = false;
    this.index.changed();
    this.index.saveNow();
    const marcadas = Object.values(meta.sync?.chats || {}).filter((c) => c.on).length;
    const pastasOn = (pastas || []).filter((p) => p && p.ref && p.on).length;
    this.log(`Setup finished: ${pastasOn} Telegram folder(s) kept on the drive, ${marcadas} chat(s) selected. Syncing only reads Telegram: nothing is moved or deleted.`);
    this._emit();
    // Link the selected channels as folders, then bring the files in (background).
    this.cicloPastas(false).catch((e) => this.log('Folders:', e.errorMessage || e.message));
    if (marcadas) this.sincronizar().catch(() => {});
    return this._syncInfo();
  }

  // ---------- Vários computadores: o índice no canal é mesclado com o local ----------
  /**
   * Snapshot a local file into the drive as a NEW file. Streams it straight to Telegram with the
   * shared uploader (512 KB up-parts, 1.9 GB part split, encryption, folder channel) and records
   * it in the index, so it shows up on the mounted drive. Nothing on the drive is edited in place.
   */
  async backupFile(localPath, remotePath, onProgress) {
    if (!this.tg || !this.tg.peer) throw new Error('Sign in to Telegram first.');
    const st = await fs.promises.stat(localPath).catch(() => null);
    if (!st || !st.isFile()) throw new Error('Not a file: ' + localPath);
    if (!st.size) throw new Error('Refusing to back up an empty file.');
    const p = norm(remotePath);
    if (p === '/') throw new Error('The backup path must be a file below the root.');
    const chave = (this.config.cifrar && this.tg.chave) || null;
    let ref = null;
    try { ref = await this.pastas.canalPara(p); } catch { ref = null; }
    const r = await enviarArquivo({
      storage: this.tg, index: this.index, remotePath: p, localPath,
      ref, chave, partSize: PART_SIZE, onProgress,
    });
    this.log(`Backed up ${p} (${(r.size / 1048576).toFixed(1)} MB${chave ? ', encrypted' : ''}) to Telegram.`);
    return { path: p, size: r.size, parts: r.parts.length, msgIds: r.parts.map((x) => x.msgId) };
  }

  /** Files under a drive folder, newest first (for the Backup page). */
  listBackups(folder) {
    const dir = norm(folder || '/');
    const items = this.index.list(dir)
      .filter((n) => n.type === 'file')
      .map((n) => ({ path: n.path, size: n.size || 0, mtime: n.mtime || 0 }));
    items.sort((a, b) => b.mtime - a.mtime);
    return { folder: dir, items };
  }

  /** Download a file from the drive back to a local path (restoring a backup). Async file I/O. */
  async downloadFile(remotePath, localPath, onProgress) {
    if (!this.tg || !this.tg.peer) throw new Error('Sign in to Telegram first.');
    const p = norm(remotePath);
    const node = this.index.get(p);
    if (!node || node.type !== 'file') throw new Error('Not a file in the drive: ' + p);
    await fs.promises.mkdir(path.dirname(localPath), { recursive: true });
    const tmp = localPath + '.tmp';
    let fh = null;
    let written = 0;
    try {
      fh = await fs.promises.open(tmp, 'w');
      for (const part of node.parts || []) {
        for await (const buf of this.tg.readRange(part, 0, part.size - 1)) {
          let off = 0;
          while (off < buf.length) {
            const { bytesWritten } = await fh.write(buf, off, buf.length - off);
            if (!bytesWritten) throw new Error('Could not write to the destination file');
            off += bytesWritten;
          }
          written += buf.length;
          if (onProgress) onProgress(written);
        }
      }
      await fh.close(); fh = null;
      await fs.promises.rename(tmp, localPath);
    } catch (e) {
      if (fh) { try { await fh.close(); } catch { /* ignore */ } }
      await fs.promises.rm(tmp, { force: true }).catch(() => {});
      throw e;
    }
    return { path: p, size: written, local: localPath };
  }

  /** Keep only the newest `keep` files named <base>-<digits><ext> in a folder. */
  async retainBackups(folder, base, ext, keep) {
    keep = Number(keep) || 0;
    if (keep <= 0) return { removed: 0 };
    const dir = norm(folder || '/');
    const esc = (s) => String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const re = new RegExp('^' + esc(base) + '-\\d{8,20}' + esc(ext) + '$');
    const files = this.index.list(dir)
      .filter((n) => n.type === 'file' && re.test(path.posix.basename(n.path)))
      .sort((a, b) => (b.mtime || 0) - (a.mtime || 0));
    const remove = files.slice(keep);
    if (!remove.length) return { removed: 0 };
    const ids = [];
    for (const f of remove) {
      for (const part of f.parts || []) ids.push(part.msgId);
      this.index.remove(f.path);
    }
    this.index.saveNow();
    this.index.changed();
    try { await this.tg.deleteMessages(ids, null); } catch { /* messages may already be gone */ }
    return { removed: remove.length };
  }

  _arqBase() { return path.join(this.dataDir, 'indice-base.json'); }
  _lerBase() { try { return JSON.parse(fs.readFileSync(this._arqBase(), 'utf8')); } catch { return null; } }
  _gravarBase(json) { try { fs.writeFileSync(this._arqBase(), JSON.stringify(json)); } catch {} }

  /** Junta o índice que outro computador salvou no canal com o deste computador. */
  _aplicarRemoto(remoto) {
    if (this.config.lastBackupMsgId && remoto.msgId <= this.config.lastBackupMsgId) return;
    const base = this._lerBase();
    const revRem = Number(remoto.data && remoto.data.rev) || 0;
    const revBase = Number(base && base.rev) || 0;
    if (base && revRem > 0 && revRem <= revBase) {
      // An outdated snapshot from another device (for example a client that kept an old index in
      // memory). Merging it would treat everything added since as deleted here.
      this.config.lastBackupMsgId = Math.max(Number(this.config.lastBackupMsgId) || 0, remoto.msgId);
      this.saveConfig(this.config);
      this.log(`Ignored an older index from another device (rev ${revRem} <= rev ${revBase}).`);
      this._emit();
      return;
    }
    const { json, igualAoRemoto } = mesclarIndices(base, this.index.toJSON(), remoto.data);
    const antes = this.index.stats().files;
    // Merge only changes the drive index. Messages on Telegram are never deleted here: they belong
    // to the files and may still be needed to read them.
    this.index.fromJSON(json);
    this.index.saveNow();
    this._gravarBase(remoto.data);
    this.config.lastBackupMsgId = remoto.msgId;
    this.saveConfig(this.config);
    if (!igualAoRemoto) this.index.changed(); // envia a versão juntada
    this._carregarChave();
    const depois = this.index.stats().files;
    this.log(`Changes from another computer applied (${depois - antes >= 0 ? '+' : ''}${depois - antes} files).`);
    this._emit();
  }

  _serial(fn) {
    const r = (this._fila || Promise.resolve()).then(fn, fn);
    this._fila = r.catch(() => {});
    return r;
  }

  /** Folder-channel work has its own queue so a slow folder check never delays chat sync/backup. */
  _serialPastas(fn) {
    const r = (this._filaPastas || Promise.resolve()).then(fn, fn);
    this._filaPastas = r.catch(() => {});
    return r;
  }

  /** Procura no canal um índice mais novo salvo por outro computador. */
  buscarMudancas() {
    return this._serial(async () => {
      if (!this.tg || !this.tg.peer) return false;
      const remoto = await this.tg.findLatestIndex(this.config.lastBackupMsgId);
      this._ultimaBusca = Date.now();
      if (!remoto || remoto.igual) { this._emit(); return false; }
      this._aplicarRemoto(remoto);
      return true;
    });
  }

  // ---------- Sincronização com as conversas do Telegram ----------
  _syncInfo() {
    const sy = this.index.meta.sync || {};
    const chats = Object.values(sy.chats || {});
    return {
      rodando: !!this._sync || !!this._recuperando, progresso: this._syncProg || this._recupProg || null, ultimo: sy.ultimo || null,
      recuperando: !!this._recuperando,
      marcadas: chats.filter((c) => c.on && !estaExcluido(this.index, pastaDaConversa(c))).length, auto: this.config.syncAuto !== false, ultimaBusca: this._ultimaBusca || null,
      modo: this.config.syncModo === 'horario' ? 'horario' : 'intervalo', intervaloMin: this._intervaloSync(), horario: this.config.syncHorario || '03:00',
      proxima: this._proximaSync(),
      setupNeeded: !!this._setupPendente,
      pastas: this.pastas.lista(),
      exclude: Object.values(this.index.meta.exclude || {}).filter((e) => e && e.on !== false).map((e) => ({ path: e.path })),
      deletar: this._deleteCfg(),
      lixeira: this.lixeiraInfo(),
    };
  }

  async listarConversas() {
    if (!this.tg) throw new Error('Sign in to Telegram first.');
    const pastaIds = new Set(Object.values(this.index.meta.pastas || {}).map((e) => String(e.ref.id)));
    const lixId = this.index.meta.lixeira?.ref?.id ? String(this.index.meta.lixeira.ref.id) : null;
    const lista = (await this.tg.listarConversas()).filter((c) => !(c.ref.type === 'channel' && (pastaIds.has(String(c.ref.id)) || (lixId && String(c.ref.id) === lixId))));
    const salvas = this.index.meta.sync?.chats;
    for (const c of lista) {
      const s = salvas?.[c.key];
      c.pasta = pastaDaConversa(c);
      c.excluido = estaExcluido(this.index, c.pasta);
      c.on = c.excluido ? false : (s ? !!s.on : (!salvas && (c.kind === 'salvas' || c.criador))); // 1ª vez: Mensagens Salvas + o que é seu
      c.jaSincronizada = !!(s && s.lastId);
    }
    return lista;
  }

  /** Excludes a folder from the drive: removes it from the index (files stay on Telegram) and stops syncing it. */
  excluirCaminho(p) {
    const alvo = norm(String(p || '').trim());
    if (!alvo || alvo === '/') throw new Error('Choose a folder to exclude.');
    if (keyOf(alvo) === keyOf(PASTA_RAIZ)) throw new Error('The Telegram folder itself cannot be excluded.');
    const meta = this.index.meta;
    meta.exclude = meta.exclude || {};
    meta.exclude[keyOf(alvo)] = { path: alvo, on: true, at: Date.now() };
    for (const e of Object.values(meta.pastas || {})) {
      if (keyOf(e.path) === keyOf(alvo) && !e.off) { e.off = true; e.at = Date.now(); }
    }
    let tinha = false;
    if (this.index.get(alvo)) { this.index.remove(alvo); tinha = true; }
    this.index.changed();
    this.log(`Folder ${alvo} excluded from the drive${tinha ? ' (removed from the drive)' : ''}. Its files stay on Telegram and nothing new is synced.`);
    this._emit();
    return this._syncInfo();
  }

  /** Removes an exclusion: clears the tombstones and rewinds the chat/folder cursors so the files come back. */
  incluirCaminho(p) {
    const alvo = norm(String(p || '').trim());
    const k = keyOf(alvo);
    const meta = this.index.meta;
    if (meta.exclude && meta.exclude[k]) meta.exclude[k] = { path: alvo, on: false, at: Date.now() };
    this.index.clearTombstonesPrefix(alvo);
    let chat = false;
    for (const c of Object.values(meta.sync?.chats || {})) {
      if (keyOf(pastaDaConversa(c)) === k) { c.lastId = 0; c.at = Date.now(); chat = true; }
    }
    for (const e of Object.values(meta.pastas || {})) {
      if (keyOf(e.path) === k && e.off) { e.off = false; e.lastId = 0; e.at = Date.now(); }
    }
    this.index.changed();
    this.log(`Folder ${alvo} included again: the files come back from Telegram.`);
    this._emit();
    this.cicloPastas(false).catch(() => {});
    if (chat) this.sincronizar().catch(() => {});
    return this._syncInfo();
  }

  // ---------- Deleting files: drive only / Telegram recycle bin / permanently on Telegram ----------
  _deleteCfg() {
    const d = this.index.meta.deletar || {};
    return { modo: ['keep', 'lixeira', 'telegram'].includes(d.modo) ? d.modo : 'keep', retencao: Number(d.retencao) || 0 };
  }

  setDeleteConfig({ modo, retencao } = {}) {
    const cur = this._deleteCfg();
    const novo = { modo: cur.modo, retencao: cur.retencao, at: Date.now() };
    if (modo !== undefined) novo.modo = ['keep', 'lixeira', 'telegram'].includes(modo) ? modo : 'keep';
    if (retencao !== undefined) {
      const r = Number(retencao) || 0;
      novo.retencao = r === 0 ? 0 : Math.max(60 * 1000, Math.min(10 * 365 * 24 * 3600 * 1000, r));
    }
    this.index.meta.deletar = novo;
    this.index.changed();
    const horas = novo.retencao ? Math.round(novo.retencao / 3600000) : 0;
    this.log(`Deleting files: ${novo.modo === 'keep' ? 'remove from drive only (keep on Telegram)' : novo.modo === 'lixeira' ? `move to the Telegram recycle bin (kept ${horas ? horas + ' h' : 'forever'})` : 'delete permanently from Telegram too'}.`);
    this._emit();
    return this._syncInfo();
  }

  _lixeiraMeta(ref) {
    const m = this.index.meta;
    if (!m.lixeira || typeof m.lixeira !== 'object') m.lixeira = { ref: ref || null, itens: {}, limpos: {} };
    if (ref) m.lixeira.ref = ref;
    if (!m.lixeira.itens) m.lixeira.itens = {};
    if (!m.lixeira.limpos) m.lixeira.limpos = {};
    return m.lixeira;
  }

  lixeiraInfo() {
    const lix = this.index.meta.lixeira;
    const itens = Object.values(lix?.itens || {}).map((it) => ({
      id: it.id, path: it.path, size: it.size || 0, deletedAt: it.deletedAt || 0, expiresAt: it.expiresAt || 0, partes: (it.parts || []).length,
    })).sort((a, b) => (b.deletedAt || 0) - (a.deletedAt || 0));
    return { ref: lix?.ref || null, itens };
  }

  async _lixeiraCanal() {
    const atual = this.index.meta.lixeira?.ref || null;
    const r = await this.tg.ensureRecycleChannel(atual);
    const ref = { type: 'channel', id: String(r.id), hash: String(r.hash) };
    this._lixeiraMeta(ref);
    if (r.created) this.log(`Created the private channel "${r.title}" to keep deleted files.`);
    else if (!atual || String(atual.id) !== ref.id) this.index.changed();
    return ref;
  }

  /** Deletes the parts from Telegram regardless of the chat (used by the "delete permanently" mode). */
  async apagarDoTelegram(parts) {
    if (!this.tg || !this.tg.peer || !parts || !parts.length) return;
    const usados = this.index.usedTags();
    const grupos = new Map();
    for (const pt of parts) {
      if (!pt || !Number.isInteger(pt.msgId)) continue;
      if (usados.has(tagParte(pt))) continue; // another file still uses this message
      const k = pt.chat ? JSON.stringify(pt.chat) : '';
      if (!grupos.has(k)) grupos.set(k, new Set());
      grupos.get(k).add(pt.msgId);
    }
    let ok = 0, falhas = 0;
    for (const [k, ids] of grupos) {
      const ref = k ? JSON.parse(k) : null;
      try { await this.tg.deleteMessages([...ids], ref); ok += ids.size; }
      catch (e) { falhas += ids.size; this.log(`Could not delete ${ids.size} message(s) on Telegram: ${e.errorMessage || e.message}`); }
    }
    if (ok || falhas) this.log(`Permanently deleted ${ok} message(s) from Telegram${falhas ? ` (${falhas} could not be deleted)` : ''}.`);
  }

  /** Moves the removed parts to the private recycle-bin channel on Telegram and removes the originals. */
  async moverParaLixeira(origem, parts) {
    if (!this.tg || !this.tg.peer) { this.log('Recycle bin needs Telegram: file removed from the drive only.'); return; }
    const usados = this.index.usedTags();
    const vistos = new Set();
    const unicos = [];
    for (const pt of parts || []) {
      if (!pt || !Number.isInteger(pt.msgId)) continue;
      const t = tagParte(pt);
      if (vistos.has(t) || usados.has(t)) continue;
      vistos.add(t); unicos.push(pt);
    }
    if (!unicos.length) return;
    let ref;
    try { ref = await this._lixeiraCanal(); }
    catch (e) { this.log('Could not open the Telegram recycle bin (file removed from the drive only):', e.errorMessage || e.message); return; }
    const grupos = new Map();
    for (const pt of unicos) {
      const k = pt.chat ? JSON.stringify(pt.chat) : '';
      if (!grupos.has(k)) grupos.set(k, []);
      grupos.get(k).push(pt);
    }
    const novas = []; // {part, de, idOriginal}
    for (const [k, lista] of grupos) {
      const de = k ? JSON.parse(k) : null;
      for (let a = 0; a < lista.length; a += 100) {
        const lote = lista.slice(a, a + 100);
        let novos;
        try { novos = await this.tg.encaminhar(de, lote.map((x) => x.msgId), ref); }
        catch (e) { this.log(`Could not move ${lote.length} file(s) to the recycle bin: ${e.errorMessage || e.message}`); continue; }
        lote.forEach((pt, i) => {
          if (!novos[i]) return;
          const np = { msgId: novos[i], size: pt.size || 0, chat: ref, dono: true };
          if (pt.thumb) np.thumb = pt.thumb;
          if (pt.cx) np.cx = pt.cx;
          novas.push({ part: np, de, idOriginal: pt.msgId });
        });
      }
    }
    if (!novas.length) {
      this.log(`Could not move ${origem} to the recycle bin: the file was removed from the drive only.`);
      return;
    }
    // delete the originals (best effort: if a chat does not allow it, the copy in the bin is still there)
    const porOrigem = new Map();
    for (const x of novas) {
      const k = x.de ? JSON.stringify(x.de) : '';
      if (!porOrigem.has(k)) porOrigem.set(k, { ref: x.de, ids: new Set() });
      porOrigem.get(k).ids.add(x.idOriginal);
    }
    for (const { ref: de, ids } of porOrigem.values()) {
      try { await this.tg.deleteMessages([...ids], de); }
      catch (e) { this.log(`The original message(s) could not be removed from where they were (${e.errorMessage || e.message}); the recycle bin copy is kept.`); }
    }
    const now = Date.now();
    const { retencao } = this._deleteCfg();
    const lix = this._lixeiraMeta(ref);
    const item = {
      id: 'l' + now.toString(36) + crypto.randomBytes(3).toString('hex'),
      path: norm(origem), size: novas.reduce((a, x) => a + (x.part.size || 0), 0),
      deletedAt: now, expiresAt: retencao ? now + retencao : 0,
      parts: novas.map((x) => x.part),
    };
    lix.itens[item.id] = item;
    this.index.changed();
    this.log(`Moved to the Telegram recycle bin: ${item.path}${retencao ? ` (kept until ${new Date(item.expiresAt).toLocaleString()})` : ' (kept until you delete it)'}.`);
  }

  async _apagarItensLixeira(itens, lix) {
    const grupos = new Map();
    for (const it of itens) {
      for (const pt of it.parts || []) {
        if (!pt || !Number.isInteger(pt.msgId)) continue;
        const k = pt.chat ? JSON.stringify(pt.chat) : '';
        if (!grupos.has(k)) grupos.set(k, new Set());
        grupos.get(k).add(pt.msgId);
      }
    }
    for (const [k, ids] of grupos) {
      try { await this.tg.deleteMessages([...ids], k ? JSON.parse(k) : null); }
      catch (e) { this.log(`Could not delete ${ids.size} recycle bin message(s) on Telegram: ${e.errorMessage || e.message}`); }
    }
    const now = Date.now();
    for (const it of itens) { delete lix.itens[it.id]; lix.limpos[it.id] = now; }
    this.index.changed();
  }

  async restaurarLixeira(id) {
    const lix = this.index.meta.lixeira;
    const item = lix && lix.itens && lix.itens[id];
    if (!item) throw new Error('Item not found in the recycle bin.');
    if (!this.tg || !this.tg.peer) throw new Error('Sign in to Telegram first.');
    const pai = parentOf(item.path);
    const noPai = this.index.get(pai);
    if (noPai && noPai.type !== 'dir') throw new Error(`Cannot restore: ${pai} is a file.`);
    this.index.mkdirp(pai, true);
    const p = caminhoLivre(this.index, item.path);
    this.index.putFile(p, { size: item.size || 0, parts: item.parts || [], mtime: item.deletedAt || Date.now() });
    delete lix.itens[id];
    lix.limpos[id] = Date.now();
    this.index.changed();
    this.log(`Restored from the recycle bin: ${p}.`);
    this._emit();
    return { path: p, sync: this._syncInfo() };
  }

  async apagarLixeira(id) {
    const lix = this.index.meta.lixeira;
    const item = lix && lix.itens && lix.itens[id];
    if (!item) return false;
    await this._apagarItensLixeira([item], lix);
    this.log(`Deleted permanently from Telegram (recycle bin): ${item.path}.`);
    this._emit();
    return true;
  }

  async esvaziarLixeira() {
    const lix = this.index.meta.lixeira;
    const itens = Object.values(lix?.itens || {});
    if (!itens.length) return 0;
    await this._apagarItensLixeira(itens, lix);
    this.log(`Recycle bin emptied: ${itens.length} item(s) permanently deleted from Telegram.`);
    this._emit();
    return itens.length;
  }

  /** Auto purge: recycled items whose keep time ended are deleted from Telegram. */
  async limparLixeira() {
    const lix = this.index.meta.lixeira;
    if (!lix || !lix.itens || !Object.keys(lix.itens).length) return 0;
    const now = Date.now();
    const vencidos = Object.values(lix.itens).filter((it) => it.expiresAt && it.expiresAt <= now);
    if (!vencidos.length) return 0;
    await this._apagarItensLixeira(vencidos, lix);
    this.log(`Recycle bin: ${vencidos.length} expired item(s) permanently deleted from Telegram.`);
    this._emit();
    return vencidos.length;
  }

  /** Applies the configured delete mode to a path removed from the drive. */
  async _aoApagar(p, removed, manter, arquivos) {
    const { modo } = this._deleteCfg();
    if (modo === 'telegram') { await this.apagarDoTelegram(removed || []); return; }
    if (modo === 'lixeira') {
      const lista = arquivos && arquivos.length ? arquivos : [{ path: p, parts: removed || [] }];
      for (const f of lista) { if (!f.parts || !f.parts.length) continue; await this.moverParaLixeira(f.path, f.parts); }
      return;
    }
    // 'keep' (the default): only the drive list changes. Nothing is deleted on Telegram here, so a
    // delete from the drive can never destroy the user's files; permanent removal needs the
    // explicit "Delete permanently from Telegram too" mode (or the recycle bin).
  }

  /** Deletes a path from the drive using the same rules as the mounted drive (used by the in-app transfer list). */
  async apagarCaminho(p) {
    const alvo = norm(p);
    const arquivos = this.index.filesUnder(alvo);
    const manter = this.pastas.antesDeApagar(alvo);
    const removed = this.index.remove(alvo);
    await this._aoApagar(alvo, removed, manter, arquivos);
    this.index.changed();
    this._emit();
    return true;
  }

  _intervaloSync() { return Math.max(5, Math.min(24 * 60, Number(this.config.syncIntervaloMin) || 15)); }

  /** Quando será a próxima sincronização automática (ms), ou null se desligada. */
  _proximaSync() {
    if (this.config.syncAuto === false) return null;
    // Base the next run on when the last one finished (not when it started): a long sync never
    // makes the next one fire immediately, so the drive does not look like it syncs all the time.
    const ultimo = Math.max(Number(this.index.meta.sync?.ultimo) || 0, Number(this._syncFim) || 0);
    if (this.config.syncModo === 'horario') {
      const [h, m] = String(this.config.syncHorario || '03:00').split(':').map(Number);
      const hoje = new Date(); hoje.setHours(h || 0, m || 0, 0, 0);
      let alvo = hoje.getTime();
      if (ultimo >= alvo || Date.now() - alvo > 6 * 3600 * 1000) alvo += 24 * 3600 * 1000; // já feita hoje (ou muito atrasada: amanhã)
      return alvo;
    }
    return Math.max(ultimo + this._intervaloSync() * 60 * 1000, this._inicioTimers ? this._inicioTimers + 20 * 1000 : 0);
  }

  salvarSync({ conversas, auto, modo, intervaloMin, horario }) {
    if (modo !== undefined) this.config.syncModo = modo === 'horario' ? 'horario' : 'intervalo';
    if (intervaloMin !== undefined) this.config.syncIntervaloMin = Math.max(5, Math.min(24 * 60, Number(intervaloMin) || 15));
    if (horario !== undefined && /^\d{1,2}:\d{2}$/.test(String(horario))) this.config.syncHorario = String(horario).padStart(5, '0');
    if (modo !== undefined || intervaloMin !== undefined || horario !== undefined) this.saveConfig(this.config);
    const meta = this.index.meta;
    meta.sync = meta.sync || {};
    meta.sync.chats = meta.sync.chats || {};
    for (const c of conversas || []) {
      const old = meta.sync.chats[c.key];
      if (old && !!old.on === !!c.on && old.title === c.title) continue;
      if (!old && !c.on) continue;
      meta.sync.chats[c.key] = { ...(old || {}), key: c.key, title: c.title, kind: c.kind, ref: c.ref, on: !!c.on, at: Date.now() };
    }
    if (auto !== undefined) { this.config.syncAuto = !!auto; this.saveConfig(this.config); }
    this.index.changed();
    return this._syncInfo();
  }

  /**
   * Deep scan: brings into the drive every file still stored on Telegram that is missing from the
   * index — folder channels (all messages, not only after the saved cursor), files left in the
   * main channel and new media in every saved chat (even unchecked ones). Nothing is re-uploaded.
   */
  async recuperarTudo() {
    if (!this.tg || !this.tg.peer) throw new Error('Sign in to Telegram first.');
    if (this._recuperando || this._sync) return 0;
    this._recuperando = true;
    try {
      await this.buscarMudancas().catch(() => {});
      this.log('Deep scan of Telegram started...');
      this._emit();
      const nPastas = await this.pastas.importar({ recomecar: true });
      const nMain = await recuperarCanalPrincipal(this.tg, this.index, this.log);
      const chats = Object.values(this.index.meta.sync?.chats || {});
      const nChats = await importarConversas(this.tg, this.index, chats, {
        log: this.log,
        progresso: (pr) => { this._recupProg = pr; this._emit(); },
        cancelado: () => this._parando,
      });
      this.index.changed();
      this.index.saveNow();
      const total = nPastas + nMain + nChats;
      this.log(`Deep scan finished: ${total} file(s) added (${nPastas} folder channel, ${nMain} main channel, ${nChats} chats).`);
      this.cicloPastas(false).catch(() => {});
      return total;
    } catch (e) {
      this.log('Deep scan failed:', e.errorMessage || e.message);
      throw e;
    } finally {
      this._recuperando = false; this._recupProg = null; this._emit();
    }
  }

  /** Traz para a unidade os arquivos novos das conversas marcadas. */
  sincronizar() {
    if (this._sync) return this._sync;
    this._sync = (async () => {
      try {
        await this.buscarMudancas().catch((e) => this.log('Could not check for changes:', e.message));
        const chats = Object.values(this.index.meta.sync?.chats || {}).filter((c) => c.on);
        if (!chats.length) { this.index.meta.sync = this.index.meta.sync || {}; this.index.meta.sync.ultimo = Date.now(); this.index.changed(); return 0; }
        this.log(`Syncing ${chats.length} chat(s)...`);
        this._emit();
        const n = await importarConversas(this.tg, this.index, chats, {
          log: this.log,
          progresso: (pr) => { this._syncProg = pr; this._emit(); },
          cancelado: () => this._parando,
        });
        this.index.meta.sync.ultimo = Date.now();
        this.index.changed();
        this.log(`Sync finished: ${n} new file(s) in the drive (Telegram folder).`);
        // Folder channels (private channels) are refreshed in the background: they are not part of
        // the visible chat sync and must never keep the "Syncing..." status running for minutes.
        this.cicloPastas(false).catch((e) => this.log('Folders:', e.errorMessage || e.message));
        return n;
      } catch (e) {
        this.log('Sync failed:', e.errorMessage || e.message);
        throw e;
      } finally { this._syncFim = Date.now(); this._sync = null; this._syncProg = null; this._emit(); }
    })();
    return this._sync;
  }

  _iniciarTimers() {
    this._pararTimers();
    this._parando = false;
    this._tBusca = setInterval(() => { if (!this._sync) this.buscarMudancas().catch((e) => this.log('Change check failed:', e.message)); }, 60 * 1000);
    // sincronização automática: a cada X minutos ou todo dia num horário (Sincronizar > agenda)
    this._inicioTimers = Date.now();
    const auto = () => {
      const prox = this._proximaSync();
      if (prox === null || Date.now() < prox || this._sync || !this._syncInfo().marcadas) return;
      this.sincronizar().catch(() => {});
    };
    this._tSync = setInterval(auto, 30 * 1000);
    this._tSync1 = setTimeout(auto, 21 * 1000);
    const pastas = () => { if (!this._sync) this.cicloPastas(false).catch((e) => this.log('Folders:', e.errorMessage || e.message)); };
    this._tPastas = setInterval(pastas, 2 * 60 * 1000);
    this._tPastas1 = setTimeout(pastas, 10 * 1000);
    // Checking every file against Telegram is slow on big drives: run it in the background
    // (own timer, outside the folder/sync queue), never as part of the visible Sync status.
    this._tReconcil = setInterval(() => { this.reconciliarApagados().catch(() => {}); }, 30 * 60 * 1000);
    this._tReconcil1 = setTimeout(() => { this.reconciliarApagados().catch(() => {}); }, 5 * 60 * 1000);
    // recycle bin: remove expired items from Telegram (own timer, never blocks the drive)
    this._tLixeira = setInterval(() => { this.limparLixeira().catch((e) => this.log('Recycle bin:', e.errorMessage || e.message)); }, 15 * 60 * 1000);
    this._tLixeira1 = setTimeout(() => { this.limparLixeira().catch((e) => this.log('Recycle bin:', e.errorMessage || e.message)); }, 30 * 1000);
  }

  /** Pastas = canais: cria canais de pastas novas, detecta canais novos, traz o que chegou nos canais. */
  cicloPastas(completo) {
    if (this._setupPendente) return Promise.resolve(); // first setup chooses which Telegram folders to keep
    if (this._pastasRodando) return Promise.resolve();
    this._pastasRodando = true;
    const t0 = Date.now();
    return this._serialPastas(async () => {
      if (!this.tg || !this.tg.peer) return;
      const meta = this.index.meta;
      if (!meta.pastasMigradas) { // versões antigas: as pastas que já existiam também ganham canal
        for (const n of this.index.list('/')) if (n.type === 'dir') { const t = this.pastas.topo(n.path); if (t) this.pastas.pendentes.add(t); }
        meta.pastasMigradas = true;
        this.index.changed();
      }
      await this.pastas.processarPendentes();
      await this.pastas.detectar();
      this.pastas.repararPartes();
      await this.pastas.importar();
      const seg = Math.round((Date.now() - t0) / 1000);
      if (seg >= 10) this.log(`Folder check took ${seg} s.`);
      this._emit();
    }).finally(() => { this._pastasRodando = false; });
  }

  /** Slow background check: removes files deleted on Telegram from folder/main channels. */
  async reconciliarApagados() {
    if (this._reconciliando || !this.tg || !this.tg.peer) return;
    this._reconciliando = true;
    const t0 = Date.now();
    try {
      await this.pastas.verificarApagados();
      // Only the index entry is dropped when a Telegram message is gone; no other message of the
      // drive is touched here (a multi-part file must never lose its remaining parts).
      await reconciliarMensagensPrincipal(this.tg, this.index, this.log);
      const seg = Math.round((Date.now() - t0) / 1000);
      if (seg >= 20) this.log(`Deleted-files check took ${seg} s.`);
    } catch (e) {
      this.log('Deleted-files check failed:', e.errorMessage || e.message);
    } finally {
      this._reconciliando = false;
      this._emit();
    }
  }

  esquecerPasta(chave) {
    const r = this.pastas.esquecer(chave);
    this._emit();
    return this._syncInfo();
  }

  reativarPasta(chave) {
    const e = this.pastas.reativar(chave);
    this.log(`Folder ${e.path} back in the drive (channel "${e.title}").`);
    this.cicloPastas(false).catch(() => {});
    return this._syncInfo();
  }

  /** Apaga do Telegram as mensagens que nenhum arquivo usa mais (só nos canais do TeleDisco). */
  async apagarOrfas(partes) { if (this.server && partes && partes.length) await this.server._deleteOrphans(partes); }

  _pararTimers() {
    this._parando = true;
    clearInterval(this._tBusca); clearInterval(this._tSync); clearTimeout(this._tSync1); clearInterval(this._tPastas); clearTimeout(this._tPastas1);
    clearInterval(this._tReconcil); clearTimeout(this._tReconcil1);
    clearInterval(this._tLixeira); clearTimeout(this._tLixeira1);
  }

  async _startServer() {
    if (this.server) return;
    this.token = crypto.randomBytes(24).toString('hex');
    const pa = this.pastas;
    this.server = new DriveServer({
      index: this.index, storage: this.tg, token: this.token, log: this.log, onActivity: () => this._emit(),
      playbackPriority: this.config.playbackPriority !== false,
      ganchos: { chaveCifra: () => (this.config.cifrar && this.tg && this.tg.chave) || null, podeAbrirCifrado: () => !!(this.tg && this.tg.chave), canalPara: (p) => pa.canalPara(p), aoCriarPasta: (p) => pa.aoCriarPasta(p), aoMover: (a, b, c) => pa.aoMover(a, b, c), antesDeApagar: (p) => pa.antesDeApagar(p), aoApagar: async (p, removed, manter, arquivos) => { try { await this._aoApagar(p, removed, manter, arquivos); } catch (e) { this.log('Delete:', e.errorMessage || e.message); } }, aoListar: (arqs) => { if (this.tg) this.tg.preaquecer(arqs); this.miniaturas.priorizar(arqs); } },
    });
    await this.server.listen(0);
    this.log('Local server ready on port', this.server.port);
    if (this.ftp) this.ftp.setDav(this.server.port, this.token);
    else if (this.config.ftpEnabled) this.startFtp().catch(() => {});
    this._retomarStaged();
    this._retomarCacheSujo();
    if (this.config.s3Enabled) this.startS3().catch(() => {});
  }

  async mount(letter) {
    if (!this.server) throw new Error('Sign in to Telegram first.');
    if (this.mounter.letter) return this.state();
    if (letter) { this.config.letter = letter; this.saveConfig(this.config); }
    else {
      // automático: usa a letra salva (padrão T) ou a primeira livre a partir do fim
      const livres = await freeLetters();
      const pref = this.config.letter || 'T';
      if (!livres.includes(pref) && livres.length) { this.config.letter = livres.includes('T') ? 'T' : livres[livres.length - 1]; this.saveConfig(this.config); }
    }
    const r = await this.mounter.mount({ letter: this.config.letter || 'T', port: this.server.port, token: this.token, label: 'TeleDrive', cacheSizeGB: this.config.cacheSizeGB, comCache: this.config.modoEnvio === 'cache', resumeUploads: this.config.modoEnvio === 'resume', transfers: this.config.transfersConcurrency || 2 });
    this.status = 'montado';
    if (r.mode === 'rclone' && this.config.miniaturas !== false) this.miniaturas.iniciar();
    // Clean old caches BEFORE resuming them: the cleanup keeps folders that still have
    // dirty uploads, and resuming marks them clean (so doing it first would delete the source).
    await this._limpiarDisco(r.mode === 'rclone' && (this.config.modoEnvio === 'cache' || this.config.modoEnvio === 'resume'));
    this._retomarCacheSujo();
    this.log(`Drive ${r.letter}: mounted (${r.mode === 'rclone' ? 'full mode' : 'native mode'}).`);
    this._emit();
    return this.state();
  }

  /** Libera espaço: caches antigos do rclone e arquivos temporários de versões anteriores. */
  async _limpiarDisco(emUso) {
    try {
      // no modo com cache, a pasta da montagem atual é a mais nova: mantém só ela
      let manter = null;
      if (emUso) {
        const d = path.join(this.mounter.cacheDir, 'vfs');
        const ps = await fs.promises.readdir(d).catch(() => []);
        let maior = 0;
        for (const p of ps) { const st = await fs.promises.stat(path.join(d, p)).catch(() => null); if (st && st.mtimeMs > maior) { maior = st.mtimeMs; manter = p; } }
      }
      const dirs = new Set([path.join(this.mounter.cacheDir), path.join(this.dataDir, 'cache')]);
      const protegidos = new Set((this._stageQueue || []).map((j) => j && j.temp).filter(Boolean).map((f) => path.resolve(f)));
      let total = { apagados: 0, bytes: 0, mantidas: 0 };
      for (const d of dirs) { const r = await limparCacheAntigo(d, manter, protegidos); total.apagados += r.apagados; total.bytes += r.bytes; total.mantidas += r.mantidas; }
      if (total.apagados) this.log(`Disk space freed: ${(total.bytes / 1073741824).toFixed(1)} GB of old cache deleted.`);
      if (total.mantidas) this.log(`${total.mantidas} old cache folder(s) have unfinished uploads; kept on disk.`);
      await fs.promises.rm(path.join(this.dataDir, 'temp'), { recursive: true, force: true }).catch(() => {});
    } catch (e) { this.log('Could not clean the old cache:', e.message); }
  }

  async unmount() {
    this.miniaturas.parar();
    await this.mounter.unmount();
    if (this.status === 'montado') this.status = 'conectado';
    this.log('Drive unmounted.');
    this._emit();
  }

  async limparPrevias() {
    if (this.tg && this.tg.previas) await this.tg.previas.limpar();
    this.log('Read cache cleared.');
    this._emit();
  }

  /** Liga/desliga o pré-carregamento de ícones e miniaturas. */
  setMiniaturas(ligado) {
    this.config.miniaturas = !!ligado;
    this.saveConfig(this.config);
    if (!ligado) this.miniaturas.parar();
    else if (this.mounter.mode === 'rclone') this.miniaturas.iniciar(2000);
    this._emit();
  }

  setCacheSize(gb) {
    this.config.cacheSizeGB = Math.max(1, Math.min(500, Number(gb) || 10));
    this.saveConfig(this.config);
    this._emit();
  }

  /**
   * Opções de cache/envio. Devolve true se a unidade precisa ser remontada para valer.
   * modoEnvio: 'direto' (padrão, nada no disco) | 'cache' (cópia rápida, guarda no disco).
   */
  setOpcoesCache({ modoEnvio, cachePreviasMB, pastaCache }) {
    let remontar = false;
    if (modoEnvio !== undefined) {
      const m = modoEnvio === 'cache' ? 'cache' : modoEnvio === 'direto' ? 'direto' : 'resume';
      const atual = this.config.modoEnvio === 'cache' ? 'cache' : this.config.modoEnvio === 'direto' ? 'direto' : 'resume';
      if (atual !== m) remontar = true;
      this.config.modoEnvio = m;
    }
    if (pastaCache !== undefined) {
      const nova = pastaCache ? String(pastaCache) : '';
      if ((this.config.pastaCache || '') !== nova) {
        if (nova) fs.mkdirSync(nova, { recursive: true });
        this.config.pastaCache = nova || undefined;
        this.mounter.cacheDir = path.join(this._pastaCache(), 'cache');
        if (this.tg && this.tg.previas) { this.tg.previas.limpar().catch(() => {}); }
        remontar = remontar || this.config.modoEnvio === 'cache' || this.config.modoEnvio === 'resume';
        this._trocarPrevias = true;
      }
    }
    if (cachePreviasMB !== undefined) {
      this.config.cachePreviasMB = Math.max(0, Math.min(100 * 1024, Math.round(Number(cachePreviasMB) || 0)));
      this._trocarPrevias = true;
    }
    this.saveConfig(this.config);
    if (this._trocarPrevias && this.tg) {
      this._trocarPrevias = false;
      const { Previas } = require('./previas');
      const lim = this._limitePrevias();
      if (lim <= 0) { if (this.tg.previas) this.tg.previas.limpar().catch(() => {}); this.tg.previas = null; }
      else {
        const dir = path.join(this._pastaCache(), 'previas');
        if (!this.tg.previas || this.tg.previas.dir !== dir) this.tg.previas = new Previas(dir, lim * 1024 * 1024);
        else { this.tg.previas.limite = lim * 1024 * 1024; this.tg.previas.pronto.then(() => this.tg.previas.total > this.tg.previas.limite && this.tg.previas._enxugar()).catch(() => {}); }
      }
    }
    this._emit();
    return remontar && !!this.mounter.letter;
  }

  _scheduleBackup() {
    clearTimeout(this._backupTimer);
    this._backupTimer = setTimeout(() => this.backupNow().catch((e) => this.log('Index backup failed:', e.message)), 30000);
  }

  backupNow() {
    if (!this.tg || !this.tg.peer || this._backingUp) return Promise.resolve();
    this._backingUp = true;
    return this._serial(async () => {
      // antes de salvar, junta o que outro computador tenha mudado (para não apagar o trabalho dele)
      try {
        const remoto = await this.tg.findLatestIndex(this.config.lastBackupMsgId);
        if (remoto && !remoto.igual) this._aplicarRemoto(remoto);
      } catch (e) { this.log('Could not check the channel index:', e.message); }
      const old = this.config.lastBackupMsgId;
      const json = this.index.toJSON();
      const id = await this.tg.backupIndex(json);
      clearTimeout(this._backupTimer); this._backupTimer = null;
      // Keep the last three index copies in the channel: if the newest one is ever unreadable or
      // wrong, another computer still falls back to an older one instead of starting empty.
      const hist = Array.isArray(this.config.indexBackupIds) ? this.config.indexBackupIds.filter((x) => Number.isInteger(x)) : [];
      if (old && !hist.includes(old)) hist.push(old);
      if (!hist.includes(id)) hist.push(id);
      const manter = hist.slice(-3);
      const apagar = hist.filter((x) => !manter.includes(x) && x !== id);
      this.config.indexBackupIds = manter;
      this.config.lastBackupMsgId = id;
      this.saveConfig(this.config);
      this._gravarBase(json);
      for (const velho of apagar) await this.tg.deleteMessages([velho]).catch(() => {});
      this.log('Index saved to Telegram (rev', this.index.rev + ').');
    }).finally(() => { this._backingUp = false; });
  }

  async logout() {
    await this.shutdown();
    // Keep a local safety copy of the index before the session is cleared: signing back into the
    // same account on this computer restores it even if the channel copy is old.
    try {
      if (this.index.rev) {
        this.index.saveNow();
        const id = (this.user && this.user.id) || this.config.lastAccountId || null;
        if (this._copiaSegurancaIndice()) this.config.copiaIndiceDe = id || '';
      }
    } catch {}
    if (this.tg) { await this.tg.connect().catch(() => {}); await this.tg.logout(); await this.tg.disconnect(); }
    this.config.session = ''; this.config.channel = null; this.config.lastBackupMsgId = null; this.config.indexBackupIds = []; this.config.chaveCifra = ''; this.config.cifrar = false;
    if (this.tg) this.tg.chave = null;
    this.saveConfig(this.config);
    try { fs.rmSync(path.join(this.dataDir, 'indice.json'), { force: true }); } catch {}
    try { fs.rmSync(this._arqBase(), { force: true }); } catch {}
    this.index._reset();
    this.user = null; this._setupPendente = false; this.status = 'desconectado';
    this._emit();
  }

  async shutdown() {
    this._pararTimers();
    if (this._ftpWatchdog) { clearInterval(this._ftpWatchdog); this._ftpWatchdog = null; }
    this.miniaturas.parar();
    await this.mounter.unmount().catch(() => {});
    if (this.index.rev && this._backupTimer) { clearTimeout(this._backupTimer); this._backupTimer = null; await this.backupNow().catch(() => {}); }
    try { this.index.saveNow(); } catch {}
    this.stopFtp();
    this.stopS3(true);
    if (this.server) { await this.server.close(); this.server = null; }
    if (this.status === 'montado') this.status = 'conectado';
  }
}

module.exports = { Engine, normalizaTelefone };
