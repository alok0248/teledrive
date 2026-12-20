// TeleDrive interface (no Node: only window.api via preload)
const $ = (id) => document.getElementById(id);
const api = window.api;
let estado = null;
let telaAtual = 'unidade';
let aba = 'qr';
let qrPedido = false;
let editandoChave = false;   // public build: user asked to change the key from the login screen

const fmt = (b) => {
  if (!b) return '0 B';
  const u = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
  const i = Math.min(Math.floor(Math.log(b) / Math.log(1024)), u.length - 1);
  return (b / 1024 ** i).toFixed(i ? 1 : 0) + ' ' + u[i];
};
const fmtEta = (s) => {
  if (!s || !isFinite(s) || s <= 0) return '';
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = Math.round(s % 60);
  return h ? `${h}h ${m}m` : m ? `${m}m ${sec}s` : `${sec}s`;
};
const _spCache = new Map();   // per-item speed sampling for mount-driven activity
const _ativRows = new Map();  // live DOM rows for the activity list (updated in place)
const TYPE_LABEL = { enviando: 'Uploading', baixando: 'Downloading', recebendo: 'Downloading' };

function toast(msg, erro) {
  const t = $('toast');
  t.textContent = msg; t.className = 'toast' + (erro ? ' erro' : '');
  clearTimeout(toast.t); toast.t = setTimeout(() => t.classList.add('oculto'), erro ? 7000 : 3500);
}

async function chamar(botao, fn, ...args) {
  if (botao) botao.disabled = true;
  const erroEl = botao && botao.closest('.cartao') ? botao.closest('.cartao').querySelector('.erro-inline') : null;
  if (erroEl) erroEl.classList.add('oculto');
  try {
    const r = await api[fn](...args);
    if (!r.ok) { toast(r.error, true); if (erroEl) { erroEl.textContent = r.error; erroEl.classList.remove('oculto'); } return null; }
    return r.data === undefined ? true : r.data;
  } finally { if (botao) botao.disabled = false; }
}

function mostrar(id) {
  for (const s of document.querySelectorAll('.tela')) s.classList.toggle('oculto', s.id !== id);
}

function render(s) {
  estado = s;
  const logado = s.status === 'conectado' || s.status === 'montado';
  if (s.versao) $('versaoApp').textContent = 'v' + s.versao;
  // The header carries navigation only after sign-in. Before that the window has a single job —
  // take the app key (public build) or show the QR code — so Options and Log stay out of the way.
  document.querySelector('nav').classList.toggle('oculto', !logado);
  document.querySelectorAll('.nav').forEach((b) => b.classList.remove('oculto'));
  $('usuario').innerHTML = s.user ? `Signed in as<br><b></b>` : '';
  if (s.user) $('usuario').querySelector('b').textContent = s.user.name || s.user.phone;

  const semChave = !s.hasApi;
  const publico = s.variante === 'public';
  // The key form owns the screen when there is no key yet (first run of the public build) or when
  // the user asked to change it from the login screen.
  const formChave = semChave || editandoChave;
  $('semChave').classList.toggle('oculto', !semChave);
  $('telaLogin').classList.toggle('modo-chave', semChave);
  if (!logado) {
    telaAtual = 'unidade';   // nav is hidden while signed out: never leave a dead screen open
    mostrar('telaLogin');
    $('passoChave').classList.toggle('oculto', !formChave);
    $('btCancelarChave').classList.toggle('oculto', !editandoChave);
    $('linhaTrocarChave').classList.toggle('oculto', !(publico && !formChave));
    const reconectando = s.status === 'reconectando';
    $('passoReconectando').classList.toggle('oculto', !reconectando);
    $('dicaReconectando').textContent = s.semRede ? 'No internet, or Telegram did not answer. Retrying on its own... (your login is still saved)' : 'Using your saved login. No need to scan again.';
    const inicio = s.status === 'desconectado' || s.status === 'aguardando-qr';
    $('abas').classList.toggle('oculto', !inicio || formChave);
    $('passoQr').classList.toggle('oculto', formChave || !(inicio && aba === 'qr'));
    $('passoTel').classList.toggle('oculto', formChave || !(inicio && aba === 'tel'));
    $('passoCod').classList.toggle('oculto', s.status !== 'aguardando-codigo');
    $('passoSenha').classList.toggle('oculto', s.status !== 'aguardando-senha');
    document.querySelectorAll('.aba').forEach((x) => x.classList.toggle('ativo', x.dataset.aba === aba));
    if (s.qr) { $('qrImg').src = s.qr.dataUrl; $('qrCarregando').classList.add('oculto'); }
    else { $('qrImg').removeAttribute('src'); $('qrCarregando').classList.remove('oculto'); }
    // QR Code starts by itself, no clicking needed
    if (s.hasApi && !formChave && aba === 'qr' && s.status === 'desconectado' && !qrPedido) { qrPedido = true; api.qrIniciar(); }
    if (s.status === 'aguardando-qr') qrPedido = true;
  } else {
    qrPedido = false;
    mostrar({ unidade: 'telaUnidade', sync: 'telaSync', backup: 'telaBackup', ftp: 'telaFtp', opcoes: 'telaOpcoes', registro: 'telaRegistro' }[telaAtual]);
    renderSync(s.sync);
    renderFtp(s.ftp);
  }

  // drive panel
  const m = s.mounted;
  $('disco').classList.toggle('montado', !!m);
  $('discoTitulo').textContent = m ? `TeleDrive (${m.letter}:)` : 'TeleDrive';
  $('discoSub').textContent = m ? 'Mounted — open it in File Explorer like a normal drive' : (logado ? 'Ready to mount' : 'Disconnected');
  $('discoUso').textContent = `${fmt(s.stats.bytes)} used · unlimited space`;
  $('btMontar').classList.toggle('oculto', !!m);
  $('btAbrir').classList.toggle('oculto', !m);
  $('btDesmontar').classList.toggle('oculto', !m);
  $('letra').disabled = !!m;
  const sel = $('letra');
  const letras = [...new Set([...(m ? [m.letter] : []), ...s.freeLetters])].sort();
  const atual = m ? m.letter : (sel.value || s.letter);
  if (sel.dataset.l !== letras.join()) {
    sel.innerHTML = letras.map((L) => `<option value="${L}">${L}:</option>`).join('');
    sel.dataset.l = letras.join();
  }
  sel.value = letras.includes(atual) ? atual : (letras.includes(s.letter) ? s.letter : letras[letras.length - 1] || '');
  $('nArq').textContent = s.stats.files.toLocaleString('en-US');
  $('nPastas').textContent = s.stats.dirs.toLocaleString('en-US');
  $('nUso').textContent = fmt(s.stats.bytes);
  $('nModo').textContent = m ? (m.mode === 'rclone' ? 'Full' : 'Native') : '—';
  $('avisoWinfsp').classList.toggle('oculto', s.winfsp);
  if (s.channel) $('nomeCanal').textContent = s.channel.title;
  const mi = s.miniaturas;
  $('infoMiniaturas').textContent = !mi || !mi.ligado ? 'Off.' : !s.mounted ? 'Starts when the drive is mounted.'
    : mi.total ? `${mi.feitos.toLocaleString('en-US')} of ${mi.total.toLocaleString('en-US')} ready${mi.rodando ? ' — preparing...' : mi.feitos >= mi.total ? ' ✓' : ''}` : (mi.ativo ? 'Starting...' : '');
  $('infoPrevias').textContent = s.previas ? `In use: ${fmt(s.previas.bytes)} of ${fmt(s.previas.limite)} (${s.previas.arquivos.toLocaleString('en-US')} previews)` : (s.cachePreviasMB === 0 ? 'Off: nothing is stored on disk.' : '');
  $('infoPastaCache').textContent = s.pastaCache || '';
  renderCifra(s.cifra);
  renderChave(s.apiKey);

  renderTransfers(s.transfers || []);
  renderStaged(s.stagedUploads || []);
  const pa = $('trPauseAll'), ra = $('trResumeAll');
  if (pa) pa.disabled = !!s.transfersPaused;
  if (ra) ra.disabled = !s.transfersPaused;
  renderAtividade(s.activity || []);
  const log = $('log');
  const fim = log.scrollTop + log.clientHeight >= log.scrollHeight - 10;
  log.textContent = s.log.join('\n');
  if (fim) log.scrollTop = log.scrollHeight;
}

// Activity list (copies driven by the mounted drive). Rows are reused and updated in place so a
// state refresh every second does not rebuild the list (no flicker) or leak speed samples.
function renderAtividade(list) {
  const at = $('atividade');
  if (!list.length) {
    if (at.dataset.vazio !== '1') { at.innerHTML = '<p class="vazio">No transfers right now.</p>'; at.dataset.vazio = '1'; at.dataset.sig = ''; }
    _ativRows.clear(); _spCache.clear();
    return;
  }
  at.dataset.vazio = '0';
  const keys = list.map((a, i) => a.type + ':' + a.name + ':' + i);
  const sig = keys.join('|');
  if (at.dataset.sig !== sig) {
    at.innerHTML = ''; _ativRows.clear(); at.dataset.sig = sig;
    list.forEach((a, i) => {
      const el = document.createElement('div'); el.className = 'item';
      const tipo = document.createElement('span'); tipo.className = 'tipo';
      const nome = document.createElement('span'); nome.className = 'nome';
      const meta = document.createElement('span');
      const txt = document.createElement('span');
      const btn = document.createElement('button');
      btn.className = 'sec oculto';
      btn.style.padding = '2px 8px'; btn.style.marginLeft = '8px'; btn.style.fontSize = '12px';
      btn.onclick = () => api.atividadeAcao(btn.dataset.id, btn.dataset.paused === '1' ? 'resume' : 'pause');
      meta.appendChild(txt); meta.appendChild(btn);
      const bar = document.createElement('div'); bar.className = 'barra';
      const fill = document.createElement('i'); bar.appendChild(fill);
      el.appendChild(tipo); el.appendChild(nome); el.appendChild(meta); el.appendChild(bar);
      at.appendChild(el);
      _ativRows.set(keys[i], { tipo, nome, txt, btn, fill });
    });
  }
  const seen = new Set();
  list.forEach((a, i) => {
    const row = _ativRows.get(keys[i]);
    if (!row) return;
    row.tipo.textContent = TYPE_LABEL[a.type] || a.type;
    row.nome.textContent = a.name;
    const now = Date.now();
    const key = a.type + ':' + a.name;
    seen.add(key);
    const prev = _spCache.get(key);
    let spd = 0;
    if (prev && now > prev.at) spd = Math.max(0, (a.done - prev.done) / ((now - prev.at) / 1000));
    _spCache.set(key, { done: a.done, at: now });
    const eta = (a.total && spd > 0 && a.done < a.total) ? (a.total - a.done) / spd : 0;
    const extra = (spd > 0 ? ` \u00b7 ${fmt(spd)}/s` : '') + (eta > 0 ? ` \u00b7 ETA ${fmtEta(eta)}` : '');
    row.txt.textContent = (a.total ? `${fmt(a.done)} / ${fmt(a.total)}` : fmt(a.done)) + extra;
    if (a.type === 'enviando' || a.type === 'baixando') {
      row.btn.classList.remove('oculto');
      row.btn.dataset.id = a.id;
      row.btn.dataset.paused = a.paused ? '1' : '0';
      row.btn.textContent = a.paused ? 'Resume' : 'Pause';
    } else row.btn.classList.add('oculto');
    const pct = a.total ? Math.min(100, (a.done / a.total) * 100) : 0;
    row.fill.style.width = pct.toFixed(1) + '%';
  });
  for (const k of [..._spCache.keys()]) if (!seen.has(k)) _spCache.delete(k);
}

// Background uploads copied onto the drive over FTP (staged files waiting for Telegram).
function renderStaged(list) {
  const el = $('stagedUploads');
  if (!el) return;
  const sig = JSON.stringify(list);
  if (el.dataset.sig === sig) return;
  el.dataset.sig = sig;
  el.innerHTML = '';
  for (const j of list) {
    const row = document.createElement('div'); row.className = 'tritem';
    const top = document.createElement('div'); top.className = 'top';
    const type = document.createElement('span'); type.className = 'tipo'; type.textContent = 'Background';
    const name = document.createElement('span'); name.className = 'nome'; name.textContent = j.dest;
    const status = j.failed ? `failed after ${j.attempts} attempt(s): ${j.error || ''}` : j.busy ? 'uploading...' : (j.attempts ? `retrying (attempt ${j.attempts})` : 'queued');
    const meta = document.createElement('span'); meta.className = 'meta';
    meta.textContent = `${fmt(j.size)} \u00b7 ${status}`;
    top.appendChild(type); top.appendChild(name); top.appendChild(meta);
    if (j.failed) {
      const btns = document.createElement('span'); btns.className = 'trbtns';
      const mk = (label, action) => { const b = document.createElement('button'); b.className = 'sec'; b.textContent = label; b.onclick = () => api.stageAcao(j.dest, action); return b; };
      btns.appendChild(mk('Retry', 'retry')); btns.appendChild(mk('Remove', 'remove'));
      top.appendChild(btns);
    }
    row.appendChild(top);
    el.appendChild(row);
  }
}

// ---------- events ----------
document.querySelectorAll('.nav').forEach((b) => b.addEventListener('click', async () => {
  document.querySelectorAll('.nav').forEach((x) => x.classList.toggle('ativo', x === b));
  telaAtual = b.dataset.tela;
  if (telaAtual === 'opcoes') carregarOpcoes();
  if (telaAtual === 'sync' && !conversas) carregarConversas();
  if (telaAtual === 'backup') bkCarregarLista();
  if (estado) render(estado);
}));

function normalizaTelefone(p) {
  let s = String(p || '').trim();
  let d = s.replace(/[^0-9]/g, '');
  if (s.startsWith('00')) d = d.slice(2); // 00xx -> +xx
  if (d.length < 8) return null;
  return '+' + d;
}

const previa = () => { const v = $('tel').value.trim(); const n = normalizaTelefone(v); $('telPrevia').textContent = v ? (n ? 'The code will be sent to: ' + n : 'Incomplete number: include the country code, e.g. +1 555 000 0000.') : ''; };
$('tel').addEventListener('input', previa);
document.querySelectorAll('.aba').forEach((b) => b.addEventListener('click', () => {
  aba = b.dataset.aba;
  document.querySelectorAll('.aba').forEach((x) => x.classList.toggle('ativo', x === b));
  if (aba === 'tel') { api.qrCancelar(); setTimeout(() => $('tel').focus(), 50); }
  else qrPedido = false; // generates the QR again
  if (estado) render(estado);
}));
api.aoErro((m) => { toast(m, true); qrPedido = aba === 'qr'; setTimeout(() => { qrPedido = false; if (estado) render(estado); }, 5000); });
$('btCodigo').onclick = async () => {
  const r = await chamar($('btCodigo'), 'enviarCodigo', $('tel').value);
  if (r) { $('dicaCod').textContent = r.viaApp ? 'The code arrived in the Telegram app (chat "Telegram").' : 'The code was sent by SMS.'; setTimeout(() => $('cod').focus(), 50); }
};
$('btVoltarTel').onclick = () => { aba = 'tel'; render({ ...estado, status: 'desconectado' }); };
$('btEntrar').onclick = async () => {
  const r = await chamar($('btEntrar'), 'entrar', $('cod').value);
  if (r && !r.needPassword) toast('Signed in! Mounting the drive...');
  if (r && r.needPassword) setTimeout(() => $('senha').focus(), 50);
};
$('btSenha').onclick = async () => {
  const r = await chamar($('btSenha'), 'senha', $('senha').value);
  $('senha').value = '';
  if (r) toast('Signed in! Mounting the drive...');
};
for (const [inp, bt] of [['tel', 'btCodigo'], ['cod', 'btEntrar'], ['senha', 'btSenha']]) {
  $(inp).addEventListener('keydown', (e) => { if (e.key === 'Enter') $(bt).click(); });
}

$('btMontar').onclick = async () => {
  toast('Mounting the drive...');
  if (await chamar($('btMontar'), 'montar', $('letra').value)) toast('Drive mounted! Open File Explorer.');
};
$('btAbrir').onclick = () => api.abrirUnidade();
$('btOutraConta').onclick = () => { qrPedido = false; api.pararReconexao(); };
$('btWinfsp').onclick = async () => { toast('Installing WinFsp... confirm the Windows prompt.'); if (await chamar($('btWinfsp'), 'instalarWinfsp')) toast('WinFsp installed! The drive now accepts files of any size.'); };
$('btDesmontar').onclick = () => chamar($('btDesmontar'), 'desmontar');
$('letra').addEventListener('focus', () => api.letras());

let pastaCacheEscolhida; // undefined = unchanged; '' = default
const modoEscolhido = () => (document.querySelector('input[name=modoEnvio]:checked') || {}).value || 'direto';
const atualizaModo = () => { const m = modoEscolhido(); $('lblCache').classList.toggle('oculto', !(m === 'cache' || m === 'resume')); };
document.querySelectorAll('input[name=modoEnvio]').forEach((r) => r.addEventListener('change', atualizaModo));
async function carregarOpcoes() {
  const o = await chamar(null, 'opcoes');
  if (!o) return;
  $('optAutoMount').checked = o.autoMount;
  $('optAutoStart').checked = o.autoStart;
  $('optCache').value = o.cacheSizeGB;
  $('optTransfers').value = o.transferConcurrency || 2;
  $('optPlayback').checked = o.playbackPriority;
  $('optMiniaturas').checked = o.miniaturas;
  document.querySelectorAll('input[name=modoEnvio]').forEach((r) => { r.checked = r.value === o.modoEnvio; });
  const sel = $('optPrevias');
  if (![...sel.options].some((x) => Number(x.value) === o.cachePreviasMB)) sel.add(new Option(`${o.cachePreviasMB} MB`, String(o.cachePreviasMB)));
  sel.value = String(o.cachePreviasMB);
  pastaCacheEscolhida = undefined;
  $('infoPastaCache').textContent = o.pastaCache;
  atualizaModo();
}
$('btPastaCache').onclick = async () => {
  const p = await chamar($('btPastaCache'), 'escolherPastaCache');
  if (p) { pastaCacheEscolhida = p; $('infoPastaCache').textContent = p + '  (click Save)'; }
};
$('btPastaPadrao').onclick = () => { pastaCacheEscolhida = ''; $('infoPastaCache').textContent = 'Default folder (click Save)'; };
$('btSalvarOpc').onclick = async () => {
  const o = { autoMount: $('optAutoMount').checked, autoStart: $('optAutoStart').checked, cacheSizeGB: Number($('optCache').value), transfersConcurrency: Number($('optTransfers').value), playbackPriority: $('optPlayback').checked, miniaturas: $('optMiniaturas').checked, modoEnvio: modoEscolhido(), cachePreviasMB: Number($('optPrevias').value) };
  if (pastaCacheEscolhida !== undefined) o.pastaCache = pastaCacheEscolhida;
  const r = await chamar($('btSalvarOpc'), 'salvarOpcoes', o);
  if (!r) return;
  pastaCacheEscolhida = undefined;
  toast(r.remontar === 'feito' ? 'Options saved. The drive was remounted with the new mode.' : r.remontar === 'depois' ? 'Options saved. The new mode applies when the uploads finish and the drive is mounted again.' : 'Options saved.');
  carregarOpcoes();
};

// ---------- Telegram app key (api_id / api_hash) ----------
function renderChave(k) {
  if (!k) return;
  $('chaveStatus').textContent = k.source === 'user' ? `Using your own key (api_id ${k.apiId}).`
    : k.source === 'builtin' ? `Using the key built into this copy (api_id ${k.apiId}).`
    : 'No app key yet: enter your own below to be able to sign in.';
  $('chaveIntro').textContent = k.source === 'none'
    ? 'This build does not include an app key. Register your own at my.telegram.org (API development tools) and paste api_id and api_hash below.'
    : 'TeleDrive talks to Telegram with an app key (api_id and api_hash) registered at my.telegram.org. This build ships with one; you can use your own instead.';
  $('chaveDetalhes').open = k.source !== 'builtin';
  $('btLimparChave').disabled = k.source !== 'user';
}
const recarregarEstado = () => chamar(null, 'estado').then((x) => x && render(x));
async function salvarChave(idEl, hashEl, botao, primeiraVez) {
  const id = $(idEl).value.trim();
  const hash = $(hashEl).value.trim();
  if (!id || !hash) return toast('Fill in both api_id and api_hash.', true);
  if (!primeiraVez && !confirm('Save this app key? If you are signed in, you will be signed out and will have to scan the QR code again.')) return;
  const cartao = $(idEl).closest('.cartao');
  const erroEl = cartao && cartao.querySelector('.erro-inline');
  if (erroEl) erroEl.classList.add('oculto');
  const rotulo = botao && botao.textContent;
  if (primeiraVez && botao) { botao.disabled = true; botao.textContent = 'Checking with Telegram...'; }
  try {
    if (primeiraVez) {
      // Ask Telegram first: a wrong key would otherwise leave the user staring at a QR code
      // that never loads, with no hint about what is wrong.
      const r = await api.validarChaveApi(id, hash);
      if (!r.ok) {
        if (erroEl) { erroEl.textContent = r.error; erroEl.classList.remove('oculto'); }
        toast(r.error, true);
        return;
      }
    }
    if (await chamar(botao, 'salvarChaveApi', id, hash)) {
      $(idEl).value = ''; $(hashEl).value = '';
      toast('App key accepted. Scan the QR code to sign in.');
      editandoChave = false;
      telaAtual = 'unidade';       // the drive screen now shows the QR code
      qrPedido = false;            // let the QR code start on the next update
      carregarOpcoes(); recarregarEstado();
    }
  } finally {
    if (primeiraVez && botao) { botao.disabled = false; if (rotulo) botao.textContent = rotulo; }
  }
}
$('btSalvarChave').onclick = () => salvarChave('apiId', 'apiHash', $('btSalvarChave'), false);
$('btSalvarChaveLogin').onclick = () => salvarChave('apiIdLogin', 'apiHashLogin', $('btSalvarChaveLogin'), !(estado && estado.hasApi));
$('btTrocarChave').onclick = () => { editandoChave = true; recarregarEstado(); };
$('btCancelarChave').onclick = () => { editandoChave = false; qrPedido = false; recarregarEstado(); };
$('btLimparChave').onclick = async () => {
  if (!confirm('Go back to the key built into this copy? You will be signed out if you are logged in.')) return;
  if (await chamar($('btLimparChave'), 'limparChaveApi')) {
    toast('Back to the built-in key.');
    carregarOpcoes(); recarregarEstado();
  }
};

// ---------- optional encryption ----------
function renderCifra(c) {
  if (!c) return;
  $('cifraNova').classList.toggle('oculto', c.existe);
  $('cifraDesbloq').classList.toggle('oculto', !c.precisaSenha);
  $('cifraAtiva').classList.toggle('oculto', !(c.existe && c.desbloqueada));
  if (document.activeElement !== $('optCifrar')) $('optCifrar').checked = c.ligado;
  $('cifraStatus').textContent = !c.existe ? 'Off.'
    : c.precisaSenha ? 'This account has encrypted files. Enter the password to open them on this computer.'
    : c.ligado ? '🔒 On: the next uploaded files are encrypted.' : 'Off for the next uploads (files already encrypted still open).';
}
const limpaSenhas = () => ['cifraSenha1', 'cifraSenha2', 'cifraSenhaDesbloq', 'cifraAtual', 'cifraNova1', 'cifraNova2'].forEach((id) => { $(id).value = ''; });
$('btCifraLigar').onclick = async () => {
  if ($('cifraSenha1').value.length < 6) return toast('The password must be at least 6 characters.', true);
  if ($('cifraSenha1').value !== $('cifraSenha2').value) return toast('The two passwords are not the same.', true);
  if (!confirm('Write this password down somewhere safe. If you forget it, nobody can open the encrypted files. Turn on encryption?')) return;
  if (await chamar($('btCifraLigar'), 'cifraLigar', $('cifraSenha1').value)) { limpaSenhas(); toast('Encryption on.'); }
};
$('btCifraDesbloq').onclick = async () => {
  if (await chamar($('btCifraDesbloq'), 'cifraDesbloquear', $('cifraSenhaDesbloq').value)) { limpaSenhas(); toast('Password accepted: the encrypted files open here now.'); }
};
$('optCifrar').onchange = async () => {
  const r = await chamar(null, $('optCifrar').checked ? 'cifraLigar' : 'cifraDesligar', '');
  if (r) toast($('optCifrar').checked ? 'The next files will be encrypted.' : 'Encryption off for the next uploads.');
};
$('btCifraTrocar').onclick = async () => {
  if ($('cifraNova1').value !== $('cifraNova2').value) return toast('The two new passwords are not the same.', true);
  if (await chamar($('btCifraTrocar'), 'cifraTrocar', $('cifraAtual').value, $('cifraNova1').value)) { limpaSenhas(); toast('Password changed.'); }
};
$('btBackup').onclick = async () => { if (await chamar($('btBackup'), 'backup')) toast('Index saved to the channel.'); };
$('btDados').onclick = () => api.abrirDados();

// ---------- backup ----------
let arquivoBackup = null;
api.aoBackupProgress((p) => {
  if (!p) return;
  const bar = $('bkBarra'); if (bar) bar.classList.remove('oculto');
  const st = $('bkStatus');
  if (st) st.textContent = `${p.label === 'restore' ? 'Restoring' : 'Backing up'}\u2026 ${fmt(p.done)}`;
});
const bkPararBarra = () => $('bkBarra').classList.add('oculto');
async function bkCarregarLista() {
  const el = $('bkLista');
  el.innerHTML = '<p class="vazio">Loading\u2026</p>';
  const r = await chamar(null, 'listarBackups', $('bkPasta').value || '/Backups');
  if (!r) { el.innerHTML = '<p class="vazio">Could not load backups.</p>'; return; }
  if (!r.items.length) { el.innerHTML = '<p class="vazio">No backups in this folder yet.</p>'; return; }
  el.innerHTML = '';
  for (const it of r.items) {
    const row = document.createElement('div');
    row.className = 'conv';
    row.innerHTML = '<span class="t"></span><span class="tag"></span>';
    row.querySelector('.t').textContent = it.path.slice(1);
    row.querySelector('.tag').textContent = `${fmt(it.size)}${it.mtime ? ' \u00b7 ' + new Date(it.mtime).toLocaleDateString('en-US') : ''}`;
    const b = document.createElement('button');
    b.className = 'sec'; b.textContent = 'Restore...';
    b.onclick = async () => {
      b.disabled = true;
      const res = await chamar(b, 'restaurarBackup', it.path);
      b.disabled = false; bkPararBarra();
      if (res) toast(`Restored to ${res.local}`);
    };
    row.appendChild(b);
    el.appendChild(row);
  }
}
$('bkEscolher').onclick = async () => {
  const p = await chamar($('bkEscolher'), 'escolherArquivoBackup');
  if (p) { arquivoBackup = p; $('bkArquivo').value = p; $('bkStatus').textContent = ''; }
};
$('bkEnviar').onclick = async () => {
  if (!arquivoBackup) return toast('Choose a file first.', true);
  $('bkStatus').textContent = 'Backing up\u2026';
  const r = await chamar($('bkEnviar'), 'backupArquivo', arquivoBackup, $('bkPasta').value, Number($('bkRetain').value) || 0);
  bkPararBarra();
  if (r) {
    const warn = r.consistent === false ? ` - copied as-is${r.note ? ': ' + r.note : ''}` : '';
    $('bkStatus').textContent = `Done: ${r.path} (${fmt(r.size)}, ${r.parts} part(s))${r.pruned ? `, pruned ${r.pruned}` : ''}${warn}`;
    toast('Backed up to the drive.');
    bkCarregarLista();
  } else { $('bkStatus').textContent = ''; }
};
$('bkAtualizar').onclick = () => bkCarregarLista();

// ---------- transfer queue (uploads / restores) ----------
function renderTransfers(list) {
  const el = $('transfers');
  if (!el) return;
  if (!list || !list.length) { el.innerHTML = ''; return; }
  el.innerHTML = '';
  for (const t of list) {
    const row = document.createElement('div'); row.className = 'tritem';
    const top = document.createElement('div'); top.className = 'top';
    const type = document.createElement('span'); type.className = 'tipo'; type.textContent = t.dir === 'down' ? 'Download' : 'Upload';
    const name = document.createElement('span'); name.className = 'nome'; name.textContent = t.name;
    const sp = t.status === 'done' ? '' : (t.speed ? ` \u00b7 ${fmt(t.speed)}/s` : '');
    const eta = (t.status === 'active' && t.eta) ? ` \u00b7 ETA ${fmtEta(t.eta)}` : '';
    const status = t.status === 'error' ? `error: ${t.error || ''}` : t.status;
    const meta = document.createElement('span'); meta.className = 'meta';
    meta.textContent = `${fmt(t.done)}${t.size ? ' / ' + fmt(t.size) : ''}${sp}${eta} \u00b7 ${status}`;
    top.appendChild(type); top.appendChild(name); top.appendChild(meta);
    const btns = document.createElement('span'); btns.className = 'trbtns';
    const mk = (label, action) => { const b = document.createElement('button'); b.className = 'sec'; b.textContent = label; b.onclick = () => api.transferAcao(t.id, action); return b; };
    if (t.status === 'active') btns.appendChild(mk('Pause', 'pause'));
    if (t.status === 'paused') btns.appendChild(mk('Resume', 'resume'));
    if (t.status === 'active' || t.status === 'paused' || t.status === 'queued') btns.appendChild(mk('Stop', 'stop'));
    if (t.status === 'done') btns.appendChild(mk('Delete from drive', 'delete'));
    if (t.status === 'done' || t.status === 'error' || t.status === 'canceled') btns.appendChild(mk('Remove', 'remove'));
    top.appendChild(btns);
    const bar = document.createElement('div'); bar.className = 'barra';
    const fill = document.createElement('i'); fill.style.width = (t.size ? Math.min(100, (t.done / t.size) * 100) : 0).toFixed(1) + '%';
    bar.appendChild(fill);
    row.appendChild(top); row.appendChild(bar);
    el.appendChild(row);
  }
}
// (Uploads at a time is configured in Options.)
$('trPauseAll').onclick = () => api.pausarTudo();
$('trResumeAll').onclick = () => api.retomarTudo();

// ---------- network access (FTP) ----------
function renderFtp(f) {
  if (!f) return;
  const on = $('ftpOn');
  if (on && document.activeElement !== on) on.checked = !!f.enabled;
  const portEl = $('ftpPort');
  if (portEl && document.activeElement !== portEl) portEl.value = f.port;
  const bindEl = $('ftpBind');
  if (bindEl && document.activeElement !== bindEl) bindEl.value = f.bind;
  $('ftpStatus').textContent = f.running
    ? `Running on port ${f.port} (${f.bind === '127.0.0.1' ? 'this computer only' : 'all interfaces'}). ${f.sessions.length} connection(s) open.`
    : f.enabled ? (f.error ? `Could not start: ${f.error}` : 'Starting...') : 'Stopped.';

  const ae = $('ftpEnderecos');
  const asig = JSON.stringify([f.running, f.addresses]);
  if (ae.dataset.sig !== asig) {
    ae.dataset.sig = asig;
    if (!f.running) ae.innerHTML = '<p class="vazio">Turn on the FTP server to see the addresses.</p>';
    else if (!f.addresses.length) ae.innerHTML = '<p class="vazio">No network interface found. Are you connected to a network?</p>';
    else {
      ae.innerHTML = '';
      for (const a of f.addresses) {
        const row = document.createElement('div'); row.className = 'conv';
        const t = document.createElement('span'); t.className = 't'; t.textContent = a;
        const c = document.createElement('button'); c.className = 'sec'; c.textContent = 'Copy';
        c.onclick = () => { (navigator.clipboard ? navigator.clipboard.writeText(a) : Promise.reject()).then(() => toast('Copied: ' + a)).catch(() => toast(a)); };
        row.appendChild(t); row.appendChild(c); ae.appendChild(row);
      }
    }
  }

  // shared local drives (checkboxes)
  const de = $('ftpDrives');
  const drives = f.drives || [];
  const dsig = JSON.stringify(drives.map((d) => [d.letter, d.selected]));
  if (de.dataset.sig !== dsig) {
    de.dataset.sig = dsig;
    if (!drives.length) de.innerHTML = '<p class="vazio">No other drives found.</p>';
    else {
      de.innerHTML = '';
      for (const d of drives) {
        const row = document.createElement('label'); row.className = 'conv';
        const cb = document.createElement('input'); cb.type = 'checkbox'; cb.checked = !!d.selected; cb.dataset.letter = d.letter;
        cb.onchange = async () => {
          const list = [...de.querySelectorAll('input[type=checkbox]')].filter((x) => x.checked).map((x) => x.dataset.letter);
          const r = await chamar(null, 'ftpSalvarShares', list);
          if (r) toast(`Shared drives: ${r.shares && r.shares.length ? r.shares.join(', ') : 'none'}.`);
        };
        const t = document.createElement('span'); t.className = 't'; t.textContent = `${d.letter}:${d.system ? '  (system)' : ''}`;
        row.appendChild(cb); row.appendChild(t); de.appendChild(row);
      }
    }
  }

  const ue = $('ftpUsuarios');
  const usig = JSON.stringify((f.users || []).map((u) => [u.id, u.username, u.readOnly]));
  if (ue.dataset.sig !== usig) {
    ue.dataset.sig = usig;
    const users = f.users || [];
    if (!users.length) ue.innerHTML = '<p class="vazio">No users yet. Add one above.</p>';
    else {
      ue.innerHTML = '';
      for (const u of users) {
        const row = document.createElement('div'); row.className = 'conv';
        const t = document.createElement('span'); t.className = 't'; t.textContent = u.username;
        const tag = document.createElement('span'); tag.className = 'tag'; tag.textContent = u.readOnly ? 'read-only' : 'read & write';
        const ro = document.createElement('button'); ro.className = 'sec'; ro.textContent = u.readOnly ? 'Allow writing' : 'Make read-only';
        ro.onclick = async () => { if (await chamar(ro, 'ftpAtualizarUsuario', u.id, { readOnly: !u.readOnly })) toast('Updated.'); };
        const rp = document.createElement('button'); rp.className = 'sec'; rp.textContent = 'Change password';
        rp.onclick = async () => { const p = prompt(`New password for "${u.username}" (at least 8 characters):`); if (!p) return; if (await chamar(rp, 'ftpAtualizarUsuario', u.id, { password: p })) toast('Password changed.'); };
        const del = document.createElement('button'); del.className = 'perigo'; del.textContent = 'Delete';
        del.onclick = async () => { if (!confirm(`Delete user "${u.username}"?`)) return; if (await chamar(del, 'ftpRemoverUsuario', u.id)) toast('User deleted.'); };
        row.appendChild(t); row.appendChild(tag); row.appendChild(ro); row.appendChild(rp); row.appendChild(del);
        ue.appendChild(row);
      }
    }
  }

  const se = $('ftpSessoes');
  const sessions = f.sessions || [];
  if (!sessions.length) { se.innerHTML = '<p class="vazio">No one connected.</p>'; }
  else {
    se.innerHTML = '';
    for (const s of sessions) {
      const row = document.createElement('div'); row.className = 'conv';
      const t = document.createElement('span'); t.className = 't'; t.textContent = `${s.user || '?'} @ ${s.ip}`;
      const tag = document.createElement('span'); tag.className = 'tag'; tag.textContent = s.since ? 'connected ' + new Date(s.since).toLocaleTimeString('en-US') : 'connected';
      const k = document.createElement('button'); k.className = 'sec'; k.textContent = 'Disconnect';
      k.onclick = async () => { if (await chamar(k, 'ftpDesconectar', s.id)) toast('Disconnected.'); };
      row.appendChild(t); row.appendChild(tag); row.appendChild(k);
      se.appendChild(row);
    }
  }
}
$('ftpSalvar').onclick = async () => {
  const o = { enabled: $('ftpOn').checked, port: Number($('ftpPort').value), bind: $('ftpBind').value };
  const r = await chamar($('ftpSalvar'), 'ftpConfig', o);
  if (r) { toast(r.running ? `FTP running on port ${r.port}.` : (o.enabled ? 'FTP could not start.' : 'FTP stopped.'), o.enabled && !r.running); renderFtp(r); }
};
$('ftpAddUser').onclick = async () => {
  const username = $('ftpNovoUser').value.trim();
  const password = $('ftpNovaSenha').value;
  const readOnly = $('ftpNovaPerm').value === 'ro';
  if (!username || password.length < 8) return toast('Enter a username and a password with at least 8 characters.', true);
  const r = await chamar($('ftpAddUser'), 'ftpAdicionarUsuario', { username, password, readOnly });
  if (r) { $('ftpNovoUser').value = ''; $('ftpNovaSenha').value = ''; toast('User added.'); }
};
$('btLimparPrevias').onclick = async () => { if (await chamar($('btLimparPrevias'), 'limparPrevias')) toast('Read cache cleared.'); };
$('btSair').onclick = async () => {
  if (!confirm('Sign out? The drive will be unmounted. The files stay in the Telegram channel.')) return;
  await chamar($('btSair'), 'sair');
};

// ---------- sync ----------
let conversas = null;
const quando = (t) => (t ? new Date(t).toLocaleString('en-US', { dateStyle: 'short', timeStyle: 'short' }) : '');
function renderSync(sy) {
  if (!sy) return;
  const st = $('syncStatus');
  if (sy.rodando) {
    const p = sy.progresso;
    st.textContent = p ? `Syncing "${p.conversa}"... ${p.vistos} checked, ${p.novos} new` : 'Syncing...';
  } else if (sy.ultimo) st.textContent = `Last sync: ${quando(sy.ultimo)} · ${sy.marcadas} chat(s) selected`;
  else st.textContent = sy.marcadas ? `${sy.marcadas} chat(s) selected. Click Sync now.` : 'Not synced yet. Select the chats below and click Sync now.';
  $('syncBarra').classList.toggle('oculto', !sy.rodando);
  $('btSincronizar').disabled = !!sy.rodando;
  if (document.activeElement !== $('optSyncAuto')) $('optSyncAuto').checked = sy.auto;
  if (!agendaMexida) {
    $('syncModo').value = sy.modo;
    const si = $('syncIntervalo');
    if (![...si.options].some((x) => Number(x.value) === sy.intervaloMin)) si.add(new Option(`${sy.intervaloMin} minutes`, String(sy.intervaloMin)));
    si.value = String(sy.intervaloMin);
    $('syncHorario').value = sy.horario;
    atualizaAgenda();
  }
  $('syncProxima').textContent = !sy.auto ? 'Automatic sync is off.' : !sy.marcadas ? 'Select at least one chat for automatic sync to work.' : sy.proxima ? `Next sync: ${quando(Math.max(sy.proxima, Date.now()))}` : '';
  desenharPastas(sy.pastas || []);
}
let pastasAssin = '';
function desenharPastas(lista) {
  const assin = JSON.stringify(lista);
  if (assin === pastasAssin) return;
  pastasAssin = assin;
  const el = $('listaPastas');
  if (!lista.length) { el.innerHTML = '<p class="vazio">No folders yet. Create a folder in the drive or a private channel on Telegram.</p>'; return; }
  el.innerHTML = '';
  for (const p of lista) {
    const row = document.createElement('div');
    row.className = 'conv';
    row.innerHTML = '<span class="t"></span><span class="tag"></span>';
    row.querySelector('.t').textContent = p.path.slice(1) + (p.title && p.title !== p.path.slice(1) ? `  (channel "${p.title}")` : '');
    row.querySelector('.tag').textContent = p.apagado ? 'channel deleted on Telegram' : p.off ? 'out of the drive' : `${p.arquivos} file(s) · synced`;
    if (p.off && !p.apagado) {
      const b = document.createElement('button');
      b.className = 'sec'; b.textContent = 'Bring back';
      b.onclick = async () => { if (await chamar(b, 'reativarPasta', p.chave)) toast('Folder back in the drive. The files show up as they load.'); };
      row.appendChild(b);
    }
    if (p.off || p.apagado) {
      const f = document.createElement('button');
      f.className = 'sec'; f.textContent = 'Remove from list';
      f.onclick = async () => {
        if (!confirm(`Remove "${p.path.slice(1)}" from this list? The Telegram channel is not touched: if it still exists with files, they stay there.`)) return;
        if (await chamar(f, 'esquecerPasta', p.chave)) toast('Removed from the list.');
      };
      row.appendChild(f);
    }
    el.appendChild(row);
  }
}
const rotulo = { salvas: 'Saved Messages', canal: 'Channel', grupo: 'Group' };
function desenharConversas() {
  const lista = $('listaConv');
  const f = $('filtroConv').value.trim().toLowerCase();
  lista.innerHTML = '';
  const mostrar = conversas.filter((c) => !f || c.title.toLowerCase().includes(f));
  if (!mostrar.length) { lista.innerHTML = '<p class="vazio">No chats found.</p>'; return; }
  for (const c of mostrar) {
    const el = document.createElement('label');
    el.className = 'conv';
    el.innerHTML = '<input type="checkbox"><span class="t"></span><span class="tag"></span>';
    el.querySelector('input').checked = c.on;
    el.querySelector('input').onchange = (e) => { c.on = e.target.checked; };
    el.querySelector('.t').textContent = c.title;
    el.querySelector('.tag').textContent = [rotulo[c.kind], c.kind !== 'salvas' && c.criador ? 'yours' : '', c.jaSincronizada ? 'synced' : ''].filter(Boolean).join(' · ');
    lista.appendChild(el);
  }
}
async function carregarConversas() {
  $('listaConv').innerHTML = '<p class="vazio">Loading your chats...</p>';
  const r = await chamar(null, 'conversas');
  if (!r) { $('listaConv').innerHTML = '<p class="vazio">Could not load the chats.</p>'; return; }
  conversas = r;
  desenharConversas();
}
const escolha = () => (conversas || []).map(({ key, title, kind, ref, on }) => ({ key, title, kind, ref, on }));
$('filtroConv').addEventListener('input', () => conversas && desenharConversas());
$('btMarcarMeus').onclick = () => { if (!conversas) return; conversas.forEach((c) => { c.on = c.kind === 'salvas' || c.criador; }); desenharConversas(); };
$('btDesmarcar').onclick = () => { if (!conversas) return; conversas.forEach((c) => { c.on = false; }); desenharConversas(); };
$('btSalvarConv').onclick = async () => { if (conversas && await chamar($('btSalvarConv'), 'salvarSync', { conversas: escolha() })) toast('Selection saved.'); };
$('optSyncAuto').onchange = () => chamar(null, 'salvarSync', { conversas: [], auto: $('optSyncAuto').checked });
let agendaMexida = false;
function atualizaAgenda() {
  $('lblIntervalo').classList.toggle('oculto', $('syncModo').value !== 'intervalo');
  $('lblHorario').classList.toggle('oculto', $('syncModo').value !== 'horario');
}
for (const id of ['syncModo', 'syncIntervalo', 'syncHorario']) $(id).addEventListener('input', () => { agendaMexida = true; atualizaAgenda(); });
$('btSalvarAgenda').onclick = async () => {
  const r = await chamar($('btSalvarAgenda'), 'salvarSync', { conversas: [], auto: $('optSyncAuto').checked, modo: $('syncModo').value, intervaloMin: Number($('syncIntervalo').value), horario: $('syncHorario').value });
  if (r) { agendaMexida = false; toast($('syncModo').value === 'horario' ? `Schedule saved: every day at ${$('syncHorario').value}.` : 'Schedule saved.'); }
};
$('btSincronizar').onclick = async () => {
  if (conversas && !(await chamar($('btSincronizar'), 'salvarSync', { conversas: escolha() }))) return;
  if (conversas && !conversas.some((c) => c.on)) return toast('Select at least one chat.', true);
  if (await chamar($('btSincronizar'), 'sincronizar')) toast('Syncing... the files show up in the Telegram folder of the drive.');
};
$('btBuscar').onclick = async () => {
  const r = await chamar($('btBuscar'), 'buscarMudancas');
  if (r !== null) toast(r === true ? 'Changes from the other computer applied.' : 'Everything is already the same.');
};

api.aoMudarEstado(render);
chamar(null, 'estado').then((s) => s && render(s));

// --- newer version banner --------------------------------------------------------------------
// The main process asks GitHub at most once an hour and answers with { disponivel, versao, url }.
// Nothing is downloaded automatically: the user gets a link to the release page.
function mostrarAtualizacao(r) {
  const caixa = $('avisoAtualizacao');
  if (!caixa || !r || !r.disponivel) return;
  caixa.dataset.versao = r.versao;
  $('txtAtualizacao').textContent = `Version ${r.versao} is available — you have ${r.atual}.`;
  caixa.classList.remove('oculto');
}
async function checarAtualizacao(forcar = false, botao = null) {
  const r = await chamar(botao, 'verificarAtualizacao', forcar);
  if (!r) return;
  mostrarAtualizacao(r);
  if (forcar && !r.disponivel) toast(`You are on the latest version (v${r.atual}).`);
}
$('btChecarAtualizacao').onclick = () => checarAtualizacao(true, $('btChecarAtualizacao'));
$('btBaixarAtualizacao').onclick = () => chamar($('btBaixarAtualizacao'), 'abrirAtualizacao');
$('btIgnorarAtualizacao').onclick = async () => {
  const caixa = $('avisoAtualizacao');
  const versao = caixa.dataset.versao;
  caixa.classList.add('oculto');
  if (versao) await chamar(null, 'ignorarAtualizacao', versao);
};
checarAtualizacao();

// Used by build/verify-login-flow.js, which loads this page in a hidden window.
export { render, salvarChave, checarAtualizacao };
