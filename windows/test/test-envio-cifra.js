'use strict';
// Envio direto (sem arquivo temporário) e criptografia opcional, com o Telegram simulado no nível do protocolo.
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const http = require('http');
const crypto = require('crypto');
const { Api } = require('telegram');
const { TelegramStorage } = require('../src/telegram');
const { IndexStore } = require('../src/index-store');
const { DriveServer } = require('../src/webdav');
const cifra = require('../src/cifra');
const { mesclarIndices } = require('../src/sync');

const MB = 1024 * 1024;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const sha = (b) => crypto.createHash('sha1').update(b).digest('hex');

/** Telegram falso: guarda os pedaços recebidos (SaveFilePart/SaveBigFilePart) e monta o arquivo no sendFile. */
function telegramFalso(tg) {
  const arquivos = new Map(); // fileId -> Map(parte -> bytes)
  const totais = new Map();
  const msgs = new Map();
  let n = 1, simult = 0;
  const reg = { maxSimult: 0, chamadas: [], msgs };
  const sender = {
    async send(req) {
      simult++; reg.maxSimult = Math.max(reg.maxSimult, simult);
      await sleep(2);
      simult--;
      const k = req.fileId.toString();
      if (!arquivos.has(k)) arquivos.set(k, new Map());
      arquivos.get(k).set(req.filePart, Buffer.from(req.bytes));
      const grande = req instanceof Api.upload.SaveBigFilePart;
      reg.chamadas.push({ grande, parte: req.filePart, total: grande ? req.fileTotalParts : null, tam: req.bytes.length });
      if (grande) totais.set(k, req.fileTotalParts);
      return true;
    },
  };
  tg.client.getSender = async () => sender;
  tg.client.sendFile = async (peer, o) => {
    const f = o.file, k = f.id.toString();
    const partes = arquivos.get(k);
    assert.strictEqual(partes.size, f.parts, 'número de partes confere');
    if (f instanceof Api.InputFileBig) assert.strictEqual(totais.get(k), f.parts, 'o último pedaço grande leva o total certo');
    const dados = Buffer.concat([...Array(f.parts).keys()].map((i) => partes.get(i)));
    const id = n++;
    msgs.set(id, { id, dados, nome: o.attributes[0].fileName, legenda: o.caption, grande: f instanceof Api.InputFileBig });
    return { id };
  };
  tg._getChunk = async (part, offset) => msgs.get(part.msgId).dados.subarray(offset, offset + MB);
  tg.peer = {};
  return reg;
}

function put(port, p, body, chunked) {
  return new Promise((resolve, reject) => {
    const headers = { Authorization: 'Bearer t' };
    if (!chunked) headers['Content-Length'] = body.length;
    const r = http.request({ host: '127.0.0.1', port, method: 'PUT', path: p, headers }, (res) => { res.resume(); res.on('end', () => resolve(res.statusCode)); });
    r.on('error', reject);
    (async () => { for (let o = 0; o < body.length; o += 300 * 1024) { r.write(body.subarray(o, o + 300 * 1024)); await sleep(1); } r.end(); })();
  });
}
function get(port, p, range) {
  return new Promise((resolve, reject) => {
    const r = http.request({ host: '127.0.0.1', port, method: 'GET', path: p, headers: { Authorization: 'Bearer t', ...(range ? { Range: range } : {}) } }, (res) => {
      const ch = []; res.on('data', (c) => ch.push(c)); res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(ch) }));
    });
    r.on('error', reject); r.end();
  });
}

(async () => {
  // ---------- cofre da chave ----------
  const { chave, cofre } = cifra.criarCofre('senha-secreta');
  assert.ok(cifra.abrirCofre(cofre, 'senha-secreta').equals(chave));
  assert.throws(() => cifra.abrirCofre(cofre, 'errada'), /Wrong encryption password/);
  assert.throws(() => cifra.criarCofre('123'), /at least 6 characters/);
  const cofre2 = cifra.embrulhar(chave, 'nova-senha-123');
  assert.ok(cifra.abrirCofre(cofre2, 'nova-senha-123').equals(chave) && cofre2.id === cofre.id);
  assert.ok(!JSON.stringify(cofre).includes(chave.toString('base64')), 'a chave não vai aberta no índice');
  // CTR: decifrar a partir de qualquer byte
  const claro = crypto.randomBytes(3 * MB + 77);
  const c = cifra.novoCifrador(chave);
  const cif = Buffer.concat([c.cifrar(claro.subarray(0, 1000)), c.cifrar(claro.subarray(1000))]);
  for (const o of [0, 5, 16, 1000, MB, MB + 3, 3 * MB + 70]) assert.ok(cifra.aplicarCTR(chave, c.iv, o, cif.subarray(o, o + 5000)).equals(claro.subarray(o, o + 5000)), 'CTR no byte ' + o);
  console.log('OK: cofre com senha (certa/errada/troca) e CTR em qualquer posição');

  // ---------- envio direto pelo servidor da unidade ----------
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdenvio-'));
  const tg = new TelegramStorage({ apiId: 1, apiHash: 'a'.repeat(32), session: '' });
  const reg = telegramFalso(tg);
  const index = new IndexStore(path.join(tmp, 'indice.json'));
  let chaveAtiva = null;
  const server = new DriveServer({ index, storage: tg, token: 't', ganchos: { chaveCifra: () => chaveAtiva, podeAbrirCifrado: () => !!tg.chave } });
  const port = await server.listen(0);

  const pequeno = crypto.randomBytes(700 * 1024 + 5);
  assert.strictEqual(await put(port, '/pequeno.bin', pequeno), 201);
  let n = index.get('/pequeno.bin');
  let m = reg.msgs.get(n.parts[0].msgId);
  assert.ok(m.dados.equals(pequeno) && !m.grande && m.nome === 'pequeno.bin' && m.legenda === '📁 /pequeno.bin');
  console.log('OK: arquivo pequeno (envio simples)');

  reg.chamadas.length = 0; reg.maxSimult = 0;
  const grande = crypto.randomBytes(23 * MB + 12345);
  assert.strictEqual(await put(port, '/grande.bin', grande), 201);
  n = index.get('/grande.bin');
  m = reg.msgs.get(n.parts[0].msgId);
  assert.ok(m.dados.equals(grande) && m.grande, 'arquivo grande chegou igual');
  assert.ok(reg.chamadas.every((x) => x.total === Math.ceil(grande.length / (512 * 1024))), 'com tamanho conhecido o total vai certo desde o 1º pedaço');
  assert.ok(reg.maxSimult > 1 && reg.maxSimult <= 6, 'pedaços em paralelo: ' + reg.maxSimult);
  const r1 = await get(port, '/grande.bin', 'bytes=5000000-5100000');
  assert.ok(r1.status === 206 && r1.body.equals(grande.subarray(5000000, 5100001)));
  console.log(`OK: arquivo grande em fluxo (${reg.chamadas.length} pedaços, até ${reg.maxSimult} ao mesmo tempo) e leitura de trecho`);

  reg.chamadas.length = 0;
  const semTam = crypto.randomBytes(12 * MB + 999);
  assert.strictEqual(await put(port, '/sem-tamanho.bin', semTam, true), 201);
  n = index.get('/sem-tamanho.bin');
  m = reg.msgs.get(n.parts[0].msgId);
  assert.ok(m.dados.equals(semTam) && m.grande && n.size === semTam.length);
  const ult = reg.chamadas[reg.chamadas.length - 1];
  assert.ok(reg.chamadas.slice(0, -1).every((x) => x.total === -1) && ult.total === reg.chamadas.length, 'sem tamanho: -1 até o último pedaço, que leva o total');
  const semTamPeq = crypto.randomBytes(3 * MB);
  assert.strictEqual(await put(port, '/sem-tamanho-peq.bin', semTamPeq, true), 201);
  assert.ok(reg.msgs.get(index.get('/sem-tamanho-peq.bin').parts[0].msgId).dados.equals(semTamPeq));
  console.log('OK: envio sem tamanho informado (chunked), grande e pequeno');

  // ---------- criptografia ligada ----------
  chaveAtiva = chave; tg.chave = chave;
  const segredo = Buffer.concat([Buffer.from('MZ segredo '), crypto.randomBytes(14 * MB)]);
  // parents are created on demand, so a lost MKCOL cannot lose the upload
  assert.strictEqual(await put(port, '/Pasta/segredo.pdf', segredo), 201);
  assert.ok(index.get('/Pasta'), 'missing parent folder created automatically');
  n = index.get('/Pasta/segredo.pdf');
  m = reg.msgs.get(n.parts[0].msgId);
  assert.ok(n.parts[0].cx, 'parte marcada como cifrada');
  assert.ok(!m.dados.equals(segredo) && !m.dados.includes(Buffer.from('segredo')), 'o Telegram recebeu bytes embaralhados');
  assert.ok(/^[0-9a-f]{16}\.tdc$/.test(m.nome) && !m.legenda.includes('segredo') && m.legenda.startsWith('🔒'), 'nome e legenda no Telegram não revelam o arquivo');
  let r = await get(port, '/Pasta/segredo.pdf');
  assert.ok(r.status === 200 && r.body.equals(segredo), 'abre normal pela unidade');
  r = await get(port, '/Pasta/segredo.pdf', 'bytes=7340039-7400000');
  assert.ok(r.status === 206 && r.body.equals(segredo.subarray(7340039, 7400001)), 'trecho do meio decifrado');
  tg.chave = null;
  r = await get(port, '/Pasta/segredo.pdf');
  assert.strictEqual(r.status, 403, 'sem a senha neste PC: não abre');
  tg.chave = chave;
  chaveAtiva = null;
  console.log('OK: criptografia: Telegram só vê bytes embaralhados e nome aleatório; a unidade abre normal; sem senha não abre');

  // ---------- cofre viaja entre computadores (troca de senha mais nova vence) ----------
  const base = { nodes: [], meta: { cifra: cofre } };
  const local = { nodes: [], meta: { cifra: cofre } };
  const remoto = { nodes: [], meta: { cifra: { ...cofre2, at: cofre.at + 1000 } } };
  assert.strictEqual(mesclarIndices(base, local, remoto).json.meta.cifra.at, cofre.at + 1000);
  assert.strictEqual(mesclarIndices(null, { nodes: [], meta: {} }, remoto).json.meta.cifra.id, cofre.id, 'PC novo recebe o cofre');
  console.log('OK: o cofre da chave vai junto no índice para os outros computadores');

  await server.close();
  assert.ok(!fs.existsSync(path.join(tmp, 'temp')), 'nada de pasta temporária');

  // ---------- limpeza do cache antigo do rclone (versões anteriores enchiam o C:) ----------
  const { limparCacheAntigo } = require('../src/mount');
  const cd = path.join(tmp, 'cache');
  const criar = (pasta, dirty) => {
    fs.mkdirSync(path.join(cd, 'vfs', pasta, 'Fotos'), { recursive: true });
    fs.mkdirSync(path.join(cd, 'vfsMeta', pasta, 'Fotos'), { recursive: true });
    fs.writeFileSync(path.join(cd, 'vfs', pasta, 'Fotos', 'a.jpg'), Buffer.alloc(300000));
    fs.writeFileSync(path.join(cd, 'vfsMeta', pasta, 'Fotos', 'a.jpg'), JSON.stringify({ Size: 300000, Dirty: dirty }, null, '\t'));
  };
  criar('：webdav{AAA}', false); criar('：webdav{BBB}', false); criar('：webdav{PEND}', true);
  const lr = await limparCacheAntigo(cd, null);
  assert.deepStrictEqual([lr.apagados, lr.mantidas, lr.bytes], [2, 1, 600000]);
  assert.deepStrictEqual(fs.readdirSync(path.join(cd, 'vfs')), ['：webdav{PEND}'], 'só fica a pasta com envio pendente');
  criar('：webdav{ATUAL}', false);
  await limparCacheAntigo(cd, '：webdav{ATUAL}');
  assert.ok(fs.existsSync(path.join(cd, 'vfs', '：webdav{ATUAL}')), 'a pasta da montagem atual fica');
  console.log('OK: cache antigo do rclone é apagado (menos envios pendentes e a montagem atual)');
  console.log('\nTODOS OS TESTES PASSARAM');
  process.exit(0);
})().catch((e) => { console.error('FALHOU:', e); process.exit(1); });
