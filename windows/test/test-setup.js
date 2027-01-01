'use strict';
// First setup after login (what to sync, which Telegram folders to keep) and the data-safety
// guarantees: syncing, merging, cleaning up and deleting in the default mode never destroy
// anything on Telegram.
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const { Engine } = require('../src/engine');
const { IndexStore } = require('../src/index-store');
const { importarConversas, mesclarIndices } = require('../src/sync');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdsetup-'));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  // ---------- 1) when the setup screen is needed ----------
  const e = new Engine({ dataDir: path.join(tmp, 'd1'), rclonePath: 'x', config: {}, saveConfig: () => {} });
  assert.strictEqual(e._definirSetupPendente(), true, 'a brand-new account asks what to sync');
  assert.strictEqual(e.state().sync.setupNeeded, true);
  assert.strictEqual(e.setupNeeded, true);
  e.index.mkdirp('/old', true);
  e.index.putFile('/old/a.txt', { size: 1, parts: [{ msgId: 1, size: 1 }], mtime: 1 });
  assert.strictEqual(e._definirSetupPendente(), false, 'an existing drive is already set up');
  assert.ok(e.index.meta.setup && e.index.meta.setup.done, 'existing drive is marked as set up');
  assert.strictEqual(e.setupNeeded, false);
  const e1b = new Engine({ dataDir: path.join(tmp, 'd1b'), rclonePath: 'x', config: {}, saveConfig: () => {} });
  e1b.index.meta.setup = { done: true, at: 5 };
  assert.strictEqual(e1b._definirSetupPendente(), false, 'the setup choice is remembered');
  console.log('OK: first setup asked only for a brand-new account');

  // ---------- 2) candidates: own channels are folders, chats stay chats ----------
  const e2 = new Engine({ dataDir: path.join(tmp, 'd2'), rclonePath: 'x', config: {}, saveConfig: () => {} });
  e2._definirSetupPendente();
  let detectou = 0;
  e2.pastas.detectar = async () => { detectou++; };
  e2.pastas.importar = async () => 0;
  e2.sincronizar = () => Promise.resolve(0);
  e2.tg = {
    peer: { channelId: '999' },
    listarConversas: async () => ([
      { key: 'self', title: 'Saved Messages', kind: 'salvas', ref: { type: 'self' }, criador: true },
      { key: 'c11', title: 'software', kind: 'canal', ref: { type: 'channel', id: '11', hash: 'h11' }, criador: true, privado: true },
      { key: 'c22', title: 'Some group', kind: 'grupo', ref: { type: 'channel', id: '22', hash: 'h22' }, criador: false, privado: true, arquivado: true },
    ]),
  };
  const cand = await e2.listarSetup();
  assert.strictEqual(cand.needed, true);
  assert.deepStrictEqual(cand.pastas.map((p) => [p.title, p.path, p.on]), [['software', '/software', true]], 'own private channels are offered as drive folders, kept by default');
  assert.deepStrictEqual(cand.conversas.map((c) => [c.key, c.on]), [['self', true], ['c22', false]], 'Saved Messages starts checked, joined chats stay unchecked');
  await e2.cicloPastas(false);
  assert.strictEqual(detectou, 0, 'folder detection waits for the setup choice');
  console.log('OK: setup offers Telegram folders and chats with safe defaults');

  // ---------- 3) finishing the setup saves the choice and excludes what was unchecked ----------
  const info = await e2.concluirSetup({
    pastas: [
      { key: 'c11', title: 'software', ref: { type: 'channel', id: '11', hash: 'h11' }, on: false },
      { key: 'c12', title: 'Keep me', ref: { type: 'channel', id: '12', hash: 'h12' }, on: true },
    ],
    conversas: [
      { key: 'self', title: 'Saved Messages', kind: 'salvas', ref: { type: 'self' }, on: true },
      { key: 'c22', title: 'Some group', kind: 'grupo', ref: { type: 'channel', id: '22', hash: 'h22' }, on: false },
    ],
  });
  assert.strictEqual(info.setupNeeded, false);
  assert.ok(e2.index.meta.setup.done, 'setup marked as done');
  assert.strictEqual(e2.index.meta.exclude['/software'] && e2.index.meta.exclude['/software'].on, true, 'unchecked Telegram folder is excluded (files stay on Telegram)');
  assert.ok(!e2.index.meta.exclude['/keep me'], 'checked folder is not excluded');
  assert.strictEqual(e2.index.meta.sync.chats.self.on, true, 'selected chat is saved for sync');
  assert.strictEqual(e2.index.meta.sync.chats.c22, undefined, 'unchecked chat is not synced');
  assert.strictEqual(e2._definirSetupPendente(), false, 'setup is never asked again');
  detectou = 0;
  await e2.cicloPastas(false);
  assert.strictEqual(detectou, 1, 'after setup the folder check runs normally');
  // the setup choice travels to other computers in the merged index
  const mergeSetup = mesclarIndices(null, { rev: 1, nodes: [], meta: { setup: { done: true, at: 5 } } }, { rev: 1, nodes: [], meta: {} });
  assert.ok(mergeSetup.json.meta.setup && mergeSetup.json.meta.setup.done, 'setup choice is part of the merged index');
  assert.strictEqual(mergeSetup.igualAoRemoto, false, 'a different setup flag marks the index dirty');
  console.log('OK: finishing setup stores chats, excludes unchecked folders and syncs the flag');

  // ---------- 4) default delete mode keeps every Telegram message ----------
  const e3 = new Engine({ dataDir: path.join(tmp, 'd3'), rclonePath: 'x', config: {}, saveConfig: () => {} });
  const apagadas = [];
  e3.tg = {
    peer: { channelId: '1' },
    deleteMessages: async (ids, ref) => { apagadas.push(...ids.map((i) => (ref ? ref.id + ':' : 'tdc:') + i)); },
    encaminhar: async () => [],
  };
  e3.index.mkdirp('/Docs', true);
  e3.index.putFile('/Docs/a.pdf', { size: 3, parts: [{ msgId: 7, size: 3, chat: { type: 'channel', id: '55', hash: 'h' }, dono: true }], mtime: 1 });
  e3.index.putFile('/root.bin', { size: 3, parts: [{ msgId: 8, size: 3 }], mtime: 1 });
  await e3.apagarCaminho('/Docs/a.pdf');
  await e3.apagarCaminho('/root.bin');
  assert.deepStrictEqual(apagadas, [], 'removing from the drive in the default mode deletes nothing on Telegram');
  assert.ok(!e3.index.get('/Docs/a.pdf') && !e3.index.get('/root.bin'), 'files leave the drive');
  // the explicit permanent mode still deletes on Telegram
  e3.index.putFile('/perm.bin', { size: 1, parts: [{ msgId: 9, size: 1 }], mtime: 1 });
  e3.setDeleteConfig({ modo: 'telegram' });
  await e3.apagarCaminho('/perm.bin');
  assert.ok(apagadas.includes('tdc:9'), 'only the explicit permanent mode deletes the Telegram message');
  console.log('OK: default delete keeps Telegram messages; permanent delete still works');

  // ---------- 5) a scan cut short never moves the chat cursor past unseen messages ----------
  const idx = new IndexStore(path.join(tmp, 'cancel.json'));
  const msgs = [
    { id: 50, date: 1700000500, info: { name: 'c.jpg', size: 1, mime: 'image/jpeg' } },
    { id: 49, date: 1700000400, info: { name: 'b.jpg', size: 1, mime: 'image/jpeg' } },
    { id: 48, date: 1700000300, info: { name: 'a.jpg', size: 1, mime: 'image/jpeg' } },
  ];
  let vistos = 0;
  const tgC = {
    async *varrerMidia(ref, minId) { for (const m of msgs) { if (m.id <= minId) continue; vistos++; yield { msg: { id: m.id, date: m.date }, info: m.info }; } },
  };
  const chatC = { key: 'self', title: 'Saved', kind: 'salvas', ref: { type: 'self' }, on: true, lastId: 0 };
  await importarConversas(tgC, idx, [chatC], { cancelado: () => vistos > 1 });
  assert.strictEqual(chatC.lastId, 0, 'cursor stays put when the scan is cut short');
  assert.ok(idx.get('/Telegram/Saved/Photos/c.jpg'), 'files seen before the cut stay in the drive');
  await importarConversas(tgC, idx, [chatC]);
  assert.strictEqual(chatC.lastId, 50, 'a full scan moves the cursor to the newest message');
  assert.ok(idx.get('/Telegram/Saved/Photos/a.jpg') && idx.get('/Telegram/Saved/Photos/b.jpg'));
  console.log('OK: a cancelled sync never skips messages');

  // ---------- 6) index copies in the channel: the last three are kept ----------
  const e4 = new Engine({ dataDir: path.join(tmp, 'd4'), rclonePath: 'x', config: {}, saveConfig: () => {} });
  let nextId = 100;
  const apagadasIdx = [];
  e4.tg = {
    peer: { channelId: '1' },
    findLatestIndex: async () => null,
    backupIndex: async () => nextId++,
    deleteMessages: async (ids) => { apagadasIdx.push(...ids); },
  };
  e4.index.mkdirp('/x', true);
  e4.index.putFile('/x/f.txt', { size: 1, parts: [{ msgId: 1, size: 1 }], mtime: 1 });
  await e4.backupNow();
  await e4.backupNow();
  await e4.backupNow();
  assert.deepStrictEqual(apagadasIdx, [], 'older index copies stay while fewer than three exist');
  await e4.backupNow();
  assert.deepStrictEqual(apagadasIdx, [100], 'only the oldest copy is deleted; the last three are kept');
  assert.deepStrictEqual(e4.config.indexBackupIds, [101, 102, 103]);
  console.log('OK: index backups keep the last three copies in the channel');

  // ---------- 7) sign out keeps a safety copy; same account restores it, another account never sees it ----------
  const dir5 = path.join(tmp, 'd5');
  fs.mkdirSync(dir5, { recursive: true });
  const cfg5 = { session: 'S', apiId: '1', apiHash: 'a'.repeat(32), channel: { id: '777', hash: 'h', title: 'TeleDrive' } };
  const e5 = new Engine({ dataDir: dir5, rclonePath: 'x', config: cfg5, saveConfig: () => {} });
  e5.index.mkdirp('/Docs', true);
  e5.index.putFile('/Docs/keep.txt', { size: 1, parts: [{ msgId: 5, size: 1 }], mtime: 1 });
  e5.index.saveNow();
  e5.user = { id: '42', name: 'Tester' };
  e5.tg = { peer: { channelId: '777' }, connect: async () => {}, logout: async () => {}, disconnect: () => {} };
  e5.shutdown = async () => {};
  await e5.logout();
  assert.ok(fs.existsSync(path.join(dir5, 'indice-anterior.json')), 'safety copy kept on sign out');
  assert.ok(!fs.existsSync(path.join(dir5, 'indice.json')), 'active index cleared on sign out');
  assert.strictEqual(cfg5.copiaIndiceDe, '42');

  const e6 = new Engine({ dataDir: dir5, rclonePath: 'x', config: cfg5, saveConfig: () => {} });
  e6.user = { id: '42' };
  e6.tg = { peer: { channelId: '777' }, findLatestIndex: async () => null };
  await e6._loadIndex(false);
  assert.ok(e6.index.get('/Docs/keep.txt'), 'same account gets the index back from the local safety copy');

  const dir5b = path.join(tmp, 'd5b');
  fs.mkdirSync(dir5b, { recursive: true });
  fs.copyFileSync(path.join(dir5, 'indice-anterior.json'), path.join(dir5b, 'indice-anterior.json'));
  const e7 = new Engine({ dataDir: dir5b, rclonePath: 'x', config: { ...cfg5, copiaIndiceDe: '42' }, saveConfig: () => {} });
  e7.user = { id: '99' };
  e7.tg = { peer: { channelId: '888' }, findLatestIndex: async () => null };
  await e7._loadIndex(false);
  assert.ok(!e7.index.get('/Docs/keep.txt'), 'another account never inherits the previous account index');
  console.log('OK: sign-out safety copy and account isolation');

  await sleep(50);
  fs.rmSync(tmp, { recursive: true, force: true });
  console.log('ALL OK');
  process.exit(0);
})().catch((e) => { console.error('FAILED:', e); process.exit(1); });
