'use strict';
// Offline tests for src/atualizacao.js: version comparison, cache interval and the decision to
// show the banner. No network: the release fetch is injected.
const assert = require('assert');
const A = require('../src/atualizacao');

let n = 0;
function ok(nome, cond) {
  assert.ok(cond, nome);
  n++;
  console.log('OK: ' + nome);
}

// --- parseVersao -----------------------------------------------------------------------------
assert.deepStrictEqual(A.parseVersao('0.11.0'), [0, 11, 0]);
assert.deepStrictEqual(A.parseVersao('v0.11.0'), [0, 11, 0]);
assert.deepStrictEqual(A.parseVersao('1.2.3-beta.4'), [1, 2, 3]);
assert.strictEqual(A.parseVersao('nightly'), null);
assert.strictEqual(A.parseVersao(''), null);
assert.strictEqual(A.parseVersao(null), null);
ok('parseVersao: "v0.11.0" -> [0,11,0], "1.2.3-beta.4" -> [1,2,3], "nightly" -> null', true);

// --- comparar --------------------------------------------------------------------------------
assert.strictEqual(A.comparar('0.10.0', '0.10.0'), 0);
assert.strictEqual(A.comparar('0.10.0', '0.11.0'), -1);
assert.strictEqual(A.comparar('0.11.0', '0.10.0'), 1);
assert.strictEqual(A.comparar('v0.9.9', 'v0.10.0'), -1, 'numeric, not lexicographic');
assert.strictEqual(A.comparar('0.10.0', '0.10.1'), -1);
assert.strictEqual(A.comparar('1.0.0', '0.99.99'), 1);
assert.strictEqual(A.comparar('garbage', '0.10.0'), 0, 'unparseable compares as equal');
ok('comparar: numeric ordering, v prefix ignored, unparseable is neutral', true);

// --- precisaChecar ---------------------------------------------------------------------------
const agora = 1_700_000_000_000;
assert.strictEqual(A.precisaChecar(null, agora), true);
assert.strictEqual(A.precisaChecar({}, agora), true);
assert.strictEqual(A.precisaChecar({ checadoEm: agora - 1000 }, agora), false, 'fresh cache');
assert.strictEqual(A.precisaChecar({ checadoEm: agora - A.INTERVALO_MS }, agora), true, 'exactly at the interval');
assert.strictEqual(A.precisaChecar({ checadoEm: agora - A.INTERVALO_MS - 1 }, agora), true, 'past the interval');
assert.strictEqual(A.INTERVALO_MS, 60 * 60 * 1000, 'default interval is 1 hour');
assert.strictEqual(A.precisaChecar({ checadoEm: agora - 1000 }, agora, 500), true, 'custom interval');
ok('precisaChecar: no cache -> check, fresh -> skip, 1h -> check again', true);

// --- avaliar ---------------------------------------------------------------------------------
const cache = { tag: 'v0.11.0', url: 'https://github.com/headhuntrr/Tele2Drive/releases/tag/v0.11.0' };
assert.deepStrictEqual(
  A.avaliar({ atual: '0.10.0', cache }),
  { versao: '0.11.0', url: cache.url },
  'newer release is offered',
);
assert.strictEqual(A.avaliar({ atual: '0.11.0', cache }), null, 'same version: nothing to show');
assert.strictEqual(A.avaliar({ atual: '0.12.0', cache }), null, 'running a newer build: nothing to show');
assert.strictEqual(A.avaliar({ atual: '0.10.0', cache: null }), null, 'no cache: nothing to show');
assert.strictEqual(A.avaliar({ atual: '0.10.0', cache: { tag: 'v0.11.0' }, ignorada: '0.11.0' }), null,
  'skipped version stays hidden');
assert.deepStrictEqual(
  A.avaliar({ atual: '0.10.0', cache: { tag: 'v0.11.1' }, ignorada: '0.11.0' }),
  { versao: '0.11.1', url: A.URL_PREFIXO + 'v0.11.1' },
  'a newer release than the skipped one shows again',
);
ok('avaliar: offers only newer versions, honours "skip this version", rebuilds a missing url', true);

// --- buscarRelease (injected fetch) -----------------------------------------------------------
(async () => {
  const r = await A.buscarRelease({ fetchJson: async () => ({ tag_name: 'v0.11.0', html_url: 'https://x/y' }) });
  assert.deepStrictEqual(r, { tag: 'v0.11.0', url: 'https://x/y' });

  const semUrl = await A.buscarRelease({ fetchJson: async () => ({ tag_name: 'v0.11.0' }) });
  assert.strictEqual(semUrl.url, A.URL_PREFIXO + 'v0.11.0', 'falls back to the release tag url');

  for (const [nome, resposta] of [
    ['draft', { tag_name: 'v0.11.0', draft: true }],
    ['prerelease', { tag_name: 'v0.11.0', prerelease: true }],
    ['bad tag', { tag_name: 'nightly' }],
    ['null body', null],
  ]) {
    let estourou = false;
    try { await A.buscarRelease({ fetchJson: async () => resposta }); } catch { estourou = true; }
    assert.ok(estourou, `${nome} must be rejected`);
  }
  ok('buscarRelease: rejects draft/prerelease/unparseable tags and falls back to the tag url', true);

  console.log(`\nTUDO OK (${n} blocos, atualizacao)`);
})().catch((e) => { console.error('FAILED:', e.message); process.exit(1); });
