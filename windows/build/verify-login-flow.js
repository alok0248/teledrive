// Loads the real renderer in a hidden window and checks the login flow states.
// Run: node_modules/electron/dist/electron.exe build/verify-login-flow.js
'use strict';
const path = require('path');
const { app, BrowserWindow } = require('electron');

app.disableHardwareAcceleration();

const PROBE = `(async () => {
  const { render } = await import('./app.js');
  const el = (id) => document.getElementById(id);
  const vis = (id) => !el(id).classList.contains('oculto');
  const nav = document.querySelector('nav');
  const out = {};
  const base = { status: 'desconectado', hasApi: false, variante: 'public', user: null, qr: null, sync: { pastas: [] }, stats: { bytes: 0, files: 0, dirs: 0 }, freeLetters: ['T', 'U'], letter: 'T', miniaturas: null, previas: null, cifra: null, apiKey: null, winfsp: true, channel: null, activity: [], log: [] };

  // 1) public build, first run: nothing but the key form, no nav in the header
  render({ ...base });
  out.publicFirstRun = {
    navHidden: nav.classList.contains('oculto'),
    setupMode: el('telaLogin').classList.contains('modo-chave'),
    keyForm: vis('passoChave'),
    qrHidden: !vis('passoQr'),
    tabsHidden: !vis('abas'),
    changeKeyHidden: !vis('linhaTrocarChave'),
    loginScreen: vis('telaLogin'),
  };

  // 2) public build after the key was saved: QR login, still no nav, escape hatch present
  render({ ...base, hasApi: true });
  out.publicWithKey = {
    navHidden: nav.classList.contains('oculto'),
    setupMode: el('telaLogin').classList.contains('modo-chave'),
    keyFormHidden: !vis('passoChave'),
    qr: vis('passoQr'),
    tabs: vis('abas'),
    changeKey: vis('linhaTrocarChave'),
  };

  // 3) personal build (key built in): same QR screen, no change-key link
  render({ ...base, hasApi: true, variante: 'personal' });
  out.personalFirstRun = {
    navHidden: nav.classList.contains('oculto'),
    qr: vis('passoQr'),
    changeKeyHidden: !vis('linhaTrocarChave'),
    setupMode: el('telaLogin').classList.contains('modo-chave'),
  };

  // 4) signed in: full header with Drive / Sync / Options / Log
  render({ ...base, status: 'conectado', hasApi: true, user: { name: 'Tester' }, sync: { pastas: [], setupNeeded: false } });
  out.signedIn = {
    nav: !nav.classList.contains('oculto'),
    navButtons: [...document.querySelectorAll('.nav')].filter((b) => !b.classList.contains('oculto')).map((b) => b.textContent),
    driveScreen: vis('telaUnidade'),
    setupMode: el('telaLogin').classList.contains('modo-chave'),
  };

  // 4b) first sign-in of a new account: the setup screen owns the window and the nav is hidden
  window.api.__setResposta('listarSetup', { ok: true, data: {
    needed: true,
    pastas: [{ key: 'c1', title: 'software', ref: { type: 'channel', id: '1', hash: 'h1' }, on: true, path: '/software' }],
    conversas: [{ key: 'self', title: 'Saved Messages', kind: 'salvas', ref: { type: 'self' }, on: true }, { key: 'g9', title: 'Some group', kind: 'grupo', ref: { type: 'chat', id: '9' }, on: false }],
  } });
  render({ ...base, status: 'conectado', hasApi: true, user: { name: 'Tester' }, sync: { pastas: [], setupNeeded: true } });
  await new Promise((r) => setTimeout(r, 150));
  out.setupPending = {
    navHidden: nav.classList.contains('oculto'),
    setupScreen: vis('telaSetup'),
    driveHidden: !vis('telaUnidade'),
    folderRows: document.querySelectorAll('#setupPastas .conv').length,
    chatRows: document.querySelectorAll('#setupConversas .conv').length,
    firstFolderChecked: document.querySelector('#setupPastas .conv input').checked,
    firstChatChecked: document.querySelector('#setupConversas .conv input').checked,
    finishButton: vis('btConcluirSetup'),
  };
  // 4c) finishing the setup sends the selection and leaves the screen
  window.api.__limparChamadas();
  el('btConcluirSetup').click();
  await new Promise((r) => setTimeout(r, 150));
  const chamadaSetup = window.api.__chamadas().find((c) => c.canal === 'concluirSetup');
  out.setupFinish = {
    called: !!chamadaSetup,
    pastasArgs: chamadaSetup ? chamadaSetup.args[0].pastas : null,
    conversasArgs: chamadaSetup ? chamadaSetup.args[0].conversas.map((c) => [c.key, c.on]) : null,
  };

  // 5) "Change app key" from the login screen brings the form back
  const comChave = { ...base, hasApi: true };
  window.api.__setEstado(comChave);
  render(comChave);
  el('btTrocarChave').click();
  await new Promise((r) => setTimeout(r, 80));   // the click re-reads the state through IPC
  out.changeKey = {
    keyForm: vis('passoChave'),
    qrHidden: !vis('passoQr'),
    cancelVisible: vis('btCancelarChave'),
    changeKeyHidden: !vis('linhaTrocarChave'),
  };

  // 6) wrong key: Telegram refuses, the error shows up in the form, nothing gets saved
  window.api.__setResposta('validarChaveApi', { ok: false, error: 'Telegram refused this app key (API_ID_INVALID). Check api_id and api_hash at my.telegram.org.' });
  window.api.__setEstado(base);
  render({ ...base });
  el('apiIdLogin').value = '2147483647';
  el('apiHashLogin').value = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
  el('btSalvarChaveLogin').click();
  await new Promise((r) => setTimeout(r, 150));
  out.badKey = {
    erroVisivel: vis('erroChave'),
    erroMencionaApiId: el('erroChave').textContent.includes('API_ID_INVALID'),
    formMasih: vis('passoChave'),
    qrHidden: !vis('passoQr'),
    campoPreservado: el('apiIdLogin').value === '2147483647',
  };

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
    publicFirstRun: { navHidden: true, setupMode: true, keyForm: true, qrHidden: true, tabsHidden: true, changeKeyHidden: true, loginScreen: true },
    publicWithKey: { navHidden: true, setupMode: false, keyFormHidden: true, qr: true, tabs: true, changeKey: true },
    personalFirstRun: { navHidden: true, qr: true, changeKeyHidden: true, setupMode: false },
    signedIn: { nav: true, navButtons: ['Drive', 'Sync', 'Backup', 'Network', 'S3', 'Options', 'Log'], driveScreen: true, setupMode: false },
    setupPending: { navHidden: true, setupScreen: true, driveHidden: true, folderRows: 1, chatRows: 2, firstFolderChecked: true, firstChatChecked: true, finishButton: true },
    setupFinish: { called: true, pastasArgs: [{ key: 'c1', title: 'software', ref: { type: 'channel', id: '1', hash: 'h1' }, on: true }], conversasArgs: [['self', true], ['g9', false]] },
    changeKey: { keyForm: true, qrHidden: true, cancelVisible: true, changeKeyHidden: true },
    badKey: { erroVisivel: true, erroMencionaApiId: true, formMasih: true, qrHidden: true, campoPreservado: true },
  };

  let falhas = 0;
  for (const [caso, campos] of Object.entries(esperado)) {
    for (const [campo, valor] of Object.entries(campos)) {
      const real = out[caso] && out[caso][campo];
      const ok = JSON.stringify(real) === JSON.stringify(valor);
      if (!ok) { falhas++; console.log(`FAIL ${caso}.${campo}: esperado ${JSON.stringify(valor)}, veio ${JSON.stringify(real)}`); }
    }
  }
  if (!falhas) console.log('ALL OK: login flow states behave as specified');
  else console.log(`${falhas} check(s) failed`);
  app.exit(falhas ? 1 : 0);
});
