'use strict';
// S3-compatible gateway: runs rclone "serve s3" in front of the local WebDAV drive server.
// Other scripts/apps use any S3 client (AWS CLI, boto3, rclone, ...) against this endpoint and
// the objects are stored in the Telegram drive. Top-level folders of the drive are the buckets.
const { spawn, execFile } = require('child_process');
const fs = require('fs');
const path = require('path');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

class S3Gateway {
  constructor({ rclonePath, cacheDir, log }) {
    this.rclonePath = rclonePath;
    this.cacheDir = cacheDir;
    this.log = log || (() => {});
    this.proc = null;
    this.port = 0;
    this.error = null;
    this.onExit = null;
    this._stopping = false;
  }

  hasRclone() { return fs.existsSync(this.rclonePath); }

  info() { return { running: !!this.proc && !!this.port, port: this.port, error: this.error }; }

  _emptyConf() {
    fs.mkdirSync(this.cacheDir, { recursive: true });
    const p = path.join(this.cacheDir, 'rclone-vazio.conf');
    if (!fs.existsSync(p)) fs.writeFileSync(p, '');
    return p;
  }

  async start({ port, bind, accessKey, secretKey, davPort, davToken }) {
    if (this.proc) return { port: this.port };
    if (!this.hasRclone()) throw new Error('rclone.exe not found: the S3 server cannot start.');
    if (!davPort) throw new Error('Sign in to Telegram first.');
    this.error = null;
    const host = bind === '0.0.0.0' ? '0.0.0.0' : '127.0.0.1';
    const args = [
      'serve', 's3', ':webdav:',
      `--webdav-url=http://127.0.0.1:${davPort}/`,
      `--webdav-bearer-token=${davToken}`,
      '--webdav-vendor=other',
      `--addr=${host}:${port}`,
      `--auth-key=${accessKey},${secretKey}`,
      `--config=${this._emptyConf()}`,
      '--vfs-cache-mode=off',
      '--log-level=NOTICE',
    ];
    this.log('Starting S3 server on', `${host}:${port}`);
    const proc = spawn(this.rclonePath, args, { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
    this.proc = proc;
    let last = '';
    let ready = false;
    const onData = (d) => {
      for (const s of d.toString().split(/\r?\n/).map((x) => x.trim()).filter(Boolean)) {
        last = s;
        if (s.includes('Starting s3 server on')) ready = true;
        this.log('[s3]', s);
      }
    };
    proc.stdout.on('data', onData);
    proc.stderr.on('data', onData);
    let exited = false;
    proc.on('exit', (code) => {
      exited = true;
      if (this.proc === proc) {
        this.proc = null;
        this.port = 0;
        if (!this._stopping) {
          this.error = last || `rclone exited with code ${code}`;
          this.log('S3 server stopped unexpectedly:', this.error);
        }
      }
      this._stopping = false;
      if (this.onExit) this.onExit(code);
    });
    for (let i = 0; i < 80; i++) {
      if (exited) throw new Error('The S3 server could not start: ' + (last || 'rclone exited'));
      if (ready) {
        this.port = port;
        this.log(`S3 server ready on ${host}:${port} (buckets = folders in the drive).`);
        return { port };
      }
      await sleep(250);
    }
    this.stop();
    throw new Error('Timed out waiting for the S3 server to start. ' + last);
  }

  stop() {
    const p = this.proc;
    this.proc = null;
    this.port = 0;
    this.error = null;
    if (p) {
      this._stopping = true;
      try { p.kill(); } catch { }
      try { execFile('taskkill', ['/PID', String(p.pid), '/T', '/F'], { windowsHide: true }, () => { }); } catch { }
    } else this._stopping = false;
  }
}

module.exports = { S3Gateway };
