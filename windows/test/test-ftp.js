'use strict';
// FTP server logic (src/ftp.js): login, lockout, PORT restriction (no FTP bounce), read-only
// accounts, path resolution for shared local drives and listings from the index. No sockets.
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const { IndexStore } = require('../src/index-store');
const { FtpServer, FtpSession, makePassword, verifyPassword } = require('../src/ftp');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdftp-'));

function fakeSocket(remote = '10.0.0.5') {
  return {
    remoteAddress: remote, localAddress: '127.0.0.1',
    written: [], destroyed: false,
    setEncoding() {}, on() {}, setTimeout() {}, setNoDelay() {},
    write(data) { this.written.push(String(data)); return true; },
    destroy() { this.destroyed = true; },
  };
}

function makeServer(shares = []) {
  const index = new IndexStore(path.join(tmp, 'indice.json'));
  index.mkdirp('/Docs', true);
  index.putFile('/Docs/a.txt', { size: 5, parts: [{ msgId: 1, size: 5 }], mtime: 1700000000000 });
  const users = [
    { id: 'u1', username: 'alice', ...makePassword('correct-horse'), readOnly: false, createdAt: 1 },
    { id: 'u2', username: 'bob', ...makePassword('readonly-pass'), readOnly: true, createdAt: 1 },
  ];
  const srv = new FtpServer({
    port: 0, bindHost: '127.0.0.1', index, davPort: 0, token: 't',
    getUsers: () => users, getShares: () => shares, log: () => {},
  });
  return srv;
}
const reply = (s) => s.socket.written.join('');

(async () => {
  // ---------- password hashing ----------
  const p = makePassword('correct-horse');
  assert.ok(verifyPassword('correct-horse', p.salt, p.hash));
  assert.ok(!verifyPassword('wrong', p.salt, p.hash));
  assert.ok(!verifyPassword('correct-horse', 'zz', 'zz'));
  console.log('OK: password hash + verify');

  // ---------- login, PORT restriction ----------
  const srv = makeServer(['Z']);
  const s = new FtpSession(srv, fakeSocket('10.0.0.5'));
  assert.ok(reply(s).includes('220 '));
  await s._handle('USER', 'alice');
  await s._handle('PASS', 'correct-horse');
  assert.ok(reply(s).includes('230 Logged in') && s.authed);

  // PORT to another host must be refused (FTP bounce protection)
  s.socket.written.length = 0;
  s._cmdPort('10,0,0,99,200,1');
  assert.strictEqual(s.portTarget, null, 'foreign PORT target rejected');
  assert.ok(/^500 /.test(reply(s)), 'reply is 500: ' + reply(s));
  // PORT to the client's own address works
  s.socket.written.length = 0;
  s._cmdPort('10,0,0,5,200,1');
  assert.deepStrictEqual(s.portTarget, { host: '10.0.0.5', port: (200 << 8) + 1 });
  assert.ok(/^200 /.test(reply(s)));
  // bad port number rejected (the previous valid target is untouched)
  s.socket.written.length = 0;
  const before = s.portTarget;
  s._cmdPort('10,0,0,5,0,0');
  assert.strictEqual(s.portTarget, before);
  assert.ok(/^501 /.test(reply(s)));
  console.log('OK: PORT only accepts the client address');

  // ---------- path resolution for shared local drives ----------
  assert.strictEqual(s._resolveLocal('/Docs/a.txt'), null, 'TeleDrive paths are not local shares');
  assert.strictEqual(s._resolveLocal('/Local/Z/../../Windows'), null, 'traversal is removed by norm and leaves /Local');
  const loc = s._resolveLocal('/Local/Z/Users');
  assert.ok(loc && loc.letter === 'Z' && /^Z:\\Users$/i.test(loc.fsPath), 'shared drive path resolved: ' + (loc && loc.fsPath));
  assert.strictEqual(s._resolveLocal('/Local/Q/x'), null, 'unshared drive refused');
  console.log('OK: local-drive path resolution is bounded to shared drives');

  // ---------- listings come from the index ----------
  let entries = await s._dirEntries('/');
  assert.ok(entries.some((e) => e.name === 'Docs' && e.type === 'dir'));
  entries = await s._dirEntries('/Docs');
  assert.deepStrictEqual(entries.map((e) => [e.name, e.type, e.size]), [['a.txt', 'file', 5]]);
  s.socket.written.length = 0;
  s._cmdSize('/Docs/a.txt');
  assert.ok(reply(s).includes('213 5'));
  s._cmdMdtm('/Docs/a.txt');
  assert.ok(reply(s).includes('213 20231114221320'));
  console.log('OK: SIZE / MDTM / listings read from the index');

  // ---------- write commands work for a read-write user, are refused for read-only ----------
  s.socket.written.length = 0;
  await s._cmdDelete('/Docs/missing.txt', false);
  assert.ok(reply(s).includes('550 Not found'));
  s.socket.written.length = 0;
  await s._cmdRnfr('/Docs/a.txt');
  assert.ok(/^350 /.test(reply(s)));

  const sr = new FtpSession(srv, fakeSocket('10.0.0.5'));
  await sr._handle('USER', 'bob');
  await sr._handle('PASS', 'readonly-pass');
  assert.ok(sr.authed);
  sr.socket.written.length = 0;
  await sr._cmdDelete('/Docs/a.txt', false);
  assert.ok(reply(sr).includes('550 Read-only account'));
  sr.socket.written.length = 0;
  await sr._cmdMkd('/NewFolder');
  assert.ok(reply(sr).includes('550 Read-only account'));
  sr.socket.written.length = 0;
  await sr._cmdRnfr('/Docs/a.txt');
  assert.ok(reply(sr).includes('550 Read-only account'));
  sr.socket.written.length = 0;
  await sr._cmdStor('/Docs/x.txt');
  assert.ok(reply(sr).includes('550 Read-only account'));
  console.log('OK: read-only accounts cannot delete, rename, create folders or upload');

  // ---------- lockout after 5 bad passwords ----------
  const sl = new FtpSession(srv, fakeSocket('10.0.0.6'));
  await sl._handle('USER', 'alice');
  for (let i = 0; i < 4; i++) { sl.socket.written.length = 0; await sl._handle('PASS', 'nope'); assert.ok(reply(sl).includes('530 Login incorrect')); }
  sl.socket.written.length = 0;
  await sl._handle('PASS', 'nope');
  assert.ok(reply(sl).includes('421 Too many failed logins'));
  assert.ok(sl.closed, 'session closed after the fifth failure');
  console.log('OK: five wrong passwords close the connection');

  s._close(); sr._close();
  console.log('\nALL FTP TESTS PASSED');
  process.exit(0);
})().catch((e) => { console.error('FAILED:', e); process.exit(1); });
