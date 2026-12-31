'use strict';
// In-app transfer queue: uploads (files added in the app) and downloads (restores), with
// concurrency, live speed, and pause / resume / stop / remove / delete-from-drive.
// Mount-driven copies (rclone -> WebDAV) are shown by DriveServer separately; this queue is
// what the app itself controls, so pause/resume only applies to its own items.
//
// Uploads go through src/upload.js (the same path as the mounted drive), so part splitting,
// encryption and folder = private channel routing apply here too. All file access is async:
// no fs.*Sync calls, which would freeze the main process during big transfers.
const fs = require('fs');
const path = require('path');
const { norm } = require('./index-store');
const { enviarArquivo } = require('./upload');

let seq = 0;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function escreverTudo(fh, buf) {
  let off = 0;
  while (off < buf.length) {
    const { bytesWritten } = await fh.write(buf, off, buf.length - off);
    if (!bytesWritten) throw new Error('Could not write to the destination file');
    off += bytesWritten;
  }
}

class TransferManager {
  constructor({ engine, log }) {
    this.engine = engine;
    this.log = log || (() => {});
    this.items = [];
    this.concurrency = Math.max(1, Math.min(6, Number(engine.config.transfersConcurrency) || 2));
    this._timer = setInterval(() => this._sample(), 1000);
    if (this._timer.unref) this._timer.unref();
  }

  setConcurrency(n) { this.concurrency = Math.max(1, Math.min(6, Number(n) || 1)); this._emit(); this._pump(); }

  pauseAll() { for (const it of this.items) { if (it._ctrl) { it._ctrl.paused = true; if (it.status === 'active') it.status = 'paused'; } } this._emit(); }
  resumeAll() { for (const it of this.items) { if (it._ctrl) { it._ctrl.paused = false; if (it.status === 'paused') it.status = 'active'; } } this._emit(); this._pump(); }

  list() {
    return this.items.map((it) => ({
      id: it.id, dir: it.dir, name: it.name, type: it.type, status: it.status,
      size: it.size, done: it.done, speed: Math.round(it.speed || 0),
      eta: (it.speed > 0 && it.size > it.done) ? Math.round((it.size - it.done) / it.speed) : 0,
      error: it.error || null,
      remote: it.remote || null,
    }));
  }

  _emit() { try { this.engine._emit(); } catch { /* engine may be shutting down */ } }

  /** Recompute bytes/s once a second for running items. */
  _sample() {
    const now = Date.now();
    let changed = false;
    for (const it of this.items) {
      if (it.status === 'active') {
        if (!it._lastAt) { it._lastAt = now; it._lastDone = it.done; continue; }
        const dt = (now - it._lastAt) / 1000;
        if (dt >= 0.9) { it.speed = Math.max(0, (it.done - it._lastDone) / dt); it._lastDone = it.done; it._lastAt = now; changed = true; }
      } else if (it.speed) { it.speed = 0; changed = true; }
    }
    if (changed) this._emit();
  }

  async addUploads(localPaths, folder) {
    const dir = norm(folder || '/Uploads');
    const ids = [];
    for (const p of (localPaths || [])) {
      const st = await fs.promises.stat(p).catch(() => null);
      const size = st && st.isFile() ? st.size : 0;
      if (!size) continue;
      const remote = norm(dir + '/' + path.basename(p));
      const it = {
        id: 't' + (++seq), dir: 'up', name: path.basename(p), type: 'file', local: p,
        remote, size, done: 0, speed: 0, status: 'queued', error: null, msgIds: [],
      };
      this.items.push(it); ids.push(it.id);
    }
    this._emit(); this._pump();
    return ids;
  }

  addDownload(remote, localDest) {
    const rp = norm(remote);
    const it = {
      id: 't' + (++seq), dir: 'down', name: path.posix.basename(rp),
      type: 'file', remote: rp, localDest, size: 0, done: 0, speed: 0, status: 'queued', error: null, msgIds: [],
    };
    this.items.push(it); this._emit(); this._pump();
    return it.id;
  }

  action(id, what) {
    const it = this.items.find((x) => x.id === id);
    if (!it) return false;
    if (it._ctrl) {
      if (what === 'pause') { it._ctrl.paused = true; if (it.status === 'active') it.status = 'paused'; }
      else if (what === 'resume') { it._ctrl.paused = false; if (it.status === 'paused') it.status = 'active'; }
      else if (what === 'stop') { it._ctrl.canceled = true; it._ctrl.paused = false; }
    } else if (what === 'stop' && it.status === 'queued') {
      it.status = 'canceled';
    }
    if (what === 'remove') {
      if (it._ctrl && it.status === 'active') it._ctrl.canceled = true;
      it._remove = true;
    }
    if (what === 'delete') {
      Promise.resolve().then(async () => {
        try {
          const p = norm(it.remote);
          try {
            if (this.engine.apagarCaminho) { await this.engine.apagarCaminho(p); this.engine.index.saveNow(); }
            else {
              let removed = [];
              try { removed = this.engine.index.remove(p); this.engine.index.saveNow(); this.engine.index.changed(); } catch { /* not in index */ }
              if (removed.length && this.engine.apagarOrfas) await this.engine.apagarOrfas(removed);
            }
          } catch (e) {
            if (e.code !== 'ENOENT') this.log('Delete failed:', e.errorMessage || e.message);
          }
        } finally { it._remove = true; this._emit(); }
      });
    }
    this._emit();
    this._pump();
    return true;
  }

  _activeCount() { return this.items.filter((x) => x._running).length; }

  _pump() {
    this.items = this.items.filter((it) => !(it._remove && !it._running));
    while (this._activeCount() < this.concurrency) {
      const next = this.items.find((it) => it.status === 'queued' && !it._running);
      if (!next) break;
      next._running = true;
      next._ctrl = { paused: false, canceled: false };
      next._lastAt = 0; next._lastDone = 0;
      (next.dir === 'down' ? this._runDownload(next) : this._runUpload(next))
        .catch(() => {}).finally(() => { next._running = false; this._pump(); });
    }
  }

  /** Blocks while paused; throws if the item was stopped. */
  async _gate(it) {
    while (it._ctrl.paused && !it._ctrl.canceled) await sleep(200);
    if (it._ctrl.canceled) throw new Error('canceled');
  }

  _uploadKey() {
    const cfg = (this.engine && this.engine.config) || {};
    const tg = this.engine && this.engine.tg;
    return cfg.cifrar && tg && tg.chave ? tg.chave : null;
  }

  async _channelRef(p) {
    const pastas = this.engine && this.engine.pastas;
    if (!pastas || typeof pastas.canalPara !== 'function') return null;
    try { return await pastas.canalPara(p); } catch { return null; }
  }

  async _runUpload(it) {
    if (!this.engine.tg || !this.engine.tg.peer) { it.status = 'error'; it.error = 'sign in to Telegram first'; this._emit(); return; }
    it.status = 'active';
    const p = norm(it.remote);
    const st = await fs.promises.stat(it.local).catch(() => null);
    if (!st || !st.isFile()) { it.status = 'error'; it.error = 'local file not found'; this._emit(); return; }
    it.size = st.size;
    try {
      const ref = await this._channelRef(p);
      const r = await enviarArquivo({
        storage: this.engine.tg, index: this.engine.index, remotePath: p, localPath: it.local,
        ref, chave: this._uploadKey(), log: this.log,
        onProgress: (n) => { it.done = Math.max(it.done, Math.min(it.size, n)); },
        wait: () => this._gate(it),
      });
      it.msgIds = r.parts.map((x) => x.msgId);
      it.done = it.size; it.status = 'done';
      this.log(`Uploaded ${p} (${(it.size / 1048576).toFixed(1)} MB${this._uploadKey() ? ', encrypted' : ''}).`);
    } catch (e) {
      const stopped = (it._ctrl && it._ctrl.canceled) || e.message === 'canceled';
      it.status = stopped ? 'canceled' : 'error';
      if (!stopped) it.error = e.message || String(e);
    } finally { this._emit(); }
  }

  async _runDownload(it) {
    if (!this.engine.tg || !this.engine.tg.peer) { it.status = 'error'; it.error = 'sign in to Telegram first'; this._emit(); return; }
    it.status = 'active';
    const node = this.engine.index.get(it.remote);
    if (!node || node.type !== 'file') { it.status = 'error'; it.error = 'not in the drive'; this._emit(); return; }
    it.size = node.size || 0; it.done = 0;
    const dest = it.localDest;
    const tmp = dest + '.tmp';
    let fh = null;
    try {
      await fs.promises.mkdir(path.dirname(dest), { recursive: true });
      fh = await fs.promises.open(tmp, 'w');
      for (const part of node.parts || []) {
        for await (const buf of this.engine.tg.readRange(part, 0, part.size - 1)) {
          await this._gate(it);
          await escreverTudo(fh, buf);
          it.done += buf.length;
        }
      }
      await fh.close(); fh = null;
      await fs.promises.rename(tmp, dest);
      it.status = 'done';
    } catch (e) {
      if (fh) { try { await fh.close(); } catch { /* ignore */ } }
      await fs.promises.rm(tmp, { force: true }).catch(() => {});
      const stopped = it._ctrl && it._ctrl.canceled;
      it.status = stopped ? 'canceled' : 'error';
      if (!stopped) it.error = e.message || String(e);
    } finally { this._emit(); }
  }

  clearFinished() {
    this.items = this.items.filter((x) => x._running || ['queued', 'active', 'paused'].includes(x.status));
    this._emit();
  }
}

module.exports = { TransferManager };
