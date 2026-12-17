'use strict';
// Multi-user FTP server: lets other computers on the LAN open the TeleDrive drive over plain FTP
// with a username + password. Every account can be read-only or read/write.
//
// File operations are delegated to the local WebDAV server (127.0.0.1 + bearer token), so parts,
// encryption and the "folder = private channel" rules behave exactly like the mounted drive. Only
// directory metadata (LIST/MLSD/SIZE/MDTM) is read straight from the index, which is in-process.
const net = require('net');
const http = require('http');
const crypto = require('crypto');
const { pipeline, Transform } = require('stream');
const { norm, baseOf, parentOf } = require('./index-store');

const CRLF = '\r\n';

function makePassword(pass) {
  const salt = crypto.randomBytes(16);
  const hash = crypto.scryptSync(String(pass), salt, 64);
  return { salt: salt.toString('hex'), hash: hash.toString('hex') };
}
function verifyPassword(pass, saltHex, hashHex) {
  try {
    const salt = Buffer.from(saltHex, 'hex');
    const expected = Buffer.from(hashHex, 'hex');
    const got = crypto.scryptSync(String(pass), salt, expected.length);
    return got.length === expected.length && crypto.timingSafeEqual(got, expected);
  } catch { return false; }
}
function publicUser(u) {
  return { id: u.id, username: u.username, readOnly: !!u.readOnly, createdAt: u.createdAt || 0 };
}
// A player that seeks/stops closes the data socket on purpose. Treat that as a normal abort, not a server error.
function isAbort(e) {
  if (!e) return false;
  const c = e.code || '';
  if (c === 'ECONNRESET' || c === 'EPIPE' || c === 'ERR_STREAM_PREMATURE_CLOSE') return true;
  return /aborted|ECONNRESET|premature close|User callback error/i.test(e.message || '');
}

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const pad = (n) => String(n).padStart(2, '0');
function mlsdTime(ms) {
  const d = new Date(ms || Date.now());
  return `${d.getUTCFullYear()}${pad(d.getUTCMonth() + 1)}${pad(d.getUTCDate())}${pad(d.getUTCHours())}${pad(d.getUTCMinutes())}${pad(d.getUTCSeconds())}`;
}
function listTime(ms) {
  const d = new Date(ms || Date.now());
  const recent = Date.now() - d.getTime() < 180 * 24 * 3600 * 1000 && d.getTime() <= Date.now() + 3600 * 1000;
  const base = `${MONTHS[d.getMonth()]} ${String(d.getDate()).padStart(2, ' ')}`;
  return recent ? `${base} ${pad(d.getHours())}:${pad(d.getMinutes())}` : `${base}  ${d.getFullYear()}`;
}
const encodePath = (p) => String(p).split('/').map(encodeURIComponent).join('/');

class FtpSession {
  constructor(server, socket) {
    this.server = server;
    this.socket = socket;
    this.id = crypto.randomBytes(4).toString('hex');
    this.ip = (socket.remoteAddress || '').replace(/^::ffff:/, '');
    this.connectedAt = Date.now();
    this.buf = '';
    this.user = null;
    this.authed = false;
    this.fails = 0;
    this.cwd = '/';
    this.rest = 0;
    this.renameFrom = null;
    this.portTarget = null;
    this.pasvSrv = null;
    this.dataPromise = null;
    this.dataReject = null;
    this.closed = false;
    this.q = Promise.resolve();
    this.lastCmd = '';

    socket.setEncoding('utf8');
    socket.on('data', (d) => this._onData(d));
    socket.on('error', () => this._close());
    socket.on('close', () => this._close());
    this._touch();
    this._reply(220, 'TeleDrive FTP ready');
  }

  info() {
    return { id: this.id, user: this.user ? this.user.username : null, ip: this.ip, since: this.connectedAt };
  }

  _touch() {
    clearTimeout(this._idle);
    this._idle = setTimeout(() => { this._reply(421, 'Idle timeout'); this._close(); }, 30 * 60 * 1000);
    if (this._idle.unref) this._idle.unref();
  }

  _close() {
    if (this.closed) return;
    this.closed = true;
    clearTimeout(this._idle);
    try { if (this.pasvSrv) this.pasvSrv.close(); } catch { }
    if (this.dataReject) { try { this.dataReject(new Error('session closed')); } catch { } }
    try { this.socket.destroy(); } catch { }
    this.server._remove(this.id);
  }

  _reply(code, text) {
    if (this.closed) return;
    const line = text === undefined || text === null ? String(code) : `${code} ${text}`;
    try { this.socket.write(line + CRLF); } catch { }
    // Only surface real problems in the log: skip the normal 1xx/2xx/3xx chatter and expected aborts.
    if (Number(code) >= 400 && Number(code) !== 426) this.server.log(`[ftp ${this.ip}] > ${line}`);
  }

  _multi(code, lines) {
    if (this.closed) return;
    let out = '';
    for (let i = 0; i < lines.length; i++) out += `${code}${i === lines.length - 1 ? ' ' : '-'}${lines[i]}${CRLF}`;
    try { this.socket.write(out); } catch { }
    if (Number(code) >= 400) this.server.log(`[ftp ${this.ip}] > ${code} ${lines[lines.length - 1]}`);
  }

  _onData(chunk) {
    this._touch();
    this.buf += chunk;
    let i;
    while ((i = this.buf.indexOf('\n')) >= 0) {
      let line = this.buf.slice(0, i);
      this.buf = this.buf.slice(i + 1);
      line = line.replace(/\r$/, '');
      if (!line) continue;
      this._enqueue(line);
    }
  }

  _enqueue(line) {
    const sp = line.indexOf(' ');
    const cmd = (sp < 0 ? line : line.slice(0, sp)).toUpperCase();
    const arg = sp < 0 ? '' : line.slice(sp + 1);
    this.lastCmd = cmd;
    this.q = this.q.then(() => this._handle(cmd, arg)).catch((e) => {
      this.server.log(`[ftp ${this.ip}] ${cmd} failed: ${e.message}`);
      this._reply(451, 'Internal error');
    });
  }

  _abs(arg) {
    if (!arg) return this.cwd;
    let p = String(arg).replace(/\\/g, '/').trim();
    if (p.startsWith('/')) return norm(p);
    return norm(this.cwd + '/' + p);
  }

  _listPath(arg) {
    if (!arg) return this.cwd;
    const parts = arg.split(/\s+/).filter((x) => x && !x.startsWith('-'));
    return this._abs(parts.length ? parts[parts.length - 1] : '');
  }

  _isReadOnly() { return !!(this.user && this.user.readOnly); }

  _transferFailed(e, upload) {
    const aborted = isAbort(e);
    if (!aborted) this.server.log(`[ftp ${this.ip}] ${upload ? 'upload' : 'download'} failed: ${e.message}`);
    this._reply(aborted ? 426 : (upload ? 550 : 451), aborted ? 'Connection closed; transfer aborted' : ('Transfer failed: ' + e.message));
  }

  // ---------- data connection ----------
  _pasvAddress() {
    let a = (this.socket.localAddress || '').replace(/^::ffff:/, '');
    if (a === '::1') a = '127.0.0.1';
    if (!net.isIPv4(a)) a = '127.0.0.1';
    return a;
  }

  async _openPasv() {
    this._closePasv();
    const srv = net.createServer();
    this.pasvSrv = srv;
    this.dataPromise = new Promise((resolve, reject) => {
      this.dataReject = reject;
      srv.once('connection', (s) => { s.setTimeout(0); resolve(s); });
      srv.once('error', reject);
    });
    // swallow unhandled rejection if nobody ever uses it
    this.dataPromise.catch(() => { });
    await new Promise((res, rej) => { srv.once('error', rej); srv.listen(0, this.server.bindHost, res); });
    this.dataReject = null;
    return srv.address().port;
  }

  _closePasv() {
    if (this.pasvSrv) { try { this.pasvSrv.close(); } catch { } this.pasvSrv = null; }
  }

  _getData() {
    return new Promise((resolve, reject) => {
      if (this.portTarget) {
        const { host, port } = this.portTarget;
        this.portTarget = null;
        const s = net.connect(port, host);
        const t = setTimeout(() => { s.destroy(); reject(new Error('data connect timeout')); }, 15000);
        s.once('connect', () => { clearTimeout(t); resolve(s); });
        s.once('error', (e) => { clearTimeout(t); reject(e); });
        return;
      }
      if (this.dataPromise) {
        const pr = this.dataPromise;
        this.dataPromise = null;
        const t = setTimeout(() => reject(new Error('data connect timeout')), 30000);
        pr.then((s) => { clearTimeout(t); this._closePasv(); resolve(s); }, (e) => { clearTimeout(t); reject(e); });
        return;
      }
      reject(new Error('use PASV or PORT first'));
    });
  }

  _denyData() {
    // Accept and drop a pending passive connection so the client is not left hanging.
    if (this.dataPromise) {
      const pr = this.dataPromise; this.dataPromise = null;
      pr.then((s) => { try { s.destroy(); } catch { } this._closePasv(); }, () => { });
    }
    this._closePasv();
  }

  // ---------- command dispatch ----------
  async _handle(cmd, arg) {
    switch (cmd) {
      case 'USER': {
        this.user = null; this.authed = false;
        this._pendingUser = arg.trim();
        return this._reply(331, 'User name okay, need password');
      }
      case 'PASS': return this._cmdPass(arg);
      case 'SYST': return this._reply(215, 'UNIX Type: L8');
      case 'FEAT': return this._multi(211, ['Features:', ' UTF8', ' MLST type*;size*;modify*;perm*;', ' MLSD', ' SIZE', ' MDTM', ' REST STREAM', ' TVFS', ' EPSV', ' PASV', 'End']);
      case 'OPTS': return this._reply(200, 'OK');
      case 'TYPE': return this._reply(200, 'Type set');
      case 'MODE': case 'STRU': return this._reply(200, 'OK');
      case 'NOOP': return this._reply(200, 'OK');
      case 'CLNT': return this._reply(200, 'OK');
      case 'PWD': case 'XPWD': return this._reply(257, `"${this.cwd.replace(/"/g, '""')}"`);
      case 'CWD': case 'XCWD': return this._cmdCwd(arg);
      case 'CDUP': case 'XCUP': this.cwd = parentOf(this.cwd); return this._reply(250, 'Directory changed');
      case 'PASV': return this._cmdPasv(false);
      case 'EPSV': return this._cmdPasv(true);
      case 'PORT': return this._cmdPort(arg);
      case 'LIST': return this._cmdList(arg, false);
      case 'NLST': return this._cmdList(arg, true);
      case 'MLSD': return this._cmdMlsd(arg);
      case 'MLST': return this._cmdMlst(arg);
      case 'RETR': return this._cmdRetr(arg);
      case 'STOR': return this._cmdStor(arg);
      case 'APPE': return this._reply(502, 'Appending is not supported');
      case 'DELE': return this._cmdDelete(arg, false);
      case 'RMD': case 'XRMD': return this._cmdDelete(arg, true);
      case 'MKD': case 'XMKD': return this._cmdMkd(arg);
      case 'RNFR': return this._cmdRnfr(arg);
      case 'RNTO': return this._cmdRnto(arg);
      case 'SIZE': return this._cmdSize(arg);
      case 'MDTM': return this._cmdMdtm(arg);
      case 'REST': this.rest = Math.max(0, parseInt(arg, 10) || 0); return this._reply(350, 'Restarting at ' + this.rest + '. Send RETR');
      case 'STAT': return this._cmdStat(arg);
      case 'ABOR': this._denyData(); return this._reply(226, 'Abort successful');
      case 'QUIT': this._reply(221, 'Goodbye'); return this._close();
      case 'AUTH': return this._reply(502, 'TLS not supported');
      case 'HELP': return this._reply(214, 'No help available');
      default: return this._reply(502, 'Command not implemented');
    }
  }

  _cmdPass(arg) {
    if (!this._pendingUser) return this._reply(503, 'Send USER first');
    const users = this.server.getUsers();
    const u = users.find((x) => String(x.username).toLowerCase() === this._pendingUser.toLowerCase());
    if (!u || !verifyPassword(arg, u.salt, u.hash)) {
      this.fails++;
      if (this.fails >= 5) { this._reply(421, 'Too many failed logins'); return this._close(); }
      return this._reply(530, 'Login incorrect');
    }
    this.user = u; this.authed = true; this.fails = 0; this.cwd = '/';
    this.server.log(`[ftp ${this.ip}] ${u.username} logged in${u.readOnly ? ' (read-only)' : ''}`);
    this.server._emitActivity();
    return this._reply(230, 'Logged in');
  }

  _cmdCwd(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const p = this._abs(arg);
    const node = this.server.index.get(p);
    if (!node || node.type !== 'dir') return this._reply(550, 'Not a folder');
    this.cwd = node.path;
    return this._reply(250, 'Directory changed');
  }

  async _cmdPasv(extended) {
    if (!this.authed) return this._reply(530, 'Log in first');
    let port;
    try { port = await this._openPasv(); }
    catch (e) { return this._reply(425, 'Cannot open passive port'); }
    if (extended) return this._reply(229, `Entering Extended Passive Mode (|||${port}|)`);
    const ip = this._pasvAddress();
    const o = ip.split('.').map(Number);
    return this._reply(227, `Entering Passive Mode (${o[0]},${o[1]},${o[2]},${o[3]},${port >> 8},${port & 255})`);
  }

  _cmdPort(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const m = /^(\d+),(\d+),(\d+),(\d+),(\d+),(\d+)$/.exec(arg.trim());
    if (!m) return this._reply(501, 'Bad PORT');
    const host = `${m[1]}.${m[2]}.${m[3]}.${m[4]}`;
    const port = (Number(m[5]) << 8) + Number(m[6]);
    this.portTarget = { host, port };
    return this._reply(200, 'PORT command successful');
  }

  _entries(dir) {
    const node = this.server.index.get(dir);
    if (!node) return null;
    if (node.type === 'file') return [{ name: baseOf(dir), type: 'file', size: node.size || 0, mtime: node.mtime }];
    return this.server.index.list(dir).map((n) => ({ name: baseOf(n.path), type: n.type, size: n.size || 0, mtime: n.mtime }));
  }

  async _cmdList(arg, namesOnly) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const dir = this._listPath(arg);
    const entries = this._entries(dir);
    if (!entries) return this._reply(550, 'Not found');
    const data = await this._getData().catch(() => null);
    if (!data) return this._reply(425, 'Cannot open data connection');
    this._reply(150, 'Here comes the directory listing');
    const text = namesOnly
      ? entries.map((e) => e.name).join(CRLF) + (entries.length ? CRLF : '')
      : entries.map((e) => this._listLine(e)).join(CRLF) + (entries.length ? CRLF : '');
    this._writeAndClose(data, text, 'Directory send OK');
  }

  _listLine(e) {
    const perm = e.type === 'dir' ? 'drwxr-xr-x' : '-rw-r--r--';
    const size = e.type === 'dir' ? 0 : e.size;
    return `${perm}   1 teledrive teledrive ${String(size).padStart(12)} ${listTime(e.mtime)} ${e.name}`;
  }

  async _cmdMlsd(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const dir = this._listPath(arg);
    const entries = this._entries(dir);
    if (!entries) return this._reply(550, 'Not found');
    const data = await this._getData().catch(() => null);
    if (!data) return this._reply(425, 'Cannot open data connection');
    this._reply(150, 'Listing');
    const ro = this._isReadOnly();
    const perm = ro ? 'el' : 'adfrw';
    const text = entries.map((e) => {
      if (e.type === 'dir') return `type=dir;modify=${mlsdTime(e.mtime)};perm=${perm}; ${e.name}`;
      return `type=file;size=${e.size};modify=${mlsdTime(e.mtime)};perm=${perm}; ${e.name}`;
    }).join(CRLF) + (entries.length ? CRLF : '');
    this._writeAndClose(data, text, 'Directory send OK');
  }

  _cmdMlst(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const p = this._abs(arg || this.cwd);
    const node = this.server.index.get(p);
    if (!node) return this._reply(550, 'Not found');
    const perm = this._isReadOnly() ? 'el' : 'adfrw';
    const facts = node.type === 'dir'
      ? `type=dir;modify=${mlsdTime(node.mtime)};perm=${perm};`
      : `type=file;size=${node.size || 0};modify=${mlsdTime(node.mtime)};perm=${perm};`;
    if (this.closed) return;
    try { this.socket.write(`250-Listing ${p}${CRLF} ${facts} ${p}${CRLF}250 End${CRLF}`); } catch { }
  }

  _writeAndClose(data, text, msg) {
    let done = false;
    const finish = () => { if (done) return; done = true; this._reply(226, msg); };
    data.once('close', finish);
    data.once('error', finish);
    const t = setTimeout(finish, 3000); if (t.unref) t.unref();
    try { data.end(text, 'utf8'); } catch { finish(); }
  }

  async _cmdRetr(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const p = this._abs(arg);
    const node = this.server.index.get(p);
    if (!node || node.type !== 'file') return this._reply(550, 'File not found');
    const rest = this.rest; this.rest = 0; // REST applies to this RETR only (even if it is aborted)
    const data = await this._getData().catch(() => null);
    if (!data) return this._reply(425, 'Cannot open data connection');
    this._reply(150, 'Opening data connection');
    try {
      await this.server.streamGet(p, rest, data);
      this._reply(226, 'Transfer complete');
    } catch (e) {
      this._transferFailed(e);
    } finally {
      try { data.destroy(); } catch { }
    }
  }

  async _cmdStor(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    if (this._isReadOnly()) { this._denyData(); return this._reply(550, 'Read-only account'); }
    const p = this._abs(arg);
    if (p === '/') { this._denyData(); return this._reply(550, 'Invalid name'); }
    if (this.rest) { this.rest = 0; this._denyData(); return this._reply(502, 'Resuming uploads is not supported'); }
    const data = await this._getData().catch(() => null);
    if (!data) return this._reply(425, 'Cannot open data connection');
    this._reply(150, 'Ok to send data');
    try {
      await this.server.streamPut(p, data);
      this._reply(226, 'Transfer complete');
    } catch (e) {
      this._transferFailed(e, true);
    } finally {
      try { data.destroy(); } catch { }
    }
  }

  async _cmdDelete(arg, isDir) {
    if (!this.authed) return this._reply(530, 'Log in first');
    if (this._isReadOnly()) return this._reply(550, 'Read-only account');
    const p = this._abs(arg);
    const node = this.server.index.get(p);
    if (!node) return this._reply(550, 'Not found');
    if (isDir && node.type !== 'dir') return this._reply(550, 'Not a folder');
    if (!isDir && node.type !== 'file') return this._reply(550, 'Is a folder');
    try {
      const st = await this.server.dav('DELETE', p);
      return st < 300 ? this._reply(250, 'Deleted') : this._reply(550, 'Delete failed');
    } catch (e) { return this._reply(550, 'Delete failed: ' + e.message); }
  }

  async _cmdMkd(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    if (this._isReadOnly()) return this._reply(550, 'Read-only account');
    const p = this._abs(arg);
    try {
      const st = await this.server.dav('MKCOL', p);
      if (st < 300) return this._reply(257, `"${p}" created`);
      return this._reply(550, 'Could not create the folder');
    } catch (e) { return this._reply(550, 'Could not create the folder'); }
  }

  _cmdRnfr(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    if (this._isReadOnly()) return this._reply(550, 'Read-only account');
    const p = this._abs(arg);
    if (!this.server.index.get(p)) return this._reply(550, 'Not found');
    this.renameFrom = p;
    return this._reply(350, 'Ready for RNTO');
  }

  async _cmdRnto(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    if (this._isReadOnly()) return this._reply(550, 'Read-only account');
    if (!this.renameFrom) return this._reply(503, 'Send RNFR first');
    const to = this._abs(arg);
    const from = this.renameFrom;
    this.renameFrom = null;
    try {
      const st = await this.server.dav('MOVE', from, { Destination: `${this.server.davBase()}${encodePath(to)}` });
      return st < 300 ? this._reply(250, 'Renamed') : this._reply(550, 'Rename failed');
    } catch (e) { return this._reply(550, 'Rename failed: ' + e.message); }
  }

  _cmdSize(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const node = this.server.index.get(this._abs(arg));
    if (!node || node.type !== 'file') return this._reply(550, 'Not a file');
    return this._reply(213, String(node.size || 0));
  }

  _cmdMdtm(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    const node = this.server.index.get(this._abs(arg));
    if (!node) return this._reply(550, 'Not found');
    return this._reply(213, mlsdTime(node.mtime));
  }

  _cmdStat(arg) {
    if (!this.authed) return this._reply(530, 'Log in first');
    if (!arg) return this._multi(211, ['TeleDrive FTP status:', ` Connected: ${this.user.username}`, ` CWD: ${this.cwd}`, 'End']);
    const node = this.server.index.get(this._abs(arg));
    if (!node) return this._reply(550, 'Not found');
    const line = node.type === 'dir' ? this._listLine({ type: 'dir', name: baseOf(node.path), mtime: node.mtime }) : this._listLine({ type: 'file', name: baseOf(node.path), size: node.size || 0, mtime: node.mtime });
    return this._multi(213, ['Status:', ' ' + line, 'End']);
  }
}

class FtpServer {
  /**
   * @param {object} o
   * @param {number} o.port            control port
   * @param {string} o.bindHost        '0.0.0.0' (LAN) or '127.0.0.1'
   * @param {object} o.index           IndexStore (in-process)
   * @param {number} o.davPort         local WebDAV server port
   * @param {string} o.token           WebDAV bearer token
   * @param {() => object[]} o.getUsers live list of {username, salt, hash, readOnly}
   */
  constructor({ port, bindHost, index, davPort, token, getUsers, log, onActivity }) {
    this.port = port;
    this.bindHost = bindHost || '0.0.0.0';
    this.index = index;
    this.davPort = davPort;
    this.token = token;
    this.getUsers = getUsers || (() => []);
    this.log = log || (() => { });
    this.onActivity = onActivity || (() => { });
    this.server = null;
    this.sessions = new Map();
    this._lastEmit = 0;
  }

  start() {
    return new Promise((resolve, reject) => {
      this.server = net.createServer((s) => this._onConnection(s));
      this.server.once('error', reject);
      this.server.listen(this.port, this.bindHost, () => {
        this.port = this.server.address().port;
        this.server.removeListener('error', reject);
        this.server.on('error', (e) => this.log('FTP server error:', e.message));
        resolve(this.port);
      });
    });
  }

  stop() {
    for (const s of this.sessions.values()) { try { s._close(); } catch { } }
    this.sessions.clear();
    if (this.server) { try { this.server.close(); } catch { } this.server = null; }
  }

  // One entry per connected device (user + IP), even when the client opens several control connections.
  sessionsList() {
    const groups = new Map();
    for (const s of this.sessions.values()) {
      const info = s.info();
      const key = `${info.user || ''}\u0000${info.ip}`;
      const g = groups.get(key);
      if (!g) groups.set(key, { id: key, user: info.user, ip: info.ip, since: info.since });
      else if (info.since < g.since) g.since = info.since;
    }
    return [...groups.values()];
  }
  kick(id) {
    let any = false;
    for (const s of this.sessions.values()) {
      const info = s.info();
      const key = `${info.user || ''}\u0000${info.ip}`;
      if (s.id === id || key === id) { try { s._reply(421, 'Disconnected by the host'); s._close(); } catch { } any = true; }
    }
    return any;
  }

  davBase() { return `http://127.0.0.1:${this.davPort}`; }

  /** Simple request that only needs the status code (DELETE / MKCOL / MOVE). */
  dav(method, p, extraHeaders) {
    return new Promise((resolve, reject) => {
      const req = http.request({
        host: '127.0.0.1', port: this.davPort, method, path: encodePath(p),
        headers: { Authorization: `Bearer ${this.token}`, ...(extraHeaders || {}) },
      }, (res) => { res.resume(); res.on('end', () => resolve(res.statusCode)); res.on('error', reject); });
      req.on('error', reject);
      req.end();
    });
  }

  streamGet(p, offset, socket) {
    return new Promise((resolve, reject) => {
      const headers = { Authorization: `Bearer ${this.token}` };
      if (offset) headers.Range = `bytes=${offset}-`;
      const req = http.request({ host: '127.0.0.1', port: this.davPort, method: 'GET', path: encodePath(p), headers }, (res) => {
        if (res.statusCode >= 400) { res.resume(); return reject(new Error('HTTP ' + res.statusCode)); }
        // The player may close the data connection while we were waiting for Telegram to reply.
        // Piping into a destroyed socket throws ERR_STREAM_UNABLE_TO_PIPE, so guard + catch it.
        if (socket.destroyed) { try { res.destroy(); } catch { } return reject(Object.assign(new Error('client closed'), { code: 'ECONNRESET' })); }
        let total = 0;
        const counter = new Transform({ transform(chunk, _enc, cb) { total += chunk.length; cb(null, chunk); } });
        try {
          pipeline(res, counter, socket, (err) => { if (err) reject(err); else resolve(total); });
        } catch (e) {
          try { res.destroy(); } catch { }
          reject(e);
        }
      });
      req.on('error', reject);
      req.end();
    });
  }

  streamPut(p, socket) {
    return new Promise((resolve, reject) => {
      const req = http.request({
        host: '127.0.0.1', port: this.davPort, method: 'PUT', path: encodePath(p),
        headers: { Authorization: `Bearer ${this.token}`, 'Content-Type': 'application/octet-stream' },
      }, (res) => {
        res.resume();
        if (res.statusCode < 300) resolve(res.statusCode);
        else reject(new Error('HTTP ' + res.statusCode));
      });
      req.on('error', reject);
      if (socket.destroyed) { try { req.destroy(); } catch { } return reject(Object.assign(new Error('client closed'), { code: 'ECONNRESET' })); }
      const counter = new Transform({ transform(chunk, _enc, cb) { cb(null, chunk); } });
      try {
        pipeline(socket, counter, req, (err) => { if (err) reject(err); });
      } catch (e) {
        try { req.destroy(); } catch { }
        reject(e);
      }
    });
  }

  _onConnection(socket) {
    const s = new FtpSession(this, socket);
    this.sessions.set(s.id, s);
    this.log(`[ftp ${s.ip}] connected`);
    this._emitActivity();
  }

  _remove(id) {
    if (this.sessions.delete(id)) this._emitActivity();
  }

  _emitActivity() {
    const now = Date.now();
    if (now - this._lastEmit < 150) return;
    this._lastEmit = now;
    this.onActivity();
  }
}

module.exports = { FtpServer, makePassword, verifyPassword, publicUser };