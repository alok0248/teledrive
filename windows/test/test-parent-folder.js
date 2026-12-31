'use strict';
// Regression guard for two upload paths that used to lose files:
//   1. folder names with '#' (seen in the field: #MASTER/DaVinci_Resolve_...exe)
//   2. a PUT that arrives before the folder's MKCOL landed -> parent missing
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const http = require('http');
const { IndexStore } = require('../src/index-store');
const { DriveServer } = require('../src/webdav');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdparent-'));

class FakeTG {
  constructor() { this.msgs = new Map(); this.n = 1; }
  postar(nome, dados, legenda) {
    const id = this.n++;
    this.msgs.set(id, { id, date: Math.floor(Date.now() / 1000), message: legenda || '', info: { name: nome, size: dados.length, mime: '' }, data: dados });
    return id;
  }
  async uploadFile(local, name, caption) { const d = fs.readFileSync(local); return { msgId: this.postar(name, d, caption), size: d.length }; }
  novoEnvio({ nome }) {
    const ch = [];
    return {
      escrever: async (b) => { ch.push(Buffer.from(b)); },
      concluir: async (caption) => { const d = Buffer.concat(ch); return { msgId: this.postar(nome, d, caption), size: d.length }; },
      cancelar() {},
    };
  }
  async deleteMessages() {}
  async encaminhar() { return []; }
  async mensagensExistem() { return []; }
}

const req = (port, method, p, body) => new Promise((resolve, reject) => {
  const r = http.request({
    host: '127.0.0.1', port, method,
    path: p.split('/').map(encodeURIComponent).join('/'),
    headers: { Authorization: 'Bearer t', 'Content-Length': body ? body.length : 0 },
  }, (res) => {
    const ch = []; res.on('data', (c) => ch.push(c));
    res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(ch).toString() }));
  });
  r.on('error', reject);
  if (body) r.write(body);
  r.end();
});

(async () => {
  const index = new IndexStore(path.join(tmp, 'i.json'));
  const tg = new FakeTG();
  const srv = new DriveServer({ index, storage: tg, tmpDir: path.join(tmp, 't'), token: 't', log: () => {} });
  const port = await srv.listen(0);

  // 1) '#' in a folder name must work end to end
  assert.strictEqual((await req(port, 'MKCOL', '/#MASTER')).status, 201);
  const put1 = await req(port, 'PUT', '/#MASTER/DaVinci.exe', Buffer.from('binario'));
  assert.strictEqual(put1.status, 201, 'PUT into #MASTER must succeed');
  const f1 = index.get('/#MASTER/DaVinci.exe');
  assert.ok(f1 && f1.type === 'file' && f1.parts.length === 1, 'file indexed with its message part');
  assert.strictEqual(tg.msgs.get(f1.parts[0].msgId).info.size, 7, 'bytes reached the storage');
  console.log('OK: folder name with # uploads fine');

  // 2) PUT whose parent folder was never created (MKCOL lost) must self-heal, not 409
  const put2 = await req(port, 'PUT', '/Sem MKCOL/Sub/arquivo.bin', Buffer.from('abc'));
  assert.strictEqual(put2.status, 201, 'missing parents are created instead of failing the upload');
  assert.ok(index.get('/Sem MKCOL'), 'top folder created');
  assert.ok(index.get('/Sem MKCOL/Sub'), 'nested folder created');
  const f2 = index.get('/Sem MKCOL/Sub/arquivo.bin');
  assert.ok(f2 && f2.type === 'file', 'file indexed under the created folders');
  assert.strictEqual(tg.msgs.get(f2.parts[0].msgId).data.toString(), 'abc', 'content intact');
  console.log('OK: upload into a missing folder is healed, not lost');

  // 3) a PUT onto an existing directory is still refused
  const put3 = await req(port, 'PUT', '/#MASTER', Buffer.from('x'));
  assert.strictEqual(put3.status, 405, 'cannot overwrite a folder with a file');
  console.log('OK: PUT onto a folder still refused');

  await srv.close();
  fs.rmSync(tmp, { recursive: true, force: true });
  console.log('ALL OK');
})().catch((e) => { console.error('FAILED:', e); process.exit(1); });
