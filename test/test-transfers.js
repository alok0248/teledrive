'use strict';
// Transfer queue (src/transfers.js) with a small in-memory Telegram fake: encrypted uploads,
// folder-channel routing, pause/resume, stop with rollback, async download (tmp + rename), delete.
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const { IndexStore } = require('../src/index-store');
const { TransferManager } = require('../src/transfers');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdtransf-'));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn, ms = 3000) {
  const fim = Date.now() + ms;
  while (Date.now() < fim) { if (await fn()) return; await sleep(10); }
  throw new Error('timeout waiting for condition');
}

function makeStorage() {
  let seq = 1;
  const msgs = new Map();
  const deleted = [];
  const state = { gate: null, readError: null, enviados: [] };
  const storage = {
    peer: {}, chave: null, msgs, deleted, state,
    hold() { let release; const p = new Promise((r) => { release = r; }); state.gate = p; return () => { state.gate = null; release(); }; },
    novoEnvio({ nome, ref, cifrar, onProgress }) {
      const chunks = []; let cancelado = false;
      return {
        async escrever(buf) {
          if (cancelado) throw new Error('Upload cancelled');
          if (state.gate) await state.gate;
          if (cancelado) throw new Error('Upload cancelled');
          chunks.push(Buffer.from(buf));
          if (onProgress) onProgress(chunks.reduce((a, b) => a + b.length, 0));
        },
        async concluir(caption) {
          const dados = Buffer.concat(chunks);
          const msgId = seq++;
          const cx = cifrar ? 'iv-' + msgId : undefined;
          msgs.set(msgId, { dados, nome, caption, ref: ref || null, cifrado: !!cifrar, cx });
          state.enviados.push({ msgId, nome, caption, ref: ref || null, cifrado: !!cifrar });
          return { msgId, size: dados.length, cx };
        },
        cancelar() { cancelado = true; },
      };
    },
    async deleteMessages(ids, ref) { deleted.push({ ids: [...ids], ref: ref || null }); for (const id of ids) msgs.delete(id); },
    async *readRange(part, start, end) {
      if (state.readError) throw state.readError;
      const m = msgs.get(part.msgId);
      if (!m) throw Object.assign(new Error('not found'), { code: 'ENOENT' });
      const d = m.dados.subarray(start, end + 1);
      for (let o = 0; o < d.length; o += 4096) { await sleep(1); yield d.subarray(o, o + 4096); }
    },
  };
  return storage;
}

function makeEngine(tg, index) {
  const apagadas = [];
  return {
    config: { cifrar: false, transfersConcurrency: 2 },
    tg, index, log: () => {}, _emit: () => {}, apagadas,
    pastas: { async canalPara(p) { return p.startsWith('/Pasta/') ? { type: 'channel', id: '77', hash: '-1' } : null; } },
    async apagarOrfas(parts) { apagadas.push(...parts.map((x) => x.msgId)); for (const x of parts) tg.msgs.delete(x.msgId); },
  };
}

(async () => {
  const index = new IndexStore(path.join(tmp, 'indice.json'));
  const tg = makeStorage();
  const engine = makeEngine(tg, index);
  const tm = new TransferManager({ engine });

  // ---------- upload through the queue: encrypted + folder channel ----------
  const local = path.join(tmp, 'foto.jpg');
  const conteudo = Buffer.alloc(12000, 5);
  fs.writeFileSync(local, conteudo);
  engine.config.cifrar = true;
  tg.chave = Buffer.alloc(32, 1);
  const ids = await tm.addUploads([local], '/Pasta/Sub');
  assert.strictEqual(ids.length, 1);
  await until(() => tm.list()[0].status === 'done');
  const item = tm.list()[0];
  assert.strictEqual(item.remote, '/Pasta/Sub/foto.jpg');
  assert.strictEqual(item.size, conteudo.length);
  const node = index.get('/Pasta/Sub/foto.jpg');
  assert.ok(node && node.size === conteudo.length, 'index entry written');
  assert.deepStrictEqual(node.parts[0].chat, { type: 'channel', id: '77', hash: '-1' }, 'stored in the folder channel');
  assert.ok(node.parts[0].cx, 'encrypted part marked in the index');
  assert.strictEqual(tg.state.enviados[0].cifrado, true, 'encryption key reached the uploader');
  assert.ok(/^[0-9a-f]{16}\.tdc$/.test(tg.state.enviados[0].nome), 'encrypted file has a random Telegram name');
  assert.ok(tg.msgs.get(node.parts[0].msgId).dados.length === conteudo.length);
  console.log('OK: queue upload encrypts and routes to the folder channel');

  // ---------- plain upload into the main channel, normal name/caption ----------
  engine.config.cifrar = false;
  const local2 = path.join(tmp, 'nota.txt');
  fs.writeFileSync(local2, 'hello world');
  await tm.addUploads([local2], '/Docs');
  await until(() => tm.list().find((x) => x.name === 'nota.txt').status === 'done');
  const n2 = index.get('/Docs/nota.txt');
  assert.ok(n2 && n2.parts[0].msgId && !n2.parts[0].cx);
  const lastEnvio = tg.state.enviados[tg.state.enviados.length - 1];
  assert.strictEqual(lastEnvio.nome, 'nota.txt');
  assert.strictEqual(lastEnvio.caption, '\u{1F4C1} /Docs/nota.txt');
  console.log('OK: plain upload keeps normal name and caption');

  // ---------- download uses a temp file and renames on success ----------
  const dest = path.join(tmp, 'out', 'restaurado.bin');
  await tm.addDownload('/Docs/nota.txt', dest);
  await until(() => tm.list().find((x) => x.dir === 'down').status === 'done');
  assert.strictEqual(fs.readFileSync(dest, 'utf8'), 'hello world');
  assert.ok(!fs.existsSync(dest + '.tmp'), 'temp file removed after success');
  console.log('OK: download writes to .tmp and renames on success');

  // ---------- failed download leaves no half file ----------
  const dest2 = path.join(tmp, 'out', 'falhou.bin');
  tg.state.readError = new Error('network down');
  const idDown = tm.addDownload('/Docs/nota.txt', dest2);
  await until(() => tm.list().find((x) => x.id === idDown).status === 'error');
  assert.ok(!fs.existsSync(dest2) && !fs.existsSync(dest2 + '.tmp'), 'no partial file left behind');
  tg.state.readError = null;
  console.log('OK: failed download leaves no partial file');

  // ---------- pause, then resume ----------
  const bigLocal = path.join(tmp, 'grande.bin');
  fs.writeFileSync(bigLocal, Buffer.alloc(1200 * 1024, 3)); // 3 chunks of 512 KB
  const release = tg.hold();
  const [idP] = await tm.addUploads([bigLocal], '/Docs');
  await sleep(50);
  tm.action(idP, 'pause');
  release();
  await sleep(120);
  let itP = tm.list().find((x) => x.id === idP);
  assert.strictEqual(itP.status, 'paused');
  tm.action(idP, 'resume');
  await until(() => tm.list().find((x) => x.id === idP).status === 'done');
  itP = tm.list().find((x) => x.id === idP);
  assert.strictEqual(itP.done, 1200 * 1024);
  console.log('OK: pause stops the upload and resume finishes it');

  // ---------- stop cancels and rolls back ----------
  const cancelLocal = path.join(tmp, 'cancelar.bin');
  fs.writeFileSync(cancelLocal, Buffer.alloc(1200 * 1024, 4));
  const release2 = tg.hold();
  const [idC] = await tm.addUploads([cancelLocal], '/Docs');
  await sleep(50);
  tm.action(idC, 'stop');
  release2();
  await until(() => tm.list().find((x) => x.id === idC).status === 'canceled');
  assert.ok(!index.get('/Docs/cancelar.bin'), 'canceled upload is not in the index');
  console.log('OK: stop cancels the upload and leaves nothing in the index');

  // ---------- delete from drive removes index entry and Telegram message ----------
  const nota = index.get('/Docs/nota.txt');
  tm.action(tm.list().find((x) => x.name === 'nota.txt').id, 'delete');
  await until(() => !index.get('/Docs/nota.txt'));
  assert.ok(engine.apagadas.includes(nota.parts[0].msgId), 'Telegram message deleted');
  console.log('OK: delete from drive removes the index entry and its message');

  console.log('\nALL TRANSFER TESTS PASSED');
  process.exit(0);
})().catch((e) => { console.error('FAILED:', e); process.exit(1); });
