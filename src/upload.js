'use strict';
// Shared upload path: every place that sends bytes to Telegram (the mounted drive, the in-app
// transfer queue, the Backup tab) goes through here, so part splitting (1.9 GB), captions,
// encryption and folder-channel routing behave the same everywhere.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { norm } = require('./index-store');

const PART_SIZE = 1900 * 1024 * 1024; // below Telegram's 2 GB per-message limit

/** Name of the Telegram document for one part. Encrypted files get a random name. */
function nomeParte(base, i, totalParts, encrypted) {
  if (encrypted) return `${crypto.randomBytes(8).toString('hex')}.tdc`;
  const multi = totalParts === null ? i > 0 : totalParts > 1;
  return multi ? `${base}.parte${String(i + 1).padStart(3, '0')}` : base;
}

/** Caption the app uses to find the file again (folder channels and sync parse it). */
function legendaParte(remotePath, i, totalParts, encrypted) {
  if (encrypted) return '\u{1F512} TeleDrive (encrypted file)';
  const multi = totalParts === null ? i > 0 : totalParts > 1;
  const suffix = multi ? ` (part ${i + 1}${totalParts ? '/' + totalParts : ''})` : '';
  return `\u{1F4C1} ${remotePath}${suffix}`;
}

/** Index entry for one sent part. Parts stored in a folder channel carry the channel ref. */
function parteDoIndice(r, ref) {
  const x = ref ? { msgId: r.msgId, size: r.size, chat: ref, dono: true } : { msgId: r.msgId, size: r.size };
  if (r.cx) x.cx = r.cx;
  return x;
}

/**
 * Streams bytes from `source` (async iterable of Buffers) into Telegram as one or more messages.
 * Handles part splitting, encryption, channel routing (ref), captions, progress and rollback.
 *
 * @param {object} o
 * @param {object} o.storage   TelegramStorage
 * @param {string} o.remotePath drive path, e.g. /Movies/a.mkv
 * @param {number|null} o.total byte count when known, null when unknown (chunked)
 * @param {AsyncIterable<Buffer>} o.source byte stream
 * @param {object} [o.ref]     folder channel ref (null = main channel)
 * @param {Buffer|null} [o.chave] encryption key when encryption is on
 * @param {number} [o.partSize] override for tests
 * @param {(done:number)=>void} [o.onProgress] bytes sent so far
 * @param {()=>Promise<void>} [o.wait] called before every write (pause/stop support)
 * @param {(part:object)=>void} [o.onPart] called after each part is confirmed by Telegram
 * @returns {Promise<{parts: object[], size: number}>}
 */
async function enviarFluxo({ storage, remotePath, total, source, ref, chave, partSize, onProgress, wait, onPart }) {
  const p = norm(remotePath);
  const name = path.posix.basename(p);
  const ps = partSize || PART_SIZE;
  const conhecido = total !== null && total !== undefined;
  const nPartes = conhecido ? Math.max(1, Math.ceil(total / ps)) : null;
  const parts = [];
  let envio = null, noEnvio = 0, enviadoAntes = 0;

  const abrir = () => {
    const i = parts.length;
    const tam = conhecido ? Math.min(ps, total - i * ps) : null;
    envio = storage.novoEnvio({
      nome: nomeParte(name, i, nPartes, chave),
      tamanho: tam,
      ref,
      cifrar: chave,
      onProgress: (n) => { if (onProgress) onProgress(enviadoAntes + n); },
    });
    noEnvio = 0;
  };
  const fechar = async () => {
    const i = parts.length;
    const r = await envio.concluir(legendaParte(p, i, nPartes, chave));
    enviadoAntes += r.size;
    const x = parteDoIndice(r, ref);
    parts.push(x);
    envio = null;
    noEnvio = 0;
    if (onPart) onPart(x);
  };

  try {
    for await (let chunk of source) {
      chunk = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      while (chunk.length) {
        if (!envio) abrir();
        if (wait) await wait();
        const take = Math.min(chunk.length, ps - noEnvio);
        await envio.escrever(chunk.subarray(0, take));
        noEnvio += take;
        chunk = chunk.subarray(take);
        if (noEnvio >= ps) await fechar();
      }
    }
    if (envio && noEnvio > 0) await fechar();
  } catch (e) {
    if (envio) { try { envio.cancelar(); } catch { /* ignore */ } }
    // undo the parts Telegram already accepted
    if (parts.length) { try { await storage.deleteMessages(parts.map((x) => x.msgId), ref); } catch { /* ignore */ } }
    throw e;
  }

  const size = parts.reduce((a, x) => a + x.size, 0);
  if (conhecido && size !== total) throw new Error(`Incomplete upload (${size} of ${total} bytes)`);
  return { parts, size };
}

/** Async read stream for a local file (512 KB chunks, like the rest of the upload path). */
function fonteArquivo(localPath) {
  return fs.createReadStream(localPath, { highWaterMark: 512 * 1024 });
}

/**
 * Uploads a local file and records it in the drive index. No synchronous filesystem calls, so the
 * main process stays responsive during big uploads.
 * @returns {Promise<{path:string, size:number, parts:object[]}>}
 */
async function enviarArquivo({ storage, index, remotePath, localPath, ref, chave, partSize, onProgress, wait, log }) {
  const p = norm(remotePath);
  if (p === '/') throw new Error('The upload path must be a file below the root.');
  const st = await fs.promises.stat(localPath);
  if (!st.isFile()) throw new Error('Not a file: ' + localPath);
  if (!st.size) throw new Error('Refusing to upload an empty file (Telegram cannot store one).');
  let res;
  try {
    res = await enviarFluxo({
      storage, remotePath: p, total: st.size, source: fonteArquivo(localPath),
      ref, chave, partSize, onProgress, wait,
    });
  } catch (e) {
    if (log) log('Upload failed:', p, e.message);
    throw e;
  }
  index.mkdirp(path.posix.dirname(p), true);
  index.putFile(p, { size: res.size, parts: res.parts, mtime: Date.now() });
  index.saveNow();
  index.changed();
  return { path: p, size: res.size, parts: res.parts };
}

module.exports = { PART_SIZE, nomeParte, legendaParte, parteDoIndice, enviarFluxo, enviarArquivo, fonteArquivo };
