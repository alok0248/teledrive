'use strict';
const { app, BrowserWindow, ipcMain, Tray, Menu, shell, safeStorage, nativeImage, dialog } = require('electron');
const path = require('path');
const fs = require('fs');
const crypto = require('crypto');
const { Engine } = require('./src/engine');
const { validarChave } = require('./src/telegram');
const { spawn } = require('child_process');
const { winfspInstalled } = require('./src/mount');
const atualizacao = require('./src/atualizacao');
const { snapshot } = require('./src/backup-snapshot');

// The public build ships without an app key, so it keeps its own data folder: it can sit next
// to the personal build without sharing settings, login or index. This must run BEFORE the
// single-instance lock, because that lock is keyed on the userData path.
const VARIANTE = require('./package.json').variant;
if (VARIANTE === 'public') app.setPath('userData', app.getPath('userData') + '-public');

if (!app.requestSingleInstanceLock()) { app.quit(); process.exit(0); }

// Versão portátil: guarda tudo ao lado do .exe
const portableDir = process.env.PORTABLE_EXECUTABLE_DIR;
const dataDir = portableDir ? path.join(portableDir, 'TeleDrive-dados') : path.join(app.getPath('userData'), 'dados');
fs.mkdirSync(dataDir, { recursive: true });
const configFile = path.join(dataDir, 'config.json');
const rclonePath = app.isPackaged ? path.join(process.resourcesPath, 'vendor', 'rclone.exe') : path.join(__dirname, 'vendor', 'rclone.exe');
const iconPath = path.join(__dirname, 'assets', 'icon.ico');
const winfspMsi = app.isPackaged ? path.join(process.resourcesPath, 'vendor', 'winfsp.msi') : path.join(__dirname, 'vendor', 'winfsp.msi');

// ---------- Config com segredos cifrados (safeStorage / DPAPI do Windows) ----------
// Login salvo à prova de falhas:
//  - segredos cifrados pelo Windows (DPAPI, só este usuário deste PC abre);
//  - se o DPAPI não estiver disponível, cifra com uma chave local (AES-256-GCM) em vez de texto puro;
//  - se a decifragem falhar uma vez, o valor original é mantido no arquivo (o login não se perde);
//  - cópia de segurança (config.json.bak) usada se o config.json corromper (ex.: queda de energia).
const SECRET_KEYS = ['apiHash', 'session', 'chaveCifra', 's3SecretKey'];
const naoLidos = {}; // segredos que não consegui decifrar: preservados como estavam
// Registro em arquivo (dados\registro.log) — ajuda a entender problemas sem precisar de console.
const arqRegistro = path.join(dataDir, 'registro.log');
function registrar(line) {
  try {
    const st = fs.statSync(arqRegistro);
    if (st.size > 1024 * 1024) fs.renameSync(arqRegistro, arqRegistro + '.1');
  } catch {}
  try { fs.appendFileSync(arqRegistro, line + '\r\n'); } catch {}
}

// A transient error in one transfer (for example a player closing the data connection) must never
// take the whole app down. Log it and keep running.
process.on('uncaughtException', (e) => { try { registrar('uncaughtException: ' + ((e && e.stack) || e)); } catch {} });
process.on('unhandledRejection', (e) => { try { registrar('unhandledRejection: ' + ((e && (e.stack || e.message)) || e)); } catch {} });

function chaveLocal() {
  const p = path.join(dataDir, 'chave-local.bin');
  try { const k = fs.readFileSync(p); if (k.length === 32) return k; } catch {}
  const k = crypto.randomBytes(32);
  fs.writeFileSync(p, k);
  return k;
}
function cifrarSegredo(v) {
  if (safeStorage.isEncryptionAvailable()) return safeStorage.encryptString(v).toString('base64');
  const iv = crypto.randomBytes(12), c = crypto.createCipheriv('aes-256-gcm', chaveLocal(), iv);
  const d = Buffer.concat([c.update(v, 'utf8'), c.final()]);
  return 'l1:' + Buffer.concat([iv, c.getAuthTag(), d]).toString('base64');
}
function decifrarSegredo(enc) {
  if (enc.startsWith('l1:')) {
    const b = Buffer.from(enc.slice(3), 'base64');
    const d = crypto.createDecipheriv('aes-256-gcm', chaveLocal(), b.subarray(0, 12));
    d.setAuthTag(b.subarray(12, 28));
    return Buffer.concat([d.update(b.subarray(28)), d.final()]).toString('utf8');
  }
  return safeStorage.decryptString(Buffer.from(enc, 'base64'));
}

function lerArquivoConfig() {
  for (const f of [configFile, configFile + '.bak']) {
    try { const j = JSON.parse(fs.readFileSync(f, 'utf8')); if (f !== configFile) registrar('config.json unreadable: using the backup copy'); return j; }
    catch (e) { if (e.code !== 'ENOENT') registrar(`${path.basename(f)} unreadable: ${e.message}`); }
  }
  return {};
}

function loadConfig() {
  const raw = lerArquivoConfig();
  const cfg = { ...raw };
  registrar(`--- Starting v${app.getVersion()} (${app.isPackaged ? 'installed' : 'dev'}) data=${dataDir} encryption=${safeStorage.isEncryptionAvailable()}`);
  for (const k of SECRET_KEYS) {
    if (raw[k + 'Enc']) {
      try { cfg[k] = decifrarSegredo(raw[k + 'Enc']); registrar(`${k}: read (${cfg[k].length})`); }
      catch (e) { cfg[k] = ''; naoLidos[k] = raw[k + 'Enc']; registrar(`${k}: could NOT decrypt (kept in the file): ${e.message}`); }
      delete cfg[k + 'Enc'];
    } else if (raw[k]) registrar(`${k}: in plain text (will be encrypted)`);
  }
  return cfg;
}
function saveConfig(cfg) {
  const out = { ...cfg };
  for (const k of SECRET_KEYS) {
    if (out[k]) { out[k + 'Enc'] = cifrarSegredo(out[k]); delete naoLidos[k]; }
    else if (naoLidos[k]) out[k + 'Enc'] = naoLidos[k]; // não apaga o que não consegui ler
    delete out[k];
  }
  const txt = JSON.stringify(out, null, 2);
  const tmp = configFile + '.tmp';
  fs.writeFileSync(tmp, txt);
  fs.renameSync(tmp, configFile);
  try { fs.writeFileSync(configFile + '.bak', txt); } catch {}
}

let win = null;
let tray = null;
let engine = null;
let quitting = false;
let config = {};

function send(ch, data) { if (win && !win.isDestroyed()) win.webContents.send(ch, data); }

function createWindow() {
  win = new BrowserWindow({
    width: 1040, height: 700, minWidth: 760, minHeight: 540,
    backgroundColor: '#070b12',
    title: 'TeleDrive',
    icon: iconPath,
    autoHideMenuBar: true,
    show: !process.argv.includes('--oculto'),
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false, sandbox: true },
  });
  win.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  win.webContents.setWindowOpenHandler(({ url }) => { if (/^https:\/\//.test(url)) shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e) => e.preventDefault());
  if (process.env.TELEDISCO_SHOT && !app.isPackaged) { // dev only: save a screenshot and exit
    win.webContents.on('did-finish-load', () => setTimeout(async () => {
      if (process.env.TELEDISCO_SHOT_TAB) {
        await win.webContents.executeJavaScript(
          `(() => { const b = document.querySelector('.nav[data-tela="${process.env.TELEDISCO_SHOT_TAB}"]'); if (b) b.click(); })()`
        ).catch(() => {});
        await new Promise((r) => setTimeout(r, 700));
      }
      fs.writeFileSync(process.env.TELEDISCO_SHOT, (await win.webContents.capturePage()).toPNG());
      quitting = true; app.exit(0);
    }, 2500));
  }
  win.on('close', (e) => {
    if (quitting) return;
    e.preventDefault();
    win.hide();
    if (!config.trayHintShown && tray) {
      tray.displayBalloon({ title: 'TeleDrive', content: 'Still running here in the tray. The drive stays mounted.', iconType: 'info' });
      config.trayHintShown = true; saveConfig(config);
    }
  });
}

function updateTray(state) {
  if (!tray) return;
  const m = state && state.mounted;
  tray.setToolTip(m ? `TeleDrive — drive ${m.letter}: mounted` : 'TeleDrive');
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: 'Open TeleDrive', click: () => { win.show(); win.focus(); } },
    m ? { label: `Open drive ${m.letter}:`, click: () => shell.openPath(`${m.letter}:\\`) } : { label: 'Mount drive', enabled: state && state.status === 'conectado', click: () => doMount() },
    m ? { label: 'Unmount', click: () => engine.unmount() } : { type: 'separator' },
    { type: 'separator' },
    { label: 'Quit', click: () => quitApp() },
  ]));
}

// ---------- WinFsp (vem junto no app): sem ele a unidade fica limitada a arquivos de 50 MB ----------
let instalandoWinfsp = null;
function instalarWinfsp() {
  if (winfspInstalled()) return Promise.resolve(true);
  if (!fs.existsSync(winfspMsi)) return Promise.resolve(false);
  if (instalandoWinfsp) return instalandoWinfsp;
  engine.log('Installing WinFsp (drive component). Confirm the Windows prompt...');
  instalandoWinfsp = new Promise((resolve) => {
    const p = spawn(path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'msiexec.exe'), ['/i', winfspMsi, '/passive', '/norestart'], { windowsHide: false });
    p.on('error', () => resolve(-1));
    p.on('exit', (code) => resolve(code));
  }).then((code) => {
    const ok = winfspInstalled();
    engine.log(ok ? 'WinFsp installed: the drive has no size limit.' : `WinFsp was not installed (code ${code}). The drive will run in limited mode.`);
    instalandoWinfsp = null;
    engine._emit();
    return ok;
  });
  return instalandoWinfsp;
}

async function doMount(letter) {
  if (engine.mounter.letter) return engine.state();
  // primeira montagem sem WinFsp: instala sozinho (uma vez; depois só pelo botão)
  if (!winfspInstalled() && !config.winfspPerguntado) {
    config.winfspPerguntado = true; saveConfig(config);
    await instalarWinfsp();
  }
  try { return await engine.mount(letter); }
  catch (e) { engine.log('Error mounting:', e.message); throw e; }
}

async function quitApp() {
  const busy = engine && engine.server && [...engine.server.active.values()].some((a) => a.type === 'enviando' || a.type === 'recebendo');
  if (busy) {
    const r = await dialog.showMessageBox(win, { type: 'warning', buttons: ['Wait', 'Quit anyway'], defaultId: 0, cancelId: 0, title: 'Upload in progress', message: 'Files are being sent to Telegram right now. If you quit, those copies are interrupted and Windows will warn that they did not finish: just copy them again later.' });
    if (r.response === 0) return;
  }
  quitting = true;
  try { await engine.shutdown(); } catch {}
  app.quit();
}

app.whenReady().then(async () => {
  app.setAppUserModelId(VARIANTE === 'public' ? 'com.teledrive.app.public' : 'com.teledrive.app');
  config = loadConfig();
  engine = new Engine({
    dataDir, rclonePath, config,
    saveConfig: (c) => { config = c; saveConfig(c); },
    log: (line) => { console.log(line); registrar(line); },
    onState: (s) => { send('estado', s); updateTray(s); },
  });
  // depois de qualquer login (QR, telefone ou reconexão) monta a unidade sozinho; no primeiro
  // acesso de uma conta nova espera a escolha da tela de configuração inicial
  engine.onLoggedIn = () => {
    if (engine.setupNeeded) { engine.log('First setup: choose what to sync on the drive before mounting.'); return; }
    if (config.autoMount !== false) doMount().then(() => engine.refreshLetters()).catch(() => {});
  };
  // Keep the FTP service up: start it now if enabled and auto-restart it if it ever stops.
  engine.iniciarFtpWatchdog();
  if (config.ftpEnabled) engine.startFtp().catch(() => {});
  createWindow();
  tray = new Tray(nativeImage.createFromPath(iconPath));
  tray.on('click', () => { win.show(); win.focus(); });
  updateTray(engine.state());
  engine.refreshLetters();

  // reconecta sozinho e monta se estava configurado
  try {
    await engine.resume();
  } catch (e) { engine.log('Did not reconnect:', e.message); }
  engine.refreshLetters();
});

app.on('second-instance', () => { if (win) { win.show(); win.focus(); } });
app.on('before-quit', (e) => { if (!quitting) { e.preventDefault(); quitApp(); } });

// ---------- IPC (só invoke; o renderer não tem Node) ----------
const wrap = (fn) => async (_e, ...args) => {
  try { return { ok: true, data: await fn(...args) }; }
  catch (e) { const m = traduz(e); if (engine) engine.log('Error:', m); return { ok: false, error: m }; }
};
// The build tools require a strict semver version, but the version is shown with a 3-digit patch
// (0.0.7 -> 0.0.007). This only affects the text the interface displays.
function versaoExibida() {
  return String(app.getVersion()).replace(/^(\d+)\.(\d+)\.(\d+)/, (_m, a, b, c) => `${a}.${b}.${c.padStart(3, '0')}`);
}

function traduz(e) {
  const m = e.errorMessage || e.message || String(e);
  const map = {
    PHONE_NUMBER_INVALID: 'Invalid phone number. Include the country code, e.g. +1 555 000 0000',
    PHONE_CODE_INVALID: 'Wrong code.',
    PHONE_CODE_EXPIRED: 'The code expired. Request another one.',
    PASSWORD_HASH_INVALID: 'Wrong two-step verification password.',
    API_ID_INVALID: 'This Telegram app key is not valid. Check the api_id and api_hash in Options.',
    FLOOD_WAIT: 'Too many attempts. Wait a few minutes.',
    PHONE_NUMBER_BANNED: 'This number is banned by Telegram.',
  };
  for (const k of Object.keys(map)) if (m.includes(k)) return map[k];
  return m;
}

ipcMain.handle('estado', wrap(async () => ({ ...(await engine.state()), variante: VARIANTE || 'personal', versao: versaoExibida() })));
ipcMain.handle('enviarCodigo', wrap((phone) => engine.sendCode(phone)));
ipcMain.handle('entrar', wrap((code) => engine.signIn(code)));
ipcMain.handle('senha', wrap((pw) => engine.checkPassword(pw)));
ipcMain.handle('qrIniciar', wrap(() => { engine.startQr().catch((e) => send('erro', traduz(e))); return true; }));
ipcMain.handle('qrCancelar', wrap(() => engine.cancelQr()));
ipcMain.handle('pararReconexao', wrap(() => engine.pararReconexao()));
ipcMain.handle('limparPrevias', wrap(() => engine.limparPrevias()));
ipcMain.handle('montar', wrap((letter) => doMount(letter)));
ipcMain.handle('desmontar', wrap(() => engine.unmount()));
ipcMain.handle('instalarWinfsp', wrap(async () => {
  const ok = await instalarWinfsp();
  if (!ok) throw new Error('WinFsp was not installed. Try again and click "Yes" when Windows asks for permission.');
  // estava no modo limitado: remonta no modo completo
  if (engine.mounter.letter && engine.mounter.mode !== 'rclone') { const L = engine.mounter.letter; await engine.unmount(); await doMount(L); }
  return true;
}));
ipcMain.handle('abrirUnidade', wrap(() => { if (engine.mounter.letter) shell.openPath(`${engine.mounter.letter}:\\`); }));
ipcMain.handle('letras', wrap(() => engine.refreshLetters()));
ipcMain.handle('backup', wrap(() => engine.backupNow()));
ipcMain.handle('conversas', wrap(() => engine.listarConversas()));
ipcMain.handle('listarSetup', wrap(() => engine.listarSetup()));
ipcMain.handle('concluirSetup', wrap(async (o) => {
  const r = await engine.concluirSetup(o || {});
  if (config.autoMount !== false && !engine.mounter.letter && !engine.setupNeeded) {
    doMount().then(() => engine.refreshLetters()).catch(() => {});
  }
  return r;
}));
ipcMain.handle('salvarSync', wrap((o) => engine.salvarSync(o)));
ipcMain.handle('sincronizar', wrap(() => { engine.sincronizar().catch((e) => send('erro', traduz(e))); return true; }));
ipcMain.handle('recuperarTudo', wrap(() => engine.recuperarTudo()));
ipcMain.handle('buscarMudancas', wrap(() => engine.buscarMudancas()));
ipcMain.handle('reativarPasta', wrap((k) => engine.reativarPasta(k)));
ipcMain.handle('esquecerPasta', wrap((k) => engine.esquecerPasta(k)));
ipcMain.handle('excluirCaminho', wrap((p) => engine.excluirCaminho(p)));
ipcMain.handle('incluirCaminho', wrap((p) => engine.incluirCaminho(p)));
ipcMain.handle('deletarConfig', wrap((o) => engine.setDeleteConfig(o || {})));
ipcMain.handle('lixeiraRestaurar', wrap((id) => engine.restaurarLixeira(id)));
ipcMain.handle('lixeiraApagar', wrap((id) => engine.apagarLixeira(id)));
ipcMain.handle('lixeiraEsvaziar', wrap(() => engine.esvaziarLixeira()));
ipcMain.handle('sair', wrap(async () => { await engine.logout(); }));
ipcMain.handle('abrirDados', wrap(() => shell.openPath(dataDir)));

// --- Backup: consistent snapshot of a local file into the drive, as a new timestamped file ---
function nomeBackup(orig) {
  const ext = path.extname(orig);
  const base = path.basename(orig, ext);
  const ts = new Date().toISOString().replace(/[-:T.Z]/g, '').slice(0, 17); // yyyymmddHHMMSSmmm
  return `${base}-${ts}${ext}`;
}
ipcMain.handle('escolherArquivoBackup', wrap(async () => {
  const r = await dialog.showOpenDialog(win, { title: 'Choose a file to back up to the drive', properties: ['openFile'] });
  if (r.canceled || !r.filePaths[0]) return null;
  return r.filePaths[0];
}));
ipcMain.handle('backupArquivo', wrap(async (localPath, folder, keep) => {
  if (!localPath || !fs.existsSync(localPath)) throw new Error('Choose a file first.');
  const dir = String(folder || '/Backups').trim() || '/Backups';
  const tmpDir = path.join(dataDir, 'tmp');
  const snap = snapshot(localPath, tmpDir);   // consistent snapshot for SQLite, else the file itself
  try {
    const remote = dir.replace(/\\/g, '/').replace(/\/+$/, '') + '/' + nomeBackup(localPath);
    const r = await engine.backupFile(snap.path, remote, (done) => send('backupProgress', { label: 'backup', done }));
    let pruned = 0;
    if (keep) {
      const ext = path.extname(localPath);
      const base = path.basename(localPath, ext);
      try { pruned = (await engine.retainBackups(dir, base, ext, Number(keep))).removed; } catch { }
    }
    return { ...r, consistent: snap.consistent !== false, note: snap.note || '', pruned };
  } finally {
    if (snap.temp) { try { fs.unlinkSync(snap.path); } catch { } }
  }
}));
ipcMain.handle('listarBackups', wrap(async (folder) => engine.listBackups(folder)));
ipcMain.handle('restaurarBackup', wrap(async (remotePath) => {
  const r = await dialog.showSaveDialog(win, { title: 'Save backup as', defaultPath: path.basename(remotePath) });
  if (r.canceled || !r.filePath) return null;
  engine.enqueueDownload(remotePath, r.filePath);
  return { queued: true, local: r.filePath };
}));

// --- Transfers queue: add files, concurrency, per-item actions -------------------------------
ipcMain.handle('escolherArquivosEnvio', wrap(async () => {
  const r = await dialog.showOpenDialog(win, { title: 'Choose files to upload to the drive', properties: ['openFile', 'multiSelections'] });
  if (r.canceled) return [];
  return r.filePaths || [];
}));
ipcMain.handle('enfileirarEnvio', wrap(async (paths, folder) => engine.enqueueUploads(paths, folder)));
ipcMain.handle('transferAcao', wrap(async (id, what) => engine.transferAction(id, what)));
ipcMain.handle('stageAcao', wrap(async (dest, what) => engine.stageAction(dest, what)));
ipcMain.handle('definirConcorrencia', wrap(async (n) => engine.setTransfersConcurrency(n)));
ipcMain.handle('pausarTudo', wrap(async () => { engine.pauseAllTransfers(); return true; }));
ipcMain.handle('retomarTudo', wrap(async () => { engine.resumeAllTransfers(); return true; }));
ipcMain.handle('atividadeAcao', wrap(async (id, what) => { engine.setActivityPaused(id, what !== 'resume'); return true; }));

// --- FTP: expose the drive on the LAN with per-user read/write permissions -------------------
ipcMain.handle('ftpConfig', wrap((o) => engine.setFtpConfig(o)));
ipcMain.handle('ftpAdicionarUsuario', wrap((u) => engine.ftpAddUser(u)));
ipcMain.handle('ftpRemoverUsuario', wrap((id) => engine.ftpRemoveUser(id)));
ipcMain.handle('ftpAtualizarUsuario', wrap((id, u) => engine.ftpUpdateUser(id, u)));
ipcMain.handle('ftpDesconectar', wrap((id) => engine.ftpKick(id)));
ipcMain.handle('ftpSalvarShares', wrap((list) => engine.setFtpShares(list)));

// --- S3 gateway: expose the drive to other apps/scripts over the S3 protocol ----------------
ipcMain.handle('s3Config', wrap((o) => engine.setS3Config(o)));
ipcMain.handle('s3NewKeys', wrap(() => engine.s3NewKeys()));
ipcMain.handle('validarChaveApi', wrap((id, hash) => validarChave(id, hash)));
ipcMain.handle('salvarChaveApi', wrap((id, hash) => engine.setApiKey(id, hash)));
ipcMain.handle('limparChaveApi', wrap(() => engine.clearApiKey()));
const LOGIN_ITEM = { path: process.env.PORTABLE_EXECUTABLE_FILE || process.execPath, args: ['--oculto'] };
ipcMain.handle('opcoes', wrap(() => ({
  autoMount: config.autoMount !== false,
  autoStart: app.getLoginItemSettings(LOGIN_ITEM).openAtLogin,
  cacheSizeGB: config.cacheSizeGB || 10,
  miniaturas: config.miniaturas !== false,
  modoEnvio: config.modoEnvio === 'cache' ? 'cache' : config.modoEnvio === 'direto' ? 'direto' : 'resume',
  cachePreviasMB: engine._limitePrevias(),
  pastaCache: engine._pastaCache(),
  pastaCachePadrao: !config.pastaCache,
  transferConcurrency: config.transfersConcurrency || 2,
  playbackPriority: config.playbackPriority !== false,
  portable: !!portableDir,
})));
ipcMain.handle('salvarOpcoes', wrap(async (o) => {
  if ('autoMount' in o) config.autoMount = !!o.autoMount;
  if ('cacheSizeGB' in o) engine.setCacheSize(o.cacheSizeGB);
  if ('miniaturas' in o) engine.setMiniaturas(o.miniaturas);
  if ('playbackPriority' in o) engine.setPlaybackPriority(!!o.playbackPriority);
  if ('autoStart' in o) app.setLoginItemSettings({ openAtLogin: !!o.autoStart, ...LOGIN_ITEM });
  let concChanged = false;
  if ('transfersConcurrency' in o) {
    const before = config.transfersConcurrency || 2;
    engine.setTransfersConcurrency(o.transfersConcurrency);
    concChanged = (config.transfersConcurrency !== before);
  }
  saveConfig(config);
  const remontar = engine.setOpcoesCache({ modoEnvio: o.modoEnvio, cachePreviasMB: o.cachePreviasMB, pastaCache: o.pastaCache });
  if (remontar || concChanged) {
    const ocupado = engine.server && [...engine.server.active.values()].some((a) => a.type === 'enviando');
    if (ocupado) return { remontar: 'depois' };
    const L = engine.mounter.letter;
    await engine.unmount();
    await doMount(L);
    return { remontar: 'feito' };
  }
  return true;
}));
ipcMain.handle('escolherPastaCache', wrap(async () => {
  const r = await dialog.showOpenDialog(win, { title: 'TeleDrive cache folder', properties: ['openDirectory', 'createDirectory'], defaultPath: engine._pastaCache() });
  if (r.canceled || !r.filePaths[0]) return null;
  const p = r.filePaths[0];
  if (engine.mounter.letter && p.toUpperCase().startsWith(engine.mounter.letter + ':')) throw new Error('The cache cannot live inside the TeleDrive drive itself.');
  return path.join(p, 'TeleDrive-cache');
}));
ipcMain.handle('cifraLigar', wrap((senha) => engine.ligarCifra(senha)));
ipcMain.handle('cifraDesligar', wrap(() => engine.desligarCifra()));
ipcMain.handle('cifraDesbloquear', wrap((senha) => engine.desbloquearCifra(senha)));
ipcMain.handle('cifraTrocar', wrap((atual, nova) => engine.trocarSenhaCifra(atual, nova)));

// --- update check (logic lives in src/atualizacao.js) ----------------------------------------
// Ask GitHub at most once an hour; a failed background attempt still counts as an attempt so
// a machine that is offline or rate limited does not hammer the API.
ipcMain.handle('verificarAtualizacao', wrap(async (forcar) => {
  const atual = app.getVersion();
  if (forcar || atualizacao.precisaChecar(config.atualizacao)) {
    try {
      const r = await atualizacao.buscarRelease();
      config.atualizacao = { checadoEm: Date.now(), tag: r.tag, url: r.url, asset: atualizacao.escolherAsset(r.assets, VARIANTE) };
    } catch (e) {
      registrar(`update check failed: ${e.message}`);
      config.atualizacao = { ...(config.atualizacao || {}), checadoEm: Date.now() };
      saveConfig(config);
      if (forcar) throw e;
    }
    saveConfig(config);
  }
  const nova = atualizacao.avaliar({
    atual,
    cache: config.atualizacao,
    ignorada: forcar ? null : config.atualizacaoIgnorada,
  });
  return nova ? { disponivel: true, atual, ...nova, asset: config.atualizacao.asset || null } : { disponivel: false, atual };
}));

// Downloads the Windows installer from the release and opens it (installs over the current app).
ipcMain.handle('baixarEInstalarAtualizacao', wrap(async () => {
  const info = config.atualizacao || {};
  let asset = info.asset;
  if (!asset || !asset.url) {
    const r = await atualizacao.buscarRelease();
    asset = atualizacao.escolherAsset(r.assets, VARIANTE);
    config.atualizacao = { checadoEm: Date.now(), tag: r.tag, url: r.url, asset };
    saveConfig(config);
  }
  if (!asset || !asset.url) throw new Error('This release has no Windows installer available.');
  const dir = path.join(app.getPath('temp'), 'teledrive-update');
  fs.mkdirSync(dir, { recursive: true });
  const safe = String(asset.name || 'TeleDrive-setup.exe').replace(/[^\w.\-]/g, '_');
  const dest = path.join(dir, safe);
  engine.log('Downloading update: ' + asset.name);
  await atualizacao.baixarArquivo(asset.url, dest, (done, total) => send('atualizacaoProgresso', { done, total }));
  engine.log('Update downloaded: ' + dest);
  quitting = true;
  try { await engine.shutdown(); } catch { }
  setTimeout(() => {
    try { spawn(dest, [], { detached: true, stdio: 'ignore' }).unref(); } catch (e) { registrar('update installer launch failed: ' + e.message); }
    app.exit(0);
  }, 400);
  return { file: dest, name: asset.name };
}));

ipcMain.handle('ignorarAtualizacao', wrap(async (versao) => {
  if (!atualizacao.parseVersao(versao)) throw new Error('Unknown version.');
  config.atualizacaoIgnorada = String(versao);
  saveConfig(config);
  return true;
}));

ipcMain.handle('abrirAtualizacao', wrap(async () => {
  const url = (config.atualizacao && config.atualizacao.url) || '';
  // never open anything but this project's own release pages
  if (!url.startsWith(`https://github.com/${atualizacao.REPO}/releases/`)) throw new Error('No release page to open yet.');
  await shell.openExternal(url);
  return true;
}));
