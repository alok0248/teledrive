'use strict';
// Looks for a newer GitHub release and decides whether to tell the user about it.
// No Electron here on purpose: the network call is injectable and the rest is pure, so it can be
// tested in plain node (test/test-atualizacao.js).

const https = require('https');
const fs = require('fs');

const REPO = 'alok0248/teledrive';
const INTERVALO_MS = 60 * 60 * 1000;        // check at most once an hour
const TIMEOUT_MS = 8000;
const URL_PREFIXO = `https://github.com/${REPO}/releases/tag/`;
const API_URL = `https://api.github.com/repos/${REPO}/releases/latest`;

// "v0.11.0" -> [0, 11, 0]; anything unparseable -> null
function parseVersao(v) {
  const m = String(v == null ? '' : v).trim().replace(/^v/i, '').match(/^(\d+)\.(\d+)\.(\d+)/);
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : null;
}

// -1 when a < b, 0 when equal (or either side unparseable), 1 when a > b
function comparar(a, b) {
  const pa = parseVersao(a);
  const pb = parseVersao(b);
  if (!pa || !pb) return 0;
  for (let i = 0; i < 3; i++) {
    if (pa[i] !== pb[i]) return pa[i] < pb[i] ? -1 : 1;
  }
  return 0;
}

// The cache is only good while it is younger than the interval.
function precisaChecar(cache, agora = Date.now(), intervalo = INTERVALO_MS) {
  const t = Number(cache && cache.checadoEm);
  if (!Number.isFinite(t) || t <= 0) return true;
  return agora - t >= intervalo;
}

// What to show the user: null, or { versao, url } for a release newer than the running one.
// A version the user chose to skip stays hidden until something even newer shows up.
function avaliar({ atual, cache, ignorada }) {
  if (!cache || !cache.tag) return null;
  if (comparar(cache.tag, atual) <= 0) return null;
  if (ignorada && comparar(ignorada, cache.tag) >= 0) return null;
  return {
    versao: String(cache.tag).replace(/^v/i, ''),
    url: cache.url || URL_PREFIXO + cache.tag,
  };
}

// GET a JSON document. Follows one redirect (api.github.com does not need it today, but a
// self-hosted mirror might), fails on any non-200 and on timeouts.
function httpJson(url, { timeout = TIMEOUT_MS } = {}) {
  return new Promise((resolve, reject) => {
    const pedido = (alvo, saltos) => {
      const req = https.get(alvo, {
        headers: {
          'User-Agent': 'TeleDrive-update-check',
          Accept: 'application/vnd.github+json',
        },
        timeout,
      }, (res) => {
        if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location && saltos > 0) {
          res.resume();
          return pedido(res.headers.location, saltos - 1);
        }
        if (res.statusCode !== 200) {
          res.resume();
          return reject(new Error(`HTTP ${res.statusCode}`));
        }
        let corpo = '';
        res.setEncoding('utf8');
        res.on('data', (c) => { corpo += c; if (corpo.length > 512 * 1024) req.destroy(new Error('response too large')); });
        res.on('end', () => {
          try { resolve(JSON.parse(corpo)); } catch (e) { reject(new Error('invalid JSON')); }
        });
      });
      req.on('timeout', () => req.destroy(new Error('timeout')));
      req.on('error', reject);
    };
    pedido(url, 1);
  });
}

// Newest published, non-prerelease release. Returns { tag, url } or throws.
async function buscarRelease({ fetchJson } = {}) {
  const pegar = fetchJson || httpJson;
  const j = await pegar(API_URL);
  if (!j || typeof j !== 'object') throw new Error('empty response');
  if (j.draft || j.prerelease) throw new Error('latest release is a draft or prerelease');
  if (!parseVersao(j.tag_name)) throw new Error(`unexpected tag: ${j.tag_name}`);
  const out = { tag: String(j.tag_name), url: j.html_url || URL_PREFIXO + j.tag_name };
  if (Array.isArray(j.assets)) {
    out.assets = j.assets
      .filter((a) => a && a.name && (a.browser_download_url || a.url))
      .map((a) => ({ name: String(a.name), url: String(a.browser_download_url || a.url), size: Number(a.size) || 0 }));
  }
  return out;
}

// Picks the Windows installer from the release assets ("...-setup.exe"); public builds prefer
// the public installer so it installs over the same product (same settings and install folder).
function escolherAsset(assets, variant) {
  const list = Array.isArray(assets) ? assets : [];
  const exes = list.filter((a) => /\.exe$/i.test(a.name) && /setup/i.test(a.name));
  const isPub = (a) => /public/i.test(a.name);
  return exes.find((a) => (variant === 'public' ? isPub(a) : !isPub(a))) || exes.find(isPub) || exes[0] || null;
}

// Downloads a release asset to destino (follows GitHub's redirects), calling onProgress(done, total).
function baixarArquivo(url, destino, onProgress) {
  return new Promise((resolve, reject) => {
    const baixar = (alvo, saltos) => {
      const req = https.get(alvo, {
        headers: { 'User-Agent': 'TeleDrive-update', Accept: 'application/octet-stream' },
        timeout: 30000,
      }, (res) => {
        if (res.statusCode >= 300 && res.statusCode < 400 && res.headers.location && saltos > 0) {
          res.resume();
          return baixar(new URL(res.headers.location, alvo).toString(), saltos - 1);
        }
        if (res.statusCode !== 200) { res.resume(); return reject(new Error(`HTTP ${res.statusCode}`)); }
        const total = Number(res.headers['content-length']) || 0;
        let done = 0;
        let acabou = false;
        const ws = fs.createWriteStream(destino);
        const falhar = (e) => {
          if (acabou) return;
          acabou = true;
          try { ws.destroy(); } catch { }
          try { fs.rmSync(destino, { force: true }); } catch { }
          reject(e);
        };
        res.on('data', (c) => { done += c.length; if (onProgress) onProgress(done, total); });
        res.on('error', falhar);
        res.on('aborted', () => falhar(new Error('download interrupted')));
        ws.on('error', falhar);
        ws.on('finish', () => {
          if (acabou) return;
          acabou = true;
          if (done === 0) { try { fs.rmSync(destino, { force: true }); } catch { } return reject(new Error('empty download')); }
          resolve({ file: destino, size: done });
        });
        res.pipe(ws);
      });
      req.on('timeout', () => req.destroy(new Error('timeout')));
      req.on('error', reject);
    };
    baixar(url, 4);
  });
}

module.exports = {
  REPO, INTERVALO_MS, API_URL, URL_PREFIXO,
  parseVersao, comparar, precisaChecar, avaliar, httpJson, buscarRelease, escolherAsset, baixarArquivo,
};
