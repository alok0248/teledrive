'use strict';
// Chave do app no Telegram (api_id/api_hash de my.telegram.org), embutida no build.
// Assim o usuário final só faz login (QR Code ou telefone), igual ao TeleDrive.
// Para definir/trocar: node build/definir-chave.js <api_id> <api_hash>
const fs = require('fs');
const path = require('path');

const ARQ = path.join(__dirname, 'chave-api.dat');
const K = Buffer.from('XerifeTech-TeleDisco');
const xor = (b) => Buffer.from(b.map((x, i) => x ^ K[i % K.length]));

function lerChaveEmbutida() {
  if (process.env.TELEDISCO_API_ID && process.env.TELEDISCO_API_HASH) {
    return { apiId: String(process.env.TELEDISCO_API_ID), apiHash: String(process.env.TELEDISCO_API_HASH) };
  }
  try {
    const j = JSON.parse(xor(Buffer.from(fs.readFileSync(ARQ, 'utf8').trim(), 'base64')).toString('utf8'));
    if (/^\d+$/.test(String(j.apiId)) && /^[a-f0-9]{32}$/i.test(j.apiHash)) return { apiId: String(j.apiId), apiHash: j.apiHash };
  } catch {}
  return null;
}

function gravarChaveEmbutida(apiId, apiHash, destino) {
  fs.writeFileSync(destino || ARQ, xor(Buffer.from(JSON.stringify({ apiId: String(apiId), apiHash: String(apiHash) }))).toString('base64'));
  return destino || ARQ;
}

module.exports = { lerChaveEmbutida, gravarChaveEmbutida };
