// Removes what builds leave behind: electron-builder/NSIS staging folders in %TEMP%
// and, with --all, the unpacked app folder in dist\.
//
//   npm run clean            temp staging only (safe, keeps the packaged artifacts)
//   npm run clean -- --all   also removes dist\win-unpacked and dist-public\win-unpacked
//
// Locked entries are skipped and reported instead of failing: a running portable copy
// keeps its extracted folder open.
const fs = require('fs');
const os = require('os');
const path = require('path');

const tmp = process.env.TEMP || os.tmpdir();
const root = path.join(__dirname, '..');
const all = process.argv.includes('--all');

// electron-builder leaves `t-XXXXXX` staging dirs; NSIS leaves `ns*.tmp` dirs;
// rclone leaves `rclone-spool*` dirs holding upload buffers (can be gigabytes).
const PADROES = [/^ns[a-zA-Z0-9]{1,10}\.tmp$/, /^t-[a-zA-Z0-9]{6}$/, /^rclone-spool\d+$/];

function tamanho(p) {
  let total = 0;
  let st;
  try { st = fs.lstatSync(p); } catch { return 0; }
  if (!st.isDirectory()) return st.size;
  let itens = [];
  try { itens = fs.readdirSync(p); } catch { return 0; }
  for (const nome of itens) total += tamanho(path.join(p, nome));
  return total;
}

const mb = (b) => (b / 1048576).toFixed(1) + ' MB';

let liberado = 0;
const travados = [];
const alvos = [];

let nomes = [];
try { nomes = fs.readdirSync(tmp); } catch (e) {
  console.log('cannot read', tmp, '-', e.message);
  process.exit(1);
}
for (const nome of nomes) {
  if (!PADROES.some((re) => re.test(nome))) continue;
  const p = path.join(tmp, nome);
  try { if (!fs.lstatSync(p).isDirectory()) continue; } catch { continue; }
  alvos.push(p);
}

// A portable build self-extracts into %TEMP%\<random> and only removes that folder on a clean
// exit; a killed run leaves ~450 MB behind. Identify ours by the vendor bundle it ships
// (winfsp.msi) rather than guessing at the random name.
for (const nome of nomes) {
  if (!/^[A-Za-z0-9]{20,40}$/.test(nome)) continue;
  const p = path.join(tmp, nome);
  if (alvos.includes(p)) continue;
  try { if (!fs.lstatSync(p).isDirectory()) continue; } catch { continue; }
  if (!fs.existsSync(path.join(p, 'resources', 'vendor', 'winfsp.msi'))) continue;
  alvos.push(p);
}

if (all) {
  for (const sub of ['dist', 'dist-public']) {
    const unpacked = path.join(root, sub, 'win-unpacked');
    if (fs.existsSync(unpacked)) alvos.push(unpacked);
  }
}

for (const p of alvos) {
  const bytes = tamanho(p);
  try {
    fs.rmSync(p, { recursive: true, force: true });
    liberado += bytes;
    console.log('removed', p, '-', mb(bytes));
  } catch (e) {
    travados.push([p, e.code || e.message]);
  }
}

if (!alvos.length) console.log('nothing to clean in', tmp);
if (travados.length) {
  console.log('');
  console.log('skipped (in use):');
  for (const [p, motivo] of travados) console.log(' ', p, '-', motivo);
  console.log('close the running app (including a portable copy in the tray) and run again');
}

console.log('');
console.log('freed:', mb(liberado));
