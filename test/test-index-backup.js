'use strict';
// Index safety net (src/index-store.js): saveNow keeps two previous copies (.bak, .bak1) and
// load() falls back to them when the main index file is damaged or missing.
const assert = require('assert');
const os = require('os');
const path = require('path');
const fs = require('fs');
const { IndexStore } = require('../src/index-store');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'tdidx-'));

(async () => {
  const file = path.join(tmp, 'indice.json');
  const logs = [];
  const idx = new IndexStore(file, { log: (m) => logs.push(m) });

  // three revisions -> main + .bak + .bak1
  idx.mkdirp('/Pasta', true);
  idx.putFile('/Pasta/a.txt', { size: 1, parts: [{ msgId: 1, size: 1 }], mtime: 100 });
  idx.saveNow();
  idx.putFile('/Pasta/b.txt', { size: 2, parts: [{ msgId: 2, size: 2 }], mtime: 200 });
  idx.saveNow();
  idx.putFile('/Pasta/c.txt', { size: 3, parts: [{ msgId: 3, size: 3 }], mtime: 300 });
  idx.saveNow();
  assert.ok(fs.existsSync(file) && fs.existsSync(file + '.bak') && fs.existsSync(file + '.bak1'));
  assert.ok(!fs.existsSync(file + '.tmp'), 'no temp file left behind');

  const main = JSON.parse(fs.readFileSync(file, 'utf8'));
  const bak = JSON.parse(fs.readFileSync(file + '.bak', 'utf8'));
  const bak1 = JSON.parse(fs.readFileSync(file + '.bak1', 'utf8'));
  assert.deepStrictEqual(main.nodes.filter((n) => n.type === 'file').map((n) => n.path).sort(), ['/Pasta/a.txt', '/Pasta/b.txt', '/Pasta/c.txt']);
  assert.deepStrictEqual(bak.nodes.filter((n) => n.type === 'file').map((n) => n.path).sort(), ['/Pasta/a.txt', '/Pasta/b.txt']);
  assert.deepStrictEqual(bak1.nodes.filter((n) => n.type === 'file').map((n) => n.path).sort(), ['/Pasta/a.txt']);
  console.log('OK: saveNow rotates main -> .bak -> .bak1');

  // normal load: no fallback
  const ok = new IndexStore(file, { log: (m) => logs.push(m) });
  assert.strictEqual(ok.load(), true);
  assert.strictEqual(ok.restoredFrom, null);
  assert.strictEqual(logs.filter((m) => /restored/i.test(m)).length, 0);
  console.log('OK: healthy index loads from the main file');

  // corrupt main file -> falls back to .bak and says so
  fs.writeFileSync(file, '{ broken json');
  const rec = new IndexStore(file, { log: (m) => logs.push(m) });
  assert.strictEqual(rec.load(), true);
  assert.strictEqual(rec.restoredFrom, file + '.bak');
  assert.ok(rec.get('/Pasta/b.txt') && !rec.get('/Pasta/c.txt'), 'restored the previous revision');
  assert.ok(logs.some((m) => /damaged; restored it from indice\.json\.bak/.test(m)), 'damage is logged');
  console.log('OK: corrupt main file is restored from .bak with a log line');

  // main and .bak corrupt -> .bak1
  fs.writeFileSync(file + '.bak', 'not json either');
  const rec2 = new IndexStore(file, { log: () => {} });
  assert.strictEqual(rec2.load(), true);
  assert.strictEqual(rec2.restoredFrom, file + '.bak1');
  assert.ok(rec2.get('/Pasta/a.txt') && !rec2.get('/Pasta/b.txt'));
  console.log('OK: second fallback to .bak1');

  // nothing readable -> false, no throw
  fs.writeFileSync(file + '.bak1', '[]');
  const rec3 = new IndexStore(file, { log: () => {} });
  assert.strictEqual(rec3.load(), false);
  console.log('OK: unreadable index returns false instead of throwing');

  // missing file on a fresh install -> false, no damage log
  const freshLogs = [];
  const fresh = new IndexStore(path.join(tmp, 'novo', 'indice.json'), { log: (m) => freshLogs.push(m) });
  assert.strictEqual(fresh.load(), false);
  assert.strictEqual(freshLogs.length, 0);
  console.log('OK: fresh install loads silently as empty');

  console.log('\nALL INDEX BACKUP TESTS PASSED');
  process.exit(0);
})().catch((e) => { console.error('FAILED:', e); process.exit(1); });
