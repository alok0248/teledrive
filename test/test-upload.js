'use strict';
// Shared upload path (src/upload.js): part splitting, captions, encryption, channel routing and
// rollback when a part fails. No network: the storage is a small in-memory fake.
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const { IndexStore } = require('../src/index-store');
const { enviarFluxo, enviarArquivo, nomeParte, legendaParte } = require('../src/upload');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdupload-'));

function storageFalso({ failOnConcluir = 0 } = {}) {
  let seq = 1, concluidos = 0;
  const msgs = new Map(), enviados = [], deleted = [];
  return {
    msgs, enviados, deleted,
    novoEnvio({ nome, tamanho, ref, cifrar, onProgress }) {
      const chunks = [];
      let cancelado = false;
      return {
        async escrever(buf) {
          if (cancelado) throw new Error('Upload cancelled');
          chunks.push(Buffer.from(buf));
          if (onProgress) onProgress(chunks.reduce((a, b) => a + b.length, 0));
        },
        async concluir(caption) {
          concluidos++;
          if (failOnConcluir && concluidos === failOnConcluir) throw new Error('simulated Telegram failure');
          const dados = Buffer.concat(chunks);
          const msgId = seq++;
          const r = { msgId, size: dados.length };
          if (cifrar) r.cx = 'iv-' + msgId;
          msgs.set(msgId, { dados, nome, caption, ref: ref || null, cifrado: !!cifrar, cx: r.cx });
          enviados.push({ msgId, nome, caption, ref: ref || null, cifrado: !!cifrar, tamanho });
          return r;
        },
        cancelar() { cancelado = true; },
      };
    },
    async deleteMessages(ids, ref) { deleted.push({ ids: [...ids], ref: ref || null }); for (const id of ids) msgs.delete(id); },
  };
}

async function* fluxo(buf, chunk) {
  for (let o = 0; o < buf.length; o += chunk) yield buf.subarray(o, o + chunk);
}

(async () => {
  // ---------- names and captions ----------
  assert.strictEqual(nomeParte('a.bin', 0, 1, false), 'a.bin');
  assert.strictEqual(nomeParte('a.bin', 1, 3, false), 'a.bin.parte002');
  assert.ok(/^[0-9a-f]{16}\.tdc$/.test(nomeParte('a.bin', 0, 1, Buffer.alloc(32))));
  assert.strictEqual(legendaParte('/Movies/a.bin', 0, 1, false), '\u{1F4C1} /Movies/a.bin');
  assert.strictEqual(legendaParte('/Movies/a.bin', 2, 3, false), '\u{1F4C1} /Movies/a.bin (part 3/3)');
  assert.strictEqual(legendaParte('/Movies/a.bin', 0, 1, Buffer.alloc(32)), '\u{1F512} TeleDrive (encrypted file)');
  console.log('OK: part names and captions');

  // ---------- split into parts ----------
  const data = Buffer.from('0123456789'); // 10 bytes, partSize 4 -> 4 + 4 + 2
  const st = storageFalso();
  const r = await enviarFluxo({ storage: st, remotePath: '/Movies/a.bin', total: data.length, source: fluxo(data, 3), partSize: 4 });
  assert.strictEqual(r.size, 10);
  assert.strictEqual(r.parts.length, 3);
  assert.deepStrictEqual(r.parts.map((x) => x.size), [4, 4, 2]);
  assert.deepStrictEqual(st.enviados.map((x) => x.nome), ['a.bin.parte001', 'a.bin.parte002', 'a.bin.parte003']);
  assert.deepStrictEqual(st.enviados.map((x) => x.caption), [
    '\u{1F4C1} /Movies/a.bin (part 1/3)',
    '\u{1F4C1} /Movies/a.bin (part 2/3)',
    '\u{1F4C1} /Movies/a.bin (part 3/3)',
  ]);
  assert.ok(Buffer.concat(st.enviados.map((x) => st.msgs.get(x.msgId).dados)).equals(data), 'bytes arrive in order');
  assert.deepStrictEqual(st.msgs.get(r.parts[0].msgId).ref, null);
  console.log('OK: file split into parts with the right names and captions');

  // ---------- unknown total (chunked) ----------
  const st2 = storageFalso();
  const r2 = await enviarFluxo({ storage: st2, remotePath: '/c.bin', total: null, source: fluxo(data, 3), partSize: 4 });
  assert.strictEqual(r2.size, 10);
  assert.deepStrictEqual(st2.enviados.map((x) => x.caption), [
    '\u{1F4C1} /c.bin',
    '\u{1F4C1} /c.bin (part 2)',
    '\u{1F4C1} /c.bin (part 3)',
  ]);
  console.log('OK: unknown total still splits and numbers captions');

  // ---------- channel routing and encryption ----------
  const ref = { type: 'channel', id: '77', hash: '-1' };
  const chave = Buffer.alloc(32, 7);
  const st3 = storageFalso();
  const r3 = await enviarFluxo({ storage: st3, remotePath: '/Pasta/segredo.pdf', total: data.length, source: fluxo(data, 5), ref, chave, partSize: 8 });
  assert.ok(st3.enviados.every((x) => x.cifrado && /^[0-9a-f]{16}\.tdc$/.test(x.nome) && x.caption.startsWith('\u{1F512}')));
  assert.deepStrictEqual(st3.enviados[0].ref, ref);
  assert.deepStrictEqual(r3.parts[0].chat, ref);
  assert.strictEqual(r3.parts[0].dono, true);
  assert.ok(r3.parts.every((x) => x.cx), 'encrypted parts carry the IV in the index');
  console.log('OK: encryption and folder-channel routing applied');

  // ---------- rollback on failure ----------
  const st4 = storageFalso({ failOnConcluir: 2 }); // first part ok, second fails
  await assert.rejects(
    () => enviarFluxo({ storage: st4, remotePath: '/x.bin', total: data.length, source: fluxo(data, 2), partSize: 4 }),
    /simulated Telegram failure/
  );
  assert.strictEqual(st4.deleted.length, 1);
  assert.deepStrictEqual(st4.deleted[0].ids.length, 1, 'the accepted first part is deleted again');
  assert.strictEqual(st4.msgs.size, 0, 'nothing left on Telegram');
  console.log('OK: a failed upload deletes the parts already accepted');

  // ---------- enviarArquivo: async stream + index entry ----------
  const local = path.join(tmp, 'arquivo.bin');
  const big = Buffer.alloc(64 * 1024 + 13, 9);
  fs.writeFileSync(local, big);
  const index = new IndexStore(path.join(tmp, 'indice.json'));
  const st5 = storageFalso();
  let progresso = 0;
  const res = await enviarArquivo({
    storage: st5, index, remotePath: '/Docs/arquivo.bin', localPath: local, ref,
    onProgress: (n) => { progresso = n; }, partSize: 20 * 1024,
  });
  assert.strictEqual(res.size, big.length);
  assert.strictEqual(res.parts.length, 4);
  assert.strictEqual(progresso, big.length);
  const node = index.get('/Docs/arquivo.bin');
  assert.ok(node && node.size === big.length && node.parts.length === 4);
  assert.deepStrictEqual(node.parts[0].chat, ref);
  assert.ok(Buffer.concat(res.parts.map((x) => st5.msgs.get(x.msgId).dados)).equals(big));
  assert.ok(fs.existsSync(path.join(tmp, 'indice.json')), 'index saved to disk');
  await assert.rejects(() => enviarArquivo({ storage: st5, index, remotePath: '/Docs/vazio.bin', localPath: path.join(tmp, 'nao-existe'), ref }), /ENOENT/);
  console.log('OK: enviarArquivo streams a local file and records it in the index');

  console.log('\nALL UPLOAD TESTS PASSED');
  process.exit(0);
})().catch((e) => { console.error('FAILED:', e); process.exit(1); });
