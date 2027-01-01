// Static wiring check: every element id the renderer touches must exist in index.html,
// and the engine must expose the app-key helpers used by the IPC handlers.
const fs = require('fs');
const path = require('path');

const root = path.join(__dirname, '..');
const html = fs.readFileSync(path.join(root, 'renderer', 'index.html'), 'utf8');
const js = fs.readFileSync(path.join(root, 'renderer', 'app.js'), 'utf8');
const engine = fs.readFileSync(path.join(root, 'src', 'engine.js'), 'utf8');
const main = fs.readFileSync(path.join(root, 'main.js'), 'utf8');
const preload = fs.readFileSync(path.join(root, 'preload.js'), 'utf8');
const stub = fs.readFileSync(path.join(root, 'build', 'stub-preload.js'), 'utf8');

const htmlIds = new Set([...html.matchAll(/\sid="([^"]+)"/g)].map((m) => m[1]));
const used = new Set([...js.matchAll(/\$\('([^']+)'\)/g)].map((m) => m[1]));
const missing = [...used].filter((id) => !htmlIds.has(id));

console.log('ids in html        :', htmlIds.size);
console.log('ids used by app.js :', used.size);
console.log('missing in html    :', missing.length ? missing.join(', ') : '(none)');

const checks = {
  'engine.apiKeySource': /apiKeySource\(\)\s*\{/.test(engine),
  'engine.setApiKey': /async setApiKey\(/.test(engine),
  'engine.clearApiKey': /async clearApiKey\(/.test(engine),
  'state exposes apiKey': /apiKey:\s*this\.apiKeySource\(\)/.test(engine),
  'ipc salvarChaveApi': /ipcMain\.handle\('salvarChaveApi'/.test(main),
  'ipc limparChaveApi': /ipcMain\.handle\('limparChaveApi'/.test(main),
  'preload exposes key fns': /salvarChaveApi:/.test(preload) && /limparChaveApi:/.test(preload),
  'ipc listarSetup': /ipcMain\.handle\('listarSetup'/.test(main),
  'ipc concluirSetup': /ipcMain\.handle\('concluirSetup'/.test(main),
  'preload exposes setup fns': ['listarSetup:', 'concluirSetup:'].every((k) => preload.includes(k)),
  'stub-preload knows setup fns': ['listarSetup', 'concluirSetup'].every((k) => stub.includes(k)),
  'ipc verificarAtualizacao': /ipcMain\.handle\('verificarAtualizacao'/.test(main),
  'preload exposes update fns': ['verificarAtualizacao:', 'ignorarAtualizacao:', 'abrirAtualizacao:']
    .every((k) => preload.includes(k)),
  'stub-preload knows update fns': ['verificarAtualizacao', 'ignorarAtualizacao', 'abrirAtualizacao']
    .every((k) => stub.includes(k)),
  // the update banner may only ever open this project's own release page
  'update link restricted': /url\.startsWith\(`https:\/\/github\.com\/\$\{atualizacao\.REPO\}\/releases\//.test(main),
  'no youtube link': !/youtube|YT_URL|abrirLink/i.test(main + js + html),
  'footer credit': /By <b>headhuntrr<\/b> · Based on dimzfrantic → Xerife TeleDisco/.test(html),
};
let bad = 0;
for (const [k, v] of Object.entries(checks)) { console.log((v ? 'ok   ' : 'FAIL ') + k); if (!v) bad++; }
process.exit(missing.length || bad ? 1 : 0);
