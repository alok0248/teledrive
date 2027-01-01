// Loads the real renderer in a hidden window and checks the "newer version" banner:
// it must show only when the main process reports a newer release, link out, and stay hidden
// once the user skips that version.
// Run: node_modules/electron/dist/electron.exe build/verify-update-banner.js
'use strict';
const path = require('path');
const { app, BrowserWindow } = require('electron');

app.disableHardwareAcceleration();

const PROBE = `(async () => {
  const { render, checarAtualizacao } = await import('./app.js');
  window.confirm = () => true; // the download button asks for confirmation first
  const el = (id) => document.getElementById(id);
  const vis = (id) => !el(id).classList.contains('oculto');
  const out = {};
  const base = { status: 'desconectado', hasApi: true, variante: 'public', user: null, qr: null, sync: { pastas: [] }, stats: { bytes: 0, files: 0, dirs: 0 }, freeLetters: ['T', 'U'], letter: 'T', miniaturas: null, previas: null, cifra: null, apiKey: null, winfsp: true, channel: null, activity: [], log: [], versao: '0.10.0' };

  // 0) at load the stub answered { ok: true, data: {} }: no banner
  render(base);
  out.noUpdate = { hidden: !vis('avisoAtualizacao'), footer: el('versaoApp').textContent };

  // 1) a newer release is offered
  window.api.__setResposta('verificarAtualizacao', { ok: true, data: { disponivel: true, atual: '0.10.0', versao: '0.11.0', url: 'https://github.com/headhuntrr/Tele2Drive/releases/tag/v0.11.0' } });
  await checarAtualizacao();
  out.offered = {
    visible: vis('avisoAtualizacao'),
    text: el('txtAtualizacao').textContent,
    mentionsNew: el('txtAtualizacao').textContent.includes('0.11.0'),
    mentionsCurrent: el('txtAtualizacao').textContent.includes('0.10.0'),
    versaoNoDataset: el('avisoAtualizacao').dataset.versao,
    downloadVisible: vis('btBaixarAtualizacao'),
    skipVisible: vis('btIgnorarAtualizacao'),
  };

  // 2) Download asks the main process to download and open the installer (after confirming)
  window.api.__limparChamadas();
  el('btBaixarAtualizacao').click();
  await new Promise((r) => setTimeout(r, 120));
  out.download = {
    chamou: window.api.__chamadas().filter((c) => c.canal === 'baixarEInstalarAtualizacao').length,
  };

  // 3) Skip hides the banner and records the skipped version
  window.api.__limparChamadas();
  el('btIgnorarAtualizacao').click();
  await new Promise((r) => setTimeout(r, 120));
  const ignorar = window.api.__chamadas().find((c) => c.canal === 'ignorarAtualizacao');
  out.skip = {
    hidden: !vis('avisoAtualizacao'),
    chamou: !!ignorar,
    versaoEnviada: ignorar && ignorar.args[0],
  };

  // 4) nothing newer: the banner stays hidden even if it was shown before
  window.api.__setResposta('verificarAtualizacao', { ok: true, data: { disponivel: false, atual: '0.10.0' } });
  await checarAtualizacao();
  out.nothingNew = { hidden: !vis('avisoAtualizacao') };

  return out;
})().catch((e) => ({ erro: String((e && e.stack) || e) }))`;

app.whenReady().then(async () => {
  const win = new BrowserWindow({
    show: false,
    width: 1100,
    height: 800,
    webPreferences: { preload: path.join(__dirname, 'stub-preload.js'), contextIsolation: true, nodeIntegration: false },
  });
  await win.loadFile(path.join(__dirname, '..', 'renderer', 'index.html'));
  win.webContents.on('console-message', (_e, level, msg) => { if (level >= 2) console.log('[page]', msg); });

  let out;
  try {
    out = await win.webContents.executeJavaScript(PROBE, true);
  } catch (e) {
    console.log('PROBE FAILED:', e.message);
    app.exit(1);
    return;
  }
  if (out && out.erro) { console.log('PROBE FAILED:', out.erro); app.exit(1); return; }

  const esperado = {
    noUpdate: { hidden: true, footer: 'v0.10.0' },
    offered: { visible: true, mentionsNew: true, mentionsCurrent: true, versaoNoDataset: '0.11.0', downloadVisible: true, skipVisible: true },
    download: { chamou: 1 },
    skip: { hidden: true, chamou: true, versaoEnviada: '0.11.0' },
    nothingNew: { hidden: true },
  };

  let falhas = 0;
  for (const [caso, campos] of Object.entries(esperado)) {
    for (const [campo, valor] of Object.entries(campos)) {
      const real = out[caso] && out[caso][campo];
      const ok = JSON.stringify(real) === JSON.stringify(valor);
      if (!ok) { falhas++; console.log(`FAIL ${caso}.${campo}: esperado ${JSON.stringify(valor)}, veio ${JSON.stringify(real)}`); }
    }
  }
  if (!falhas) console.log('ALL OK: update banner shows only for newer releases, links out and honours skip');
  else console.log(`${falhas} check(s) failed`);
  app.exit(falhas ? 1 : 0);
});
