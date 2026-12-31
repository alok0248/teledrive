// Grava a chave do app (my.telegram.org) que vai embutida no .exe.
// Uso: node build/definir-chave.js 1234567 0123456789abcdef0123456789abcdef
const { gravarChaveEmbutida, lerChaveEmbutida } = require('../src/chave-api');
const [apiId, apiHash] = process.argv.slice(2);
if (!/^\d{3,12}$/.test(apiId || '') || !/^[a-f0-9]{32}$/i.test(apiHash || '')) {
  console.error('Uso: node build/definir-chave.js <api_id> <api_hash>');
  process.exit(1);
}
console.log('Gravado em', gravarChaveEmbutida(apiId, apiHash));
console.log('Conferência: api_id =', lerChaveEmbutida().apiId);
