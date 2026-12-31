'use strict';
// Criptografia opcional dos arquivos (Opções > Criptografia).
// - Cada arquivo é cifrado com AES-256-CTR antes de sair do PC (o Telegram só recebe bytes embaralhados).
//   CTR permite ler qualquer trecho do arquivo (vídeo pulando, miniaturas) sem baixar tudo.
// - A chave-mestra é aleatória. No índice (salvo no canal) vai só ela "embrulhada" com a senha da pessoa
//   (scrypt + AES-256-GCM): sem a senha ninguém abre. Trocar a senha só reembrulha a chave.
// - Neste PC a chave-mestra fica guardada cifrada pelo Windows (DPAPI), para não pedir a senha toda vez.
const crypto = require('crypto');

const SCRYPT = { N: 1 << 15, r: 8, p: 1, maxmem: 64 * 1024 * 1024 };

function derivar(senha, sal) {
  return crypto.scryptSync(String(senha).normalize('NFC'), sal, 32, SCRYPT);
}

/** Impressão digital curta da chave (não revela a chave): saber se a chave guardada é a da conta. */
const idChave = (k) => crypto.createHash('sha256').update(Buffer.concat([Buffer.from('teledisco-id'), k])).digest('hex').slice(0, 16);

/** Cria a chave-mestra e o pacote que vai no índice. */
function criarCofre(senha) {
  const chave = crypto.randomBytes(32);
  return { chave, cofre: embrulhar(chave, senha) };
}

function embrulhar(chave, senha) {
  if (!senha || String(senha).length < 6) throw new Error('The password must be at least 6 characters.');
  const sal = crypto.randomBytes(16), iv = crypto.randomBytes(12);
  const c = crypto.createCipheriv('aes-256-gcm', derivar(senha, sal), iv);
  const emb = Buffer.concat([c.update(chave), c.final()]);
  return { v: 1, id: idChave(chave), sal: sal.toString('base64'), iv: iv.toString('base64'), chave: emb.toString('base64'), tag: c.getAuthTag().toString('base64'), at: Date.now() };
}

/** Abre o cofre com a senha. Senha errada = erro. */
function abrirCofre(cofre, senha) {
  try {
    const d = crypto.createDecipheriv('aes-256-gcm', derivar(senha, Buffer.from(cofre.sal, 'base64')), Buffer.from(cofre.iv, 'base64'));
    d.setAuthTag(Buffer.from(cofre.tag, 'base64'));
    return Buffer.concat([d.update(Buffer.from(cofre.chave, 'base64')), d.final()]);
  } catch { throw Object.assign(new Error('Wrong encryption password.'), { code: 'SENHA' }); }
}

/** Contador do CTR no byte 'offset' (múltiplo de 16 ou não). */
function contador(iv, offset) {
  const n = (BigInt('0x' + iv.toString('hex')) + BigInt(Math.floor(offset / 16))) % (1n << 128n);
  return Buffer.from(n.toString(16).padStart(32, '0'), 'hex');
}

/** Cifra/decifra (é a mesma operação no CTR) um trecho que começa no byte 'offset' do arquivo. */
function aplicarCTR(chave, ivB64, offset, buf) {
  const iv = Buffer.from(ivB64, 'base64');
  const d = crypto.createDecipheriv('aes-256-ctr', chave, contador(iv, offset));
  const pular = offset % 16;
  if (pular) d.update(Buffer.alloc(pular));
  return d.update(buf);
}

/** Cifrador em fluxo para um envio novo. */
function novoCifrador(chave) {
  const iv = crypto.randomBytes(16);
  const c = crypto.createCipheriv('aes-256-ctr', chave, iv);
  return { iv: iv.toString('base64'), cifrar: (b) => c.update(b) };
}

module.exports = { idChave, criarCofre, embrulhar, abrirCofre, aplicarCTR, novoCifrador };
