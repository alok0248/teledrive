'use strict';
// Pastas = canais privados.
//  - Cada pasta criada na raiz da unidade (menos \Telegram) ganha um canal privado com o mesmo nome;
//    os arquivos dessa pasta (e subpastas) vão para esse canal.
//  - Cada canal privado seu (inclusive criado pelo celular) vira uma pasta na unidade; o que for
//    enviado no canal aparece na pasta, e o que for apagado no canal some da pasta.
//  - Renomear a pasta renomeia o canal (e vice-versa).
//  - Apagar a pasta inteira só tira ela da unidade: o canal e os arquivos continuam no Telegram
//    (proteção contra perda). Dá para trazer de volta na aba Sincronizar.
// Tudo fica no índice (meta.pastas), então os outros computadores recebem junto.
const path = require('path');
const { keyOf, parentOf, baseOf, norm } = require('./index-store');
const { nomeSeguro, chaveDaParte, PASTA_RAIZ, estaExcluido } = require('./sync');

const ESPERA_LEGENDA = 10 * 60 * 1000; // arquivos enviados pela unidade de outro PC: espera o índice dele chegar
// Caption of a split upload made by the drive: "📁 /software/file.iso (part 1/4)" (older builds: "parte").
const RE_LEGENDA_PARTE = /^📁\s*(.*?)\s*\((?:part|parte)\s+(\d+)(?:\s*\/\s*(\d+))?\)\s*$/i;
const ESPERA_PARTES = 3 * 60 * 60 * 1000; // max wait for the remaining parts of an upload still in progress
const tag = (pt) => chaveDaParte(pt) || 'tdc:' + pt.msgId;

class Pastas {
  /** @param {import('./engine').Engine} engine */
  constructor(engine) {
    this.e = engine;
    this.pendentes = new Set();
    this._criando = new Map();
    this._timer = null;
  }

  get index() { return this.e.index; }
  get tg() { return this.e.tg; }
  log(...a) { this.e.log(...a); }

  mapa() { const m = this.index.meta; if (!m.pastas || typeof m.pastas !== 'object') m.pastas = {}; return m.pastas; }

  /** Pasta da raiz que contém p ("/Fotos/2024/a.jpg" -> "/Fotos"); null para a raiz e para \Telegram. */
  topo(p) {
    const n = norm(p);
    const seg = n.split('/')[1];
    if (!seg) return null;
    const t = '/' + seg;
    if (keyOf(t) === keyOf(PASTA_RAIZ)) return null;
    return t;
  }

  entrada(top) { return top ? this.mapa()[keyOf(top)] || null : null; }
  porCanal(id) { return Object.values(this.mapa()).find((x) => x.ref && String(x.ref.id) === String(id)) || null; }

  /** Canal onde guardar um arquivo novo em p (null = canal principal do TeleDisco). Cria o canal se precisar. */
  async canalPara(p) {
    const top = this.topo(p);
    if (!top || norm(p) === top) return null;
    if (estaExcluido(this.index, top)) return null;
    const node = this.index.get(top);
    if (!node || node.type !== 'dir') return null;
    const e = this.entrada(top);
    if (e && !e.off) return e.ref;
    return (await this._criar(top)).ref;
  }

  _criar(top) {
    const k = keyOf(top);
    if (this._criando.has(k)) return this._criando.get(k);
    const pr = (async () => {
      const antiga = this.mapa()[k];
      if (antiga && antiga.off) { // a pasta voltou: reaproveita o canal antigo
        antiga.off = false; antiga.at = Date.now(); antiga.lastId = 0;
        this.index.changed();
        this.log(`Folder "${baseOf(top)}" linked again to channel "${antiga.title}".`);
        return antiga;
      }
      const titulo = baseOf(top);
      const ref = await this.tg.criarCanal(titulo);
      const e = { path: top, title: titulo, ref, lastId: 0, at: Date.now() };
      this.mapa()[k] = e;
      this.index.changed();
      this.log(`Private channel "${titulo}" created for folder ${top}.`);
      return e;
    })().finally(() => this._criando.delete(k));
    this._criando.set(k, pr);
    return pr;
  }

  // ---------- ganchos da unidade (webdav) ----------
  aoCriarPasta(p) { const t = this.topo(p); if (t) { this.pendentes.add(t); this._agendar(); } }

  aoMover(from, to, copia) {
    const deTop = this.topo(from), paraTop = this.topo(to);
    const e = this.entrada(deTop);
    if (!copia && e && norm(from) === deTop) {
      if (paraTop && norm(to) === paraTop) { // pasta da raiz renomeada -> renomeia o canal
        delete this.mapa()[keyOf(deTop)];
        e.path = paraTop; e.title = baseOf(paraTop); e.at = Date.now();
        this.mapa()[keyOf(paraTop)] = e;
        this.index.changed();
        if (!e.off) this.tg.renomearCanal(e.ref, e.title).then(() => this.log(`Channel renamed to "${e.title}".`)).catch((x) => this.log('Could not rename the channel:', x.errorMessage || x.message));
        return;
      }
      // a pasta deixou de ser da raiz: o canal fica guardado (desligado)
      e.off = true; e.at = Date.now(); this.index.changed();
    }
    if (paraTop) { this.pendentes.add(paraTop); this._agendar(); }
  }

  /** Antes de apagar p. Retorna true se as mensagens NÃO devem ser apagadas (pasta-canal inteira). */
  antesDeApagar(p) {
    const top = this.topo(p);
    const e = this.entrada(top);
    if (!e || norm(p) !== top || e.off) return false;
    e.off = true; e.at = Date.now();
    this.index.changed();
    this.log(`Folder "${baseOf(top)}" removed from the drive. The channel "${e.title}" and the files stay on Telegram (you can bring it back in the Sync tab).`);
    return true;
  }

  _agendar() {
    clearTimeout(this._timer);
    this._timer = setTimeout(() => this.processarPendentes().catch((x) => this.log('Folders:', x.errorMessage || x.message)), 8000);
  }

  /** Cria canais das pastas novas e move para o canal certo os arquivos que mudaram de pasta. */
  async processarPendentes() {
    const lista = [...this.pendentes];
    this.pendentes.clear();
    for (const top of lista) {
      const node = this.index.get(top);
      if (!node || node.type !== 'dir') continue;
      const e = this.entrada(top);
      const ref = e && !e.off ? e.ref : (await this._criar(top)).ref;
      await this.realocar(top, ref);
    }
  }

  /** Arquivos da pasta que estão em outro canal são encaminhados para o canal da pasta (sem reenviar). */
  async realocar(top, ref) {
    const grupos = new Map(); // origem -> [{node, i}]
    const walk = (k) => {
      for (const ck of this.index.children.get(k) || []) {
        const n = this.index.nodes.get(ck);
        if (!n) continue;
        if (n.type === 'dir') { walk(ck); continue; }
        (n.parts || []).forEach((pt, i) => {
          if (pt.chat && pt.chat.type === 'channel' && String(pt.chat.id) === String(ref.id)) return;
          const og = pt.chat ? JSON.stringify(pt.chat) : 'tdc';
          if (!grupos.has(og)) grupos.set(og, []);
          grupos.get(og).push({ n, i });
        });
      }
    };
    walk(keyOf(top));
    let movidos = 0;
    for (const [og, itens] of grupos) {
      const de = og === 'tdc' ? null : JSON.parse(og);
      for (let a = 0; a < itens.length; a += 100) {
        const lote = itens.slice(a, a + 100);
        let novos;
        try { novos = await this.tg.encaminhar(de, lote.map((x) => x.n.parts[x.i].msgId), ref); }
        catch (x) { this.log('Could not move files into the folder channel:', x.errorMessage || x.message); continue; }
        const antigos = [];
        lote.forEach((x, j) => {
          if (!novos[j]) return;
          const velho = x.n.parts[x.i];
          antigos.push(velho);
          x.n.parts[x.i] = { ...velho, msgId: novos[j], chat: ref, dono: true };
          movidos++;
        });
        this.index.changed();
        await this.e.apagarOrfas(antigos);
      }
    }
    if (movidos) this.log(`${movidos} file(s) stored in the channel of folder ${top}.`);
  }

  // ---------- canais criados no celular ----------
  /** Procura canais privados seus: novos viram pasta; renomeados renomeiam a pasta; apagados somem da unidade. */
  async detectar() {
    const canais = await this.tg.meusCanais();
    const chats = this.index.meta.sync?.chats || {};
    const lixId = this.index.meta.lixeira?.ref?.id ? String(this.index.meta.lixeira.ref.id) : null;
    const vistos = new Set();
    for (const c of canais) {
      if (lixId && String(c.id) === lixId) continue; // recycle bin channel
      const ent = this.porCanal(c.id);
      const entExcluida = ent && estaExcluido(this.index, ent.path);
      if (!ent && estaExcluido(this.index, '/' + nomeSeguro(c.title, 'Channel'))) { vistos.add(String(c.id)); continue; }
      vistos.add(String(c.id));
      const e = ent;
      if (e) {
        if (e.off || entExcluida || c.title === e.title) continue;
        const novo = '/' + nomeSeguro(c.title, 'Channel');
        if (keyOf(novo) !== keyOf(e.path) && !this.index.get(novo) && this.index.get(e.path)) {
          this.index.move(e.path, novo);
          delete this.mapa()[keyOf(e.path)];
          this.mapa()[keyOf(novo)] = e;
          this.log(`Channel renamed on Telegram: folder ${e.path} is now ${novo}.`);
          e.path = novo;
        }
        e.title = c.title; e.at = Date.now();
        this.index.changed();
        continue;
      }
      if (chats['c' + c.id] && chats['c' + c.id].on) continue; // já vem pela aba Sincronizar (\Telegram)
      let p = '/' + nomeSeguro(c.title, 'Channel');
      const existente = this.index.get(p);
      if (existente && existente.type !== 'dir') continue;
      const ocupada = this.entrada(p);
      if (ocupada && !ocupada.off) { p = p + ' (channel)'; if (this.index.get(p) || this.entrada(p)) continue; }
      this.index.mkdirp(p, true);
      this.mapa()[keyOf(p)] = { path: this.index.get(p).path, title: c.title, ref: { type: 'channel', id: String(c.id), hash: String(c.hash) }, lastId: 0, at: Date.now() };
      this.index.changed();
      this.log(`Private channel "${c.title}" found: it became the folder ${p} in the drive.`);
    }
    // canais apagados no Telegram -> a entrada sai da lista de pastas (não há nada para trazer de volta).
    // Entradas já tiradas da unidade (off) também são checadas: senão uma pasta "fora da unidade"
    // cujo canal foi apagado ficaria na lista para sempre.
    for (const [chave, e] of Object.entries(this.mapa())) {
      if (vistos.has(String(e.ref.id))) continue;
      if (await this.tg.canalExiste(e.ref)) {
        // Reachable but not listed: keep it, but say so — this is what a "still in the list"
        // entry looks like when the channel is hidden from the dialog list.
        this.log(`Folder "${e.title}" is not in the channel list but the channel still answers; keeping it.`);
        continue;
      }
      this._removerCanalApagado(e);
      delete this.mapa()[chave];
      this.index.changed();
      this.log(`The channel "${e.title}" was deleted on Telegram: removed from the folder list.`);
    }
  }

  _marcarRemovida(ref) {
    const m = this.index.meta;
    if (!m.pastasRemovidas || typeof m.pastasRemovidas !== 'object') m.pastasRemovidas = {};
    m.pastasRemovidas[String(ref.id)] = Date.now();
  }

  /**
   * A folder channel was deleted on Telegram: removes only the files backed by that channel. Files
   * that live in the same folder but are stored in another channel (or the main channel) stay.
   */
  _removerCanalApagado(e) {
    this._marcarRemovida(e.ref);
    const alvo = keyOf(e.path);
    const apagar = [];
    for (const n of this.index.nodes.values()) {
      if (n.type !== 'file') continue;
      const k = keyOf(n.path);
      if (k !== alvo && !k.startsWith(alvo + '/')) continue;
      if ((n.parts || []).some((pt) => pt.chat && String(pt.chat.id) === String(e.ref.id))) apagar.push(n.path);
    }
    for (const p of apagar) { if (this.index.get(p)) this.index.remove(p); }
    this._podarVazias(e.path);
    if (apagar.length) this.log(`Channel "${e.title}" was deleted on Telegram: ${apagar.length} file(s) left ${e.path}.`);
  }

  _podarVazias(p) {
    const node = this.index.get(p);
    if (!node || node.type !== 'dir') return;
    for (const c of this.index.list(p)) if (c.type === 'dir') this._podarVazias(c.path);
    if (this.index.get(p) && this.index.list(p).length === 0) { try { this.index.remove(p); } catch { } }
  }

  /**
   * Repairs the damage done by older builds that imported split-upload captions like
   * "📁 /software/file.iso (part 1/4)" as folders ("file.iso (part 1" containing "4)").
   * Removes those bogus entries, clears the false tombstone and rewinds the channel scan so
   * the next import() rebuilds the parts as a single file with the original name.
   */
  repararPartes() {
    const RE_DIR = /^(.+) \((?:part|parte) \d+$/i; // "file.iso (part 1"
    const RE_FIL = /^\d+\)$/;                       // "4)" — the tail of "(part 1/4)"
    let mexidos = 0;
    for (const e of Object.values(this.mapa())) {
      if (!e || e.off || !e.ref) continue;
      const suspeitos = [];
      const walk = (k) => {
        for (const ck of this.index.children.get(k) || []) {
          const n = this.index.nodes.get(ck);
          if (!n || n.type !== 'dir') continue;
          const m = RE_DIR.exec(baseOf(n.path));
          if (m && this.index.list(n.path).some((f) => f.type === 'file' && RE_FIL.test(baseOf(f.path)))) {
            suspeitos.push({ dir: n, origBase: m[1] });
            continue;
          }
          walk(ck);
        }
      };
      const top = this.topo(e.path);
      if (top) walk(keyOf(top));
      if (!suspeitos.length) continue;
      let menorMsg = Infinity;
      for (const s of suspeitos) {
        const orig = parentOf(s.dir.path) + '/' + s.origBase;
        delete this.index.meta.tombstones?.[keyOf(orig)];
        for (const f of this.index.list(s.dir.path)) {
          if (f.type !== 'file' || !RE_FIL.test(baseOf(f.path))) continue;
          for (const pt of f.parts || []) if (pt.msgId) menorMsg = Math.min(menorMsg, pt.msgId);
        }
        try { this.index.remove(s.dir.path); mexidos++; } catch { }
      }
      if (!Object.keys(this.index.meta.tombstones || {}).length) delete this.index.meta.tombstones;
      if (menorMsg !== Infinity) {
        const alvo = Math.max(0, menorMsg - 1);
        if ((e.lastId || 0) > alvo) e.lastId = alvo;
      }
      this.index.changed();
    }
    if (mexidos) this.log(`Repaired ${mexidos} broken multi-part entr${mexidos === 1 ? 'y' : 'ies'} — rebuilding them as single files.`);
    return mexidos;
  }

  /** Traz para as pastas o que foi enviado direto nos canais (pelo celular, por exemplo). */
  async importar({ recomecar } = {}) {
    const conhecidas = new Set();
    for (const n of this.index.nodes.values()) if (n.type === 'file') for (const pt of n.parts || []) conhecidas.add(tag(pt));
    let total = 0;
    for (const e of Object.values(this.mapa())) {
      if (e.off || estaExcluido(this.index, e.path)) continue;
      if (!this.index.get(e.path)) this.index.mkdirp(e.path, true);
      const ck = 'c' + e.ref.id;
      let maior = e.lastId || 0, novos = 0, menorAdiado = Infinity;
      const partes = new Map(); // original path -> [{ indice, totalPartes, msg, info, mtime }]
      for await (const { msg, info } of this.tg.varrerCanal(e.ref, recomecar ? 0 : (e.lastId || 0))) {
        maior = Math.max(maior, msg.id);
        if (!info || conhecidas.has(ck + ':' + msg.id)) continue;
        const legenda = String(msg.message || '');
        let destino = `${e.path}/${nomeSeguro(info.name, 'file_' + msg.id)}`;
        if (legenda.startsWith('🔒 ')) continue; // arquivo cifrado enviado pela unidade: só o índice sabe o nome
        if (legenda.startsWith('📁 ')) {
          const mp = legenda.match(RE_LEGENDA_PARTE);
          if (mp) {
            // Split upload made by the drive (Telegram caps a message at 2 GB): collect every part
            // and rebuild the single file at its original path, keeping the original name.
            const orig = norm(mp[1].trim());
            const rel = orig.split('/').slice(2).join('/');
            if (!rel) continue;
            const dest = `${e.path}/${rel.split('/').map((s) => nomeSeguro(s)).join('/')}`;
            if (!partes.has(dest)) partes.set(dest, []);
            partes.get(dest).push({ indice: Number(mp[2]), totalPartes: Number(mp[3] || 0), msg, info, mtime: (msg.date || 0) * 1000 || Date.now() });
            continue;
          }
          // enviado pela unidade (talvez em outro PC): espera o índice de lá; depois recupera no caminho original
          if (Date.now() - msg.date * 1000 < ESPERA_LEGENDA) { menorAdiado = Math.min(menorAdiado, msg.id); continue; }
          const orig = norm(legenda.slice(2).trim());
          const rel = orig.split('/').slice(2).join('/');
          if (rel) destino = `${e.path}/${rel.split('/').map((s) => nomeSeguro(s)).join('/')}`;
        }
        const dir = parentOf(destino);
        const dn = this.index.get(dir);
        if (dn && dn.type !== 'dir') continue;
        this.index.mkdirp(dir, true);
        let p = destino;
        if (this.index.get(p)) { const ext = path.posix.extname(p); const b = p.slice(0, p.length - ext.length); for (let i = 2; this.index.get(p); i++) p = `${b} (${i})${ext}`; }
        const mtime = (msg.date || 0) * 1000 || Date.now();
        const tombAt = this.index.meta.tombstones?.[keyOf(p)] || 0;
        if (tombAt >= mtime) { conhecidas.add(ck + ':' + msg.id); continue; }
        const parte = { msgId: msg.id, size: info.size, chat: e.ref, dono: true };
        if (info.thumb) parte.thumb = info.thumb;
        this.index.putFile(p, { size: info.size, parts: [parte], mtime });
        conhecidas.add(ck + ':' + msg.id);
        novos++; total++;
      }
      for (const [dest, lista] of partes) {
        const totalPartes = Math.max(0, ...lista.map((x) => x.totalPartes));
        const porIndice = new Map();
        for (const x of lista) { const cur = porIndice.get(x.indice); if (!cur || x.mtime >= cur.mtime) porIndice.set(x.indice, x); }
        const indices = [...porIndice.keys()].sort((a, b) => a - b);
        const completo = totalPartes > 1 && indices.length === totalPartes && indices[0] === 1 && indices[indices.length - 1] === totalPartes;
        if (!completo) {
          // upload still running elsewhere: retry later, but don't wait forever on a failed upload
          const maisAntigo = Math.min(...lista.map((x) => x.mtime));
          if (Date.now() - maisAntigo < ESPERA_PARTES) menorAdiado = Math.min(menorAdiado, ...lista.map((x) => x.msg.id));
          continue;
        }
        const ts = indices.map((i) => porIndice.get(i));
        const mtime = Math.max(...ts.map((x) => x.mtime));
        const tombAt = this.index.meta.tombstones?.[keyOf(dest)] || 0;
        if (tombAt >= mtime) { ts.forEach((x) => conhecidas.add(ck + ':' + x.msg.id)); continue; }
        if (this.index.get(dest)) { ts.forEach((x) => conhecidas.add(ck + ':' + x.msg.id)); continue; }
        const dir = parentOf(dest);
        const dn = this.index.get(dir);
        if (dn && dn.type !== 'dir') continue;
        this.index.mkdirp(dir, true);
        const parts = ts.map((x) => {
          const pt = { msgId: x.msg.id, size: x.info.size, chat: e.ref, dono: true };
          if (x.info.thumb) pt.thumb = x.info.thumb;
          return pt;
        });
        const size = parts.reduce((a, x) => a + (x.size || 0), 0);
        this.index.putFile(dest, { size, parts, mtime });
        ts.forEach((x) => conhecidas.add(ck + ':' + x.msg.id));
        novos++; total++;
      }
      if (menorAdiado !== Infinity) maior = Math.max(e.lastId || 0, Math.min(maior, menorAdiado - 1));
      if (maior !== e.lastId) { e.lastId = maior; this.index.changed(); }
      if (novos) this.log(`Channel "${e.title}": ${novos} new file(s) in folder ${e.path}.`);
    }
    return total;
  }

  /** Arquivos apagados direto no canal (pelo celular) somem da pasta. */
  async verificarApagados() {
    for (const e of Object.values(this.mapa())) {
      if (e.off || estaExcluido(this.index, e.path)) continue;
      const itens = [];
      const walk = (k) => {
        for (const ck of this.index.children.get(k) || []) {
          const n = this.index.nodes.get(ck);
          if (!n) continue;
          if (n.type === 'dir') walk(ck);
          else for (const pt of n.parts || []) if (pt.chat && String(pt.chat.id) === String(e.ref.id)) itens.push({ n, id: pt.msgId });
        }
      };
      walk(keyOf(e.path));
      const sumiram = new Set();
      // Check several Telegram batches at once: a folder with thousands of files took minutes
      // when the batches ran one by one, keeping the sync busy almost nonstop.
      const lotes = [];
      for (let a = 0; a < itens.length; a += 100) lotes.push(itens.slice(a, a + 100));
      const resultados = new Array(lotes.length);
      let prox = 0;
      const worker = async () => {
        while (prox < lotes.length) {
          const i = prox++;
          resultados[i] = await this.tg.mensagensExistem(e.ref, lotes[i].map((x) => x.id));
        }
      };
      await Promise.all(Array.from({ length: Math.min(4, lotes.length) }, worker));
      for (let li = 0; li < lotes.length; li++) {
        const lote = lotes[li], existe = resultados[li] || [];
        lote.forEach((x, j) => { if (!existe[j]) sumiram.add(x.n.path); });
      }
      for (const p of sumiram) {
        if (!this.index.get(p)) continue;
        // Only the index entry goes away. Messages stored in other channels are never deleted
        // here: they may be the only copy of the file and a deep scan can bring the file back.
        this.index.remove(p);
      }
      if (sumiram.size) this.log(`Channel "${e.title}": ${sumiram.size} file(s) deleted on Telegram left the folder.`);
    }
  }

  /** Traz de volta uma pasta que foi tirada da unidade. */
  /**
   * Drops the entry from the folder list without touching Telegram. Used when the channel is
   * gone (or unreachable) and the entry would otherwise sit in the list forever.
   */
  esquecer(chave) {
    const m = this.mapa();
    const e = m[chave];
    if (!e) throw new Error('Folder not found.');
    this._marcarRemovida(e.ref);
    if (this.index.get(e.path)) this.index.remove(e.path);
    delete m[chave];
    this.index.changed();
    this.log(`Folder "${e.title}" removed from the folder list by hand.`);
    return { path: e.path, title: e.title };
  }

  reativar(chave) {
    const e = this.mapa()[chave];
    if (!e) throw new Error('Folder not found.');
    if (e.apagado) throw new Error('That channel was deleted on Telegram.');
    let p = e.path;
    if (this.index.get(p) && this.entrada(p) !== e) throw new Error(`Another folder ${p} already exists. Rename it first.`);
    e.off = false; e.lastId = 0; e.at = Date.now();
    this.index.clearTombstonesPrefix(p);
    this.index.mkdirp(p, true);
    this.index.changed();
    return e;
  }

  lista() {
    return Object.entries(this.mapa()).map(([k, e]) => {
      let arquivos = 0;
      if (!e.off) for (const n of this.index.nodes.values()) if (n.type === 'file' && keyOf(n.path).startsWith(k + '/')) arquivos++;
      return { chave: k, path: e.path, title: e.title, off: !!e.off, apagado: !!e.apagado, excluida: estaExcluido(this.index, e.path), arquivos };
    }).sort((a, b) => a.path.localeCompare(b.path, 'pt-BR'));
  }
}

module.exports = { Pastas, tag };
