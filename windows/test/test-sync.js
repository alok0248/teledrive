'use strict';
// Testa a sincronização sem Telegram: importação organizada por pastas, não duplicar,
// não apagar mensagens de outras conversas e a mesclagem do índice entre 2 computadores.
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const { IndexStore } = require('../src/index-store');
const { importarConversas, mesclarIndices, migrarCategorias, reconciliarMensagensPrincipal, categoria, nomeSeguro } = require('../src/sync');
const { DriveServer } = require('../src/webdav');
const { Api } = require('telegram');
const { infoMidia, TelegramStorage, INDEX_FILE_NAME } = require('../src/telegram');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdsync-'));

// mensagens falsas da conversa "Mensagens Salvas"
const msgs = [
  { id: 10, date: 1700000000, info: { name: 'foto_1.jpg', size: 1000, mime: 'image/jpeg', thumb: 'y' } },
  { id: 11, date: 1700000100, info: { name: 'App Legal.apk', size: 5000, mime: 'application/vnd.android.package-archive' } },
  { id: 12, date: 1700000200, info: { name: 'contrato.pdf', size: 300, mime: 'application/pdf' } },
  { id: 13, date: 1700000300, info: null }, // figurinha
  { id: 14, date: 1700000400, info: { name: 'contrato.pdf', size: 301, mime: 'application/pdf' } }, // mesmo nome
  { id: 15, date: 1700000500, info: { name: 'filme:parte 1?.mkv', size: 9000, mime: 'video/x-matroska' } },
];
const tg = {
  async *varrerMidia(ref, minId) { for (const m of msgs) if (m.id > minId) yield { msg: { id: m.id, date: m.date }, info: m.info }; },
};

(async () => {
  // categorias
  assert.strictEqual(categoria('a.EXE'), 'Programs');
  assert.strictEqual(categoria('x', 'video/mp4'), 'Videos');
  assert.strictEqual(categoria('x.rar'), 'Archives');
  assert.strictEqual(categoria('x.qqq'), 'Other');
  assert.strictEqual(nomeSeguro('a:b?c.'), 'a_b_c');

  const index = new IndexStore(path.join(tmp, 'i.json'));
  const chat = { key: 'self', title: 'Mensagens Salvas', kind: 'salvas', ref: { type: 'self' }, on: true };
  index.meta.sync = { chats: { self: chat } };
  const n1 = await importarConversas(tg, index, [chat]);
  assert.strictEqual(n1, 5, 'deveria importar 5 arquivos');
  const raiz = '/Telegram/Mensagens Salvas';
  assert.ok(index.get(raiz + '/Photos/foto_1.jpg'));
  assert.ok(index.get(raiz + '/Programs/App Legal.apk'));
  assert.ok(index.get(raiz + '/Documents/contrato.pdf'));
  assert.ok(index.get(raiz + '/Documents/contrato (2).pdf'), 'repeated name becomes (2)');
  assert.ok(index.get(raiz + '/Videos/filme_parte 1_.mkv'), 'invalid Windows name fixed');
  assert.strictEqual(chat.lastId, 15);
  const foto = index.get(raiz + '/Photos/foto_1.jpg');
  assert.deepStrictEqual(foto.parts[0], { msgId: 10, size: 1000, chat: { type: 'self' }, thumb: 'y' });
  assert.strictEqual(foto.mtime, 1700000000 * 1000, 'data do arquivo = data da mensagem');
  console.log('OK: importa e organiza por pastas');

  // de novo: nada duplicado; mesmo apagando lastId (varre tudo), reconhece o que já veio
  chat.lastId = 0;
  index.move(raiz + '/Programs/App Legal.apk', '/App renomeado.apk');
  const n2 = await importarConversas(tg, index, [chat]);
  assert.strictEqual(n2, 0, 'não pode duplicar (nem o que foi movido/renomeado)');
  msgs.push({ id: 20, date: 1700001000, info: { name: 'novo.zip', size: 10, mime: 'application/zip' } });
  const n3 = await importarConversas(tg, index, [chat]);
  assert.strictEqual(n3, 1);
  assert.ok(index.get(raiz + '/Archives/novo.zip'));
  console.log('OK: sincronização incremental sem duplicar');

  // apagar arquivo importado NÃO apaga mensagem da conversa original; do canal sim
  const apagadas = [];
  const srv = new DriveServer({ index, storage: { deleteMessages: async (ids) => apagadas.push(...ids) }, tmpDir: tmp, token: 'x', log: () => {} });
  index.putFile('/meu.txt', { size: 3, parts: [{ msgId: 999, size: 3 }] });
  await srv._deleteOrphans(index.remove(raiz + '/Photos/foto_1.jpg'));
  await srv._deleteOrphans(index.remove('/meu.txt'));
  assert.deepStrictEqual(apagadas, [999], 'só a mensagem do canal do TeleDisco pode ser apagada');
  console.log('OK: apagar na unidade não apaga a mensagem original');

  // mesclagem entre 2 computadores
  const mk = (nodes, meta) => ({ rev: 1, nodes: [{ path: '/', type: 'dir' }, ...nodes], meta: meta || {} });
  const f = (p, id, mtime = 1) => ({ path: p, type: 'file', size: 1, parts: [{ msgId: id, size: 1 }], mtime });
  const base = mk([f('/a.txt', 1), f('/b.txt', 2), f('/c.txt', 3), { path: '/P', type: 'dir' }]);
  const local = mk([f('/a.txt', 1), f('/c.txt', 33, 5), { path: '/P', type: 'dir' }, f('/P/local.txt', 4)]); // apagou b, mudou c
  const remoto = mk([f('/a.txt', 1), f('/b.txt', 2), f('/c.txt', 3), f('/remoto.txt', 5)], { sync: { chats: { self: { on: true, lastId: 50, at: 2 } } } }); // apagou P, criou remoto
  const { json, igualAoRemoto } = mesclarIndices(base, local, remoto);
  const paths = json.nodes.map((n) => n.path).sort();
  assert.deepStrictEqual(paths, ['/P/local.txt', '/a.txt', '/c.txt', '/remoto.txt']);
  assert.strictEqual(json.nodes.find((n) => n.path === '/c.txt').parts[0].msgId, 33, 'mudança local mantida');
  assert.strictEqual(json.meta.sync.chats.self.lastId, 50);
  assert.strictEqual(igualAoRemoto, false);
  const idx2 = new IndexStore(path.join(tmp, 'j.json'));
  idx2.fromJSON(json);
  assert.ok(idx2.get('/P/local.txt'), 'pasta recriada para o arquivo novo');
  const r2 = mesclarIndices(remoto, remoto, remoto);
  assert.strictEqual(r2.igualAoRemoto, true);
  console.log('OK: mesclagem entre computadores');

  // tombstones: delete survives merge even when base is missing/stale, unless re-created later
  const ti = new IndexStore(path.join(tmp, 'tomb.json'));
  ti.mkdirp('/Backup', true);
  ti.putFile('/Backup/a.txt', { size: 1, parts: [{ msgId: 1, size: 1 }], mtime: 100 });
  ti.putFile('/Backup/b.txt', { size: 1, parts: [{ msgId: 2, size: 1 }], mtime: 100 });
  ti.remove('/Backup/b.txt');
  assert.ok(ti.meta.tombstones && ti.meta.tombstones['/backup/b.txt'] > 0, 'remove records a tombstone');
  const rTomb = mesclarIndices(null, ti.toJSON(), mk([{ path: '/Backup', type: 'dir' }, f('/Backup/a.txt', 1, 100), f('/Backup/b.txt', 2, 100)]));
  assert.ok(!rTomb.json.nodes.some((n) => n.path === '/Backup/b.txt'), 'tombstone blocks resurrection without base');
  assert.strictEqual(rTomb.igualAoRemoto, false, 'new tombstone marks index dirty vs remote');
  const rRecreated = mesclarIndices(null, ti.toJSON(), mk([{ path: '/Backup', type: 'dir' }, f('/Backup/a.txt', 1, 100), f('/Backup/b.txt', 9, Date.now() + 5000)]));
  assert.ok(rRecreated.json.nodes.some((n) => n.path === '/Backup/b.txt'), 'newer re-upload beats older tombstone');
  assert.ok(!rRecreated.json.meta.tombstones?.['/backup/b.txt'], 're-upload clears stale tombstone');
  ti.putFile('/Backup/b.txt', { size: 2, parts: [{ msgId: 3, size: 2 }], mtime: Date.now() + 1000 });
  assert.ok(!ti.meta.tombstones?.['/backup/b.txt'], 'putFile clears tombstone locally');
  console.log('OK: tombstones prevent resurrection across merge');

  // reconciliarMensagensPrincipal: main-channel messages deleted on Telegram are removed from index with tombstones
  const ri = new IndexStore(path.join(tmp, 'reconcile.json'));
  ri.mkdirp('/Sub', true);
  ri.mkdirp('/ChannelFolder', true);
  ri.putFile('/root-hilang.txt', { size: 1, parts: [{ msgId: 10, size: 1 }], mtime: 100 });
  ri.putFile('/root-ada.txt', { size: 1, parts: [{ msgId: 11, size: 1 }], mtime: 100 });
  ri.putFile('/Sub/nested-hilang.txt', { size: 1, parts: [{ msgId: 12, size: 1 }], mtime: 100 });
  ri.putFile('/ChannelFolder/kept.txt', { size: 1, parts: [{ msgId: 13, size: 1, chat: { type: 'channel', id: '99' }, dono: true }], mtime: 100 });
  const tgRec = { async mensagensExistem(ref, ids) { assert.strictEqual(ref, null); return ids.map((id) => id === 11); } };
  const recRemoved = await reconciliarMensagensPrincipal(tgRec, ri, () => {});
  assert.strictEqual(recRemoved, 2, 'removes both missing main-channel files');
  assert.ok(!ri.get('/root-hilang.txt') && !ri.get('/Sub/nested-hilang.txt'));
  assert.ok(ri.get('/root-ada.txt') && ri.get('/ChannelFolder/kept.txt'));
  assert.ok(ri.meta.tombstones?.['/root-hilang.txt'] > 0, 'reconcile records tombstone');
  console.log('OK: reconciliarMensagensPrincipal removes deleted main-channel files');

  // migração das pastas de categoria em português -> inglês (só o índice muda)
  const mi = new IndexStore(path.join(tmp, 'mig.json'));
  for (const d of ['/Telegram/Chat A/Fotos', '/Telegram/Chat A/Vídeos', '/Fotos']) mi.mkdirp(d, true);
  mi.putFile('/Telegram/Chat A/Fotos/velha.jpg', { size: 3, parts: [{ msgId: 77, size: 3 }] });
  mi.putFile('/Telegram/Chat A/Vídeos/clipe.mp4', { size: 4, parts: [{ msgId: 78, size: 4 }] });
  mi.putFile('/Fotos/da-raiz.jpg', { size: 5, parts: [{ msgId: 79, size: 5 }] }); // pasta do usuário: não pode mexer
  const movidos = migrarCategorias(mi, null);
  assert.strictEqual(movidos, 2, 'as duas categorias em português viram inglês');
  assert.ok(mi.get('/Telegram/Chat A/Photos/velha.jpg'), 'arquivo migrado junto com a pasta');
  assert.ok(mi.get('/Telegram/Chat A/Videos/clipe.mp4'));
  assert.ok(!mi.get('/Telegram/Chat A/Fotos/velha.jpg'));
  assert.ok(mi.get('/Fotos/da-raiz.jpg'), 'pasta da raiz criada pelo usuário fica intacta');
  assert.strictEqual(mi.get('/Telegram/Chat A/Photos/velha.jpg').parts[0].msgId, 77, 'mesma mensagem, sem reenvio');
  assert.strictEqual(migrarCategorias(mi, null), 0, 'segunda execução não faz nada (idempotente)');
  console.log('OK: migração das categorias para inglês (idempotente)');

  // 6) infoMidia: GIF and round video note allowed only in folder channels (incluirCurtos), skipped in sync chats
  const mkDocMsg = (id, mimeType, attributes) => ({
    id, date: 1700000000,
    media: { document: { size: 12345, mimeType, attributes } },
  });
  const gifMsg = mkDocMsg(101, 'video/mp4', [new Api.DocumentAttributeVideo({ duration: 3, w: 320, h: 240 }), new Api.DocumentAttributeAnimated()]);
  const roundMsg = mkDocMsg(102, 'video/mp4', [new Api.DocumentAttributeVideo({ duration: 5, w: 240, h: 240, roundMessage: true })]);
  const stickerMsg = mkDocMsg(103, 'image/webp', [new Api.DocumentAttributeSticker({ alt: 'x', stickerset: new Api.InputStickerSetEmpty() })]);
  const voiceMsg = mkDocMsg(104, 'audio/ogg; codecs=opus', [new Api.DocumentAttributeAudio({ duration: 4, voice: true })]);
  assert.strictEqual(infoMidia(gifMsg), null, 'sync chat skips GIF');
  assert.strictEqual(infoMidia(roundMsg), null, 'sync chat skips round video note');
  assert.strictEqual(infoMidia(voiceMsg), null, 'sync chat skips voice note');
  assert.ok(infoMidia(gifMsg, { incluirCurtos: true })?.name.endsWith('.mp4'), 'folder channel imports GIF');
  assert.ok(infoMidia(roundMsg, { incluirCurtos: true })?.name.endsWith('.mp4'), 'folder channel imports round video note');
  assert.ok(infoMidia(voiceMsg, { incluirCurtos: true })?.name.endsWith('.ogg'), 'folder channel imports voice note');
  assert.strictEqual(infoMidia(stickerMsg, { incluirCurtos: true }), null, 'sticker still skipped');
  console.log('OK: infoMidia incluirCurtos allows GIF/round video/voice only in folder channels');

  // 7) findLatestIndex never rolls back to an older message when search lags
  const mkIdxMsg = (id) => ({ id, media: { document: { attributes: [new Api.DocumentAttributeFilename({ fileName: INDEX_FILE_NAME })] } } });
  const tgStub = Object.create(TelegramStorage.prototype);
  tgStub.peer = 'main';
  let downloaded = 0;
  tgStub.client = {
    async getMessages(_peer, opts) {
      // Simulate Telegram search lag: search returns only stale id 140, while timeline has 145
      if (opts.search) return [mkIdxMsg(140)];
      return [mkIdxMsg(145), mkIdxMsg(140)];
    },
    async downloadMedia(m) { downloaded++; return Buffer.from(JSON.stringify({ rev: m.id, nodes: [], meta: {} })); },
  };
  const idxR1 = await tgStub.findLatestIndex(145);
  assert.strictEqual(idxR1.igual, true, 'finds newest index from timeline without stale search rollback');
  assert.strictEqual(downloaded, 0, 'does not download when newest matches conhecido');

  // Even if timeline only shows older id 140 < conhecido 145, must not roll back
  tgStub.client.getMessages = async () => [mkIdxMsg(140)];
  const idxR2 = await tgStub.findLatestIndex(145);
  assert.strictEqual(idxR2.igual, true, 'never treats older msgId < conhecido as newer remote');
  assert.strictEqual(downloaded, 0, 'does not download older index');
  console.log('OK: findLatestIndex prevents stale index rollback');

  fs.rmSync(tmp, { recursive: true, force: true });
  console.log('ALL OK');
})().catch((e) => { console.error('FAILED:', e); process.exit(1); });
