'use strict';
// Sincronização:
//  1) importa arquivos que já estão no Telegram (Mensagens Salvas, grupos, canais) para a unidade,
//     organizados em \Telegram\<conversa>\<Fotos|Vídeos|...>. Nada é reenviado: a unidade só aponta
//     para a mensagem original. Apagar na unidade NÃO apaga a mensagem original.
//  2) mescla o índice entre computadores (merge de 3 vias: base, local, remoto).
const path = require('path');
const { norm, keyOf, parentOf } = require('./index-store');
const { infoMidia } = require('./telegram');

const PASTA_RAIZ = '/Telegram';

const CATEGORIAS = [
  ['Photos', /^(jpe?g|png|gif|webp|bmp|heic|heif|tiff?|svg|ico|raw|cr2|nef|dng|psd)$/],
  ['Videos', /^(mp4|mkv|avi|mov|wmv|flv|webm|m4v|3gp|ts|mts|m2ts|mpe?g|vob)$/],
  ['Music', /^(mp3|wav|flac|aac|ogg|oga|opus|m4a|wma|aiff?|mid|midi)$/],
  ['Documents', /^(pdf|docx?|xlsx?|xlsm|pptx?|txt|rtf|odt|ods|odp|csv|epub|mobi|azw3?|md|json|xml|html?|srt|ass)$/],
  ['Programs', /^(exe|msi|msix|appx|apk|apks|xapk|apkm|aab|dmg|pkg|deb|rpm|appimage|bat|cmd|ps1|jar|sh|reg)$/],
  ['Archives', /^(zip|rar|7z|tar|gz|tgz|bz2|xz|zst|iso|img|cab)$/],
];

// Folder names from the Portuguese build -> English build.
// Only the index is renamed: no message is re-uploaded, moved or deleted on Telegram.
const CATEGORIAS_ANTIGAS = { Fotos: 'Photos', 'Vídeos': 'Videos', 'Músicas': 'Music', Documentos: 'Documents', Programas: 'Programs', Compactados: 'Archives', Outros: 'Other' };
const RE_CATEGORIA_ANTIGA = new RegExp('^' + PASTA_RAIZ + '/([^/]+)/(' + Object.keys(CATEGORIAS_ANTIGAS).join('|') + ')$');

function categoria(nome, mime) {
  const ext = path.extname(nome || '').slice(1).toLowerCase();
  for (const [cat, re] of CATEGORIAS) if (re.test(ext)) return cat;
  const m = String(mime || '');
  if (m.startsWith('image/')) return 'Photos';
  if (m.startsWith('video/')) return 'Videos';
  if (m.startsWith('audio/')) return 'Music';
  if (/pdf|msword|officedocument|text\//.test(m)) return 'Documents';
  if (/android\.package|msdownload|x-msi/.test(m)) return 'Programs';
  if (/zip|rar|7z|compressed|tar/.test(m)) return 'Archives';
  return 'Other';
}

/** Nome válido no Windows. */
function nomeSeguro(s, padrao) {
  let n = String(s || '').replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').replace(/\s+/g, ' ').trim().replace(/[. ]+$/, '');
  if (/^(con|prn|aux|nul|com\d|lpt\d)(\..*)?$/i.test(n)) n = '_' + n;
  if (!n) n = padrao || 'unnamed';
  if (n.length > 150) { const ext = path.extname(n).slice(0, 12); n = n.slice(0, 150 - ext.length) + ext; }
  return n;
}

const chaveDoRef = (ref) => (ref.type === 'self' ? 'self' : (ref.type === 'channel' ? 'c' : ref.type === 'chat' ? 'g' : 'u') + ref.id);
const chaveDaParte = (pt) => (pt.chat ? chaveDoRef(pt.chat) + ':' + pt.msgId : null);

/** Caminho livre: "foto.jpg", "foto (2).jpg", ... */
function caminhoLivre(index, p) {
  if (!index.get(p)) return p;
  const ext = path.posix.extname(p);
  const base = p.slice(0, p.length - ext.length);
  for (let i = 2; ; i++) { const c = `${base} (${i})${ext}`; if (!index.get(c)) return c; }
}

/** true when p (or one of its parent folders) is in the excluded list (meta.exclude). */
function estaExcluido(index, p) {
  const ex = index && index.meta && index.meta.exclude;
  if (!ex) return false;
  const k = keyOf(p);
  const segs = k.split('/').filter(Boolean);
  let cur = '';
  for (const s of segs) {
    cur += '/' + s;
    const e = ex[cur];
    if (e && e.on !== false) return true;
  }
  return false;
}

/** Drive folder used for a synced chat: /Telegram/<safe chat name>. */
const pastaDaConversa = (c) => `${PASTA_RAIZ}/${nomeSeguro(c.title, 'Chat')}`;

/**
 * Importa os arquivos novos das conversas marcadas.
 * @param tg TelegramStorage   @param index IndexStore   @param conversas lista de meta.sync.chats marcadas
 */
async function importarConversas(tg, index, conversas, { log, progresso, cancelado } = {}) {
  const conhecidas = new Set();
  for (const n of index.nodes.values()) if (n.type === 'file') for (const pt of n.parts || []) { const k = chaveDaParte(pt); if (k) conhecidas.add(k); }
  let total = 0;
  for (const c of conversas) {
    if (cancelado && cancelado()) break;
    const pasta = pastaDaConversa(c);
    const ck = chaveDoRef(c.ref);
    if (estaExcluido(index, pasta)) { if (log) log(`Sync: ${c.title} is excluded.`); continue; }
    let maior = c.lastId || 0, novos = 0, vistos = 0, cancelou = false;
    if (progresso) progresso({ conversa: c.title, novos: 0, vistos: 0 });
    for await (const { msg, info } of tg.varrerMidia(c.ref, c.lastId || 0)) {
      if (cancelado && cancelado()) { cancelou = true; break; }
      vistos++;
      maior = Math.max(maior, msg.id);
      if (!info || conhecidas.has(ck + ':' + msg.id)) continue;
      const dir = `${pasta}/${categoria(info.name, info.mime)}`;
      if (estaExcluido(index, dir)) continue;
      index.mkdirp(dir, true);
      const p = caminhoLivre(index, `${dir}/${nomeSeguro(info.name, 'file_' + msg.id)}`);
      const mtime = (msg.date || 0) * 1000 || Date.now();
      const tombAt = index.meta.tombstones?.[keyOf(p)] || 0;
      if (tombAt >= mtime) { conhecidas.add(ck + ':' + msg.id); continue; }
      const parte = { msgId: msg.id, size: info.size, chat: c.ref };
      if (info.thumb) parte.thumb = info.thumb;
      index.putFile(p, { size: info.size, parts: [parte], mtime });
      conhecidas.add(ck + ':' + msg.id);
      novos++; total++;
      if (progresso && novos % 10 === 0) progresso({ conversa: c.title, novos, vistos });
    }
    // A scan cut short (app closing / sign out) must not move the cursor: the messages that were
    // not reached yet are older than the newest one and would be skipped forever.
    if (!cancelou) {
      c.lastId = maior;
      c.sinc = Date.now();
      index.changed();
      if (log) log(`Sync: ${c.title} -> ${novos} new file(s).`);
    }
  }
  return total;
}

/**
 * Renames legacy Portuguese category folders (\Telegram\<chat>\Fotos) to the English
 * ones. Idempotent: a second run finds nothing to do. Only index paths change, so no
 * file is re-uploaded and the Telegram messages stay where they are.
 */
function migrarCategorias(index, log) {
  const alvos = [];
  for (const n of index.nodes.values()) {
    if (n.type === 'dir' && RE_CATEGORIA_ANTIGA.test(n.path)) alvos.push(n.path);
  }
  let movidos = 0;
  for (const p of alvos) {
    const m = p.match(RE_CATEGORIA_ANTIGA);
    const novo = `${PASTA_RAIZ}/${m[1]}/${CATEGORIAS_ANTIGAS[m[2]]}`;
    if (index.get(novo)) { if (log) log(`Category migration: kept ${p} (${novo} already exists).`); continue; }
    try { index.move(p, novo); movidos++; }
    catch (e) { if (log) log(`Category migration failed for ${p}:`, e.message); }
  }
  if (movidos && log) log(`Category migration: ${movidos} folder(s) renamed to English.`);
  return movidos;
}

// ---------- mesclagem entre computadores ----------
const assinatura = (n) => (!n ? null : n.type === 'dir' ? 'd' : JSON.stringify([n.size, n.parts, n.mtime]));

function mesclarMeta(base, local, remoto) {
  const out = { ...(remoto || {}), ...(local || {}) };
  const cb = base?.sync?.chats || {}, cl = local?.sync?.chats || {}, cr = remoto?.sync?.chats || {};
  const chats = {};
  for (const k of new Set([...Object.keys(cl), ...Object.keys(cr)])) {
    const l = cl[k], r = cr[k];
    let esc = !l ? r : !r ? l : (l.at || 0) >= (r.at || 0) ? l : r;
    esc = { ...esc, lastId: Math.max(l?.lastId || 0, r?.lastId || 0, cb[k]?.lastId || 0) };
    chats[k] = esc;
  }
  out.sync = { ...(remoto?.sync || {}), ...(local?.sync || {}), chats };
  // chave de criptografia: vale a mais nova (troca de senha feita em outro PC)
  if (local?.cifra || remoto?.cifra) out.cifra = (local?.cifra?.at || 0) >= (remoto?.cifra?.at || 0) ? (local?.cifra || remoto.cifra) : remoto.cifra;
  // pastas = canais: junta por canal (a mais recente vence; lastId = maior)
  const porCanal = new Map();
  for (const lado of [base?.pastas, remoto?.pastas, local?.pastas]) {
    for (const e of Object.values(lado || {})) {
      if (!e || !e.ref) continue;
      const id = String(e.ref.id);
      const atual = porCanal.get(id);
      const lastId = Math.max(atual?.lastId || 0, e.lastId || 0);
      porCanal.set(id, !atual || (e.at || 0) >= (atual.at || 0) ? { ...e, lastId } : { ...atual, lastId });
    }
  }
  // Channels removed on purpose (deleted on Telegram or forgotten) stay removed even when the other
  // computer still has the old entry in its index.
  const removidas = {};
  for (const lado of [local?.pastasRemovidas, remoto?.pastasRemovidas]) {
    for (const [id, at] of Object.entries(lado || {})) removidas[id] = Math.max(removidas[id] || 0, Number(at) || 0);
  }
  if (Object.keys(removidas).length) out.pastasRemovidas = removidas; else delete out.pastasRemovidas;
  const ids = new Set([...Object.values(local?.pastas || {}), ...Object.values(remoto?.pastas || {})].filter((e) => e && e.ref).map((e) => String(e.ref.id)));
  out.pastas = {};
  for (const id of ids) {
    const e = porCanal.get(id);
    if (removidas[id] && removidas[id] >= (e.at || 0)) continue;
    out.pastas[keyOf(e.path)] = e;
  }
  // excluded folders: newest change per path wins (on: false means included again)
  const excl = {};
  for (const k of new Set([...Object.keys(local?.exclude || {}), ...Object.keys(remoto?.exclude || {})])) {
    const l = local?.exclude?.[k], r = remoto?.exclude?.[k];
    excl[k] = !l ? r : !r ? l : (l.at || 0) >= (r.at || 0) ? l : r;
  }
  if (Object.keys(excl).length) out.exclude = excl; else delete out.exclude;
  // delete settings: newest wins
  const dl = local?.deletar, dr = remoto?.deletar;
  if (dl || dr) out.deletar = !dl ? dr : !dr ? dl : ((dl.at || 0) >= (dr.at || 0) ? dl : dr);
  else delete out.deletar;
  // recycle bin: union of items by id; ids cleaned (restored/purged) on either side stay removed
  const ll = local?.lixeira, lr = remoto?.lixeira;
  if (ll || lr) {
    const ref = (ll && ll.ref && ll.ref.id) ? ll.ref : (lr && lr.ref && lr.ref.id) ? lr.ref : (ll?.ref || lr?.ref || null);
    const limpos = {};
    for (const lado of [ll?.limpos, lr?.limpos]) for (const [id, at] of Object.entries(lado || {})) limpos[id] = Math.max(limpos[id] || 0, Number(at) || 0);
    const itens = {};
    for (const lado of [ll?.itens, lr?.itens]) {
      for (const [id, it] of Object.entries(lado || {})) {
        if (!it || limpos[id]) continue;
        if (!itens[id] || (it.deletedAt || 0) > (itens[id].deletedAt || 0)) itens[id] = it;
      }
    }
    out.lixeira = { ref, itens, limpos };
  } else delete out.lixeira;
  return out;
}

const TOMBSTONE_TTL_MS = 30 * 24 * 3600 * 1000;

/** Merge de 3 vias dos índices (JSON de IndexStore.toJSON). Retorna {json, igualAoRemoto}. */
function mesclarIndices(base, local, remoto) {
  const mapa = (j) => new Map((j?.nodes || []).filter((n) => n.path !== '/').map((n) => [keyOf(n.path), n]));
  const B = mapa(base), L = mapa(local), R = mapa(remoto);
  const now = Date.now();
  const tl = local?.meta?.tombstones || {}, tr = remoto?.meta?.tombstones || {};
  const tombstones = {};
  for (const k of new Set([...Object.keys(tl), ...Object.keys(tr)])) {
    const at = Math.max(Number(tl[k]) || 0, Number(tr[k]) || 0);
    if (at > 0 && !(at > 1e12 && now - at > TOMBSTONE_TTL_MS)) tombstones[k] = at;
  }
  const out = new Map();
  for (const k of new Set([...L.keys(), ...R.keys()])) {
    const b = B.get(k), l = L.get(k), r = R.get(k);
    const sb = assinatura(b), sl = assinatura(l), sr = assinatura(r);
    let pega = null;
    if (l && r) pega = sl === sr ? l : sl === sb ? r : sr === sb ? l : ((r.mtime || 0) > (l.mtime || 0) ? r : l);
    else if (l) pega = b && sl === sb ? null : l;       // apagado no outro computador
    else pega = b && sr === sb ? null : r;              // apagado neste computador
    const tombAt = tombstones[k] || 0;
    if (pega && tombAt) {
      const nodeTime = Math.max(Number(pega.mtime) || 0, Number(pega.ctime) || 0);
      if (tombAt >= nodeTime) pega = null;
      else delete tombstones[k];
    }
    if (pega) out.set(k, pega);
  }
  const meta = mesclarMeta(base?.meta, local?.meta, remoto?.meta);
  if (Object.keys(tombstones).length) meta.tombstones = tombstones;
  else delete meta.tombstones;
  const nodes = [...out.values()];
  let igual = nodes.length === R.size && nodes.every((n) => assinatura(R.get(keyOf(n.path))) === assinatura(n));
  if (igual) {
    const rr = remoto?.meta || {};
    if (JSON.stringify(meta.sync?.chats || {}) !== JSON.stringify(rr.sync?.chats || {})) igual = false;
    const limpa = (x) => (x && typeof x === 'object' && !Array.isArray(x) && !Object.keys(x).length ? null : (x || null));
    for (const k of ['pastas', 'pastasRemovidas', 'cifra', 'tombstones', 'exclude', 'deletar', 'lixeira', 'setup']) {
      if (JSON.stringify(limpa(meta[k])) !== JSON.stringify(limpa(rr[k]))) { igual = false; break; }
    }
  }
  return {
    json: { app: 'xerife-teledisco', version: 1, rev: Math.max(local?.rev || 0, remoto?.rev || 0) + (igual ? 0 : 1), nodes, meta },
    igualAoRemoto: igual,
  };
}

/** Verifica no canal principal do TeleDisco se algum arquivo teve sua mensagem apagada no Telegram. */
async function reconciliarMensagensPrincipal(tg, index, log) {
  const itens = [];
  for (const n of index.nodes.values()) {
    if (n.type !== 'file') continue;
    for (const pt of n.parts || []) {
      if (!pt.chat && Number.isInteger(pt.msgId)) itens.push({ path: n.path, id: pt.msgId });
    }
  }
  if (!itens.length) return 0;
  const sumiram = new Set();
  const lotes = [];
  for (let a = 0; a < itens.length; a += 100) lotes.push(itens.slice(a, a + 100));
  const resultados = new Array(lotes.length);
  let prox = 0;
  const worker = async () => {
    while (prox < lotes.length) {
      const i = prox++;
      resultados[i] = await tg.mensagensExistem(null, lotes[i].map((x) => x.id));
    }
  };
  await Promise.all(Array.from({ length: Math.min(4, lotes.length) }, worker));
  for (let li = 0; li < lotes.length; li++) {
    const lote = lotes[li], existe = resultados[li] || [];
    lote.forEach((x, j) => { if (!existe[j]) sumiram.add(x.path); });
  }
  let removidos = 0;
  for (const p of sumiram) {
    if (!index.get(p)) continue;
    // Only the index entry is removed: no other Telegram message is deleted here, so a file whose
    // message looks gone can always be recovered by a deep scan.
    index.remove(p);
    removidos++;
  }
  if (removidos && log) log(`Main channel: ${removidos} file(s) deleted on Telegram removed from the drive.`);
  return removidos;
}

/**
 * Finds media messages in the main drive channel that are not referenced by any file in the index
 * and adds them back to the drive. Files uploaded by the drive carry the original path in the
 * caption ("📁 /path"); split uploads ("(part i/n)") are rebuilt only when every part is present.
 */
async function recuperarCanalPrincipal(tg, index, log) {
  if (!tg || !tg.peer || typeof tg.varrerPrincipal !== 'function') return 0;
  const principalId = tg.peer.channelId ? String(tg.peer.channelId) : null;
  const usados = index.usedTags();
  const usadoMain = (id) => usados.has('tdc:' + id) || (principalId && usados.has('c' + principalId + ':' + id));
  const RE_PARTE = /^📁\s*(.*?)\s*\((?:part|parte)\s+(\d+)(?:\s*\/\s*(\d+))?\)\s*$/i;
  const singles = [];
  const partes = new Map(); // path -> [{ indice, totalPartes, msg, size, mtime }]
  const soltos = [];
  for await (const msg of tg.varrerPrincipal()) {
    if (!msg || usadoMain(msg.id)) continue;
    const info = infoMidia(msg, { incluirCurtos: true });
    if (!info) continue;
    const legenda = String(msg.message || '');
    const mtime = (msg.date || 0) * 1000 || Date.now();
    if (legenda.startsWith('📁 ')) {
      const mp = RE_PARTE.exec(legenda);
      if (mp) {
        const orig = norm(mp[1].trim());
        if (!orig || orig === '/') continue;
        if (!partes.has(orig)) partes.set(orig, []);
        partes.get(orig).push({ indice: Number(mp[2]), totalPartes: Number(mp[3] || 0), msg, size: info.size, mtime, thumb: info.thumb });
        continue;
      }
      const orig = norm(legenda.slice(2).trim());
      if (orig && orig !== '/') { singles.push({ path: orig, msg, info, mtime }); continue; }
    }
    soltos.push({ msg, info, mtime });
  }
  let total = 0;
  const colocar = (destino, parts, size, mtime) => {
    if (!destino || destino === '/') return false;
    if (estaExcluido(index, destino) || index.get(destino)) return false;
    const tombAt = index.meta.tombstones?.[keyOf(destino)] || 0;
    if (tombAt >= mtime) return false;
    const dir = parentOf(destino);
    const dn = index.get(dir);
    if (dn && dn.type !== 'dir') return false;
    index.mkdirp(dir, true);
    const p = caminhoLivre(index, destino);
    index.putFile(p, { size, parts, mtime });
    total++;
    if (log) log(`Recovered from the main channel: ${p} (${(size / 1048576).toFixed(1)} MB)`);
    return true;
  };
  // newest first, so a duplicate older copy does not take the original path
  singles.sort((a, b) => b.mtime - a.mtime);
  for (const s of singles) {
    const parte = { msgId: s.msg.id, size: s.info.size };
    if (s.info.thumb) parte.thumb = s.info.thumb;
    colocar(s.path, [parte], s.info.size, s.mtime);
  }
  for (const [dest, lista] of partes) {
    const totalPartes = Math.max(0, ...lista.map((x) => x.totalPartes));
    const porIndice = new Map();
    for (const x of lista) { const cur = porIndice.get(x.indice); if (!cur || x.mtime >= cur.mtime) porIndice.set(x.indice, x); }
    const indices = [...porIndice.keys()].sort((a, b) => a - b);
    const completo = totalPartes > 1 && indices.length === totalPartes && indices[0] === 1 && indices[indices.length - 1] === totalPartes;
    if (!completo) continue;
    const ts = indices.map((i) => porIndice.get(i));
    const parts = ts.map((x) => { const pt = { msgId: x.msg.id, size: x.size }; if (x.thumb) pt.thumb = x.thumb; return pt; });
    const size = parts.reduce((a, x) => a + (x.size || 0), 0);
    colocar(dest, parts, size, Math.max(...ts.map((x) => x.mtime)));
  }
  soltos.sort((a, b) => a.mtime - b.mtime);
  for (const s of soltos) {
    const parte = { msgId: s.msg.id, size: s.info.size };
    if (s.info.thumb) parte.thumb = s.info.thumb;
    colocar(`/Recovered/${nomeSeguro(s.info.name, 'file_' + s.msg.id)}`, [parte], s.info.size, s.mtime);
  }
  return total;
}

module.exports = { importarConversas, mesclarIndices, migrarCategorias, reconciliarMensagensPrincipal, recuperarCanalPrincipal, categoria, nomeSeguro, chaveDoRef, chaveDaParte, PASTA_RAIZ, estaExcluido, pastaDaConversa, caminhoLivre };
