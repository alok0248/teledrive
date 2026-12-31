// Inspects a packaged app.asar: confirms the English build and whether an app key is bundled.
//
//   node build/verify-asar.js            personal build  (dist\win-unpacked, key expected)
//   node build/verify-asar.js --public   public build    (dist-public\win-unpacked, no key)
const path = require('path');
const asar = require('@electron/asar');

const pub = process.argv.includes('--public');
const dir = pub ? 'dist-public' : 'dist';
const asarPath = path.join(__dirname, '..', dir, 'win-unpacked', 'resources', 'app.asar');
const files = asar.listPackage(asarPath);
const get = (p) => asar.extractFile(asarPath, p.replace(/^\//, '')).toString('utf8');

const hasKey = files.some((f) => /chave-api\.dat$/.test(f));
const html = get('/renderer/index.html');
const app = get('/renderer/app.js');
const sync = get('/src/sync.js');
const webdav = get('/src/webdav.js');
const mount = get('/src/mount.js');
const pastas = get('/src/pastas.js');
console.log('upload self-heal :', webdav.includes('Created missing folder for upload'));
console.log('rclone temp-dir  :', mount.includes('--temp-dir='));
console.log('folder list fix  :', pastas.includes('removed from the folder list'));
console.log('remove from list :', pastas.includes('esquecer(') && get('/main.js').includes('esquecerPasta'));
const appjs = get('/renderer/app.js'), htmlTela = get('/renderer/index.html');
console.log('first-run key UI :', appjs.includes('modo-chave') && htmlTela.includes('Change app key'));
console.log('key check wired  :', get('/main.js').includes('validarChaveApi') && appjs.includes('validarChaveApi'));
const pkg = JSON.parse(get('/package.json'));

console.log('build            :', pub ? 'public' : 'personal');
console.log('asar             :', asarPath);
console.log('files in asar    :', files.length);
console.log('app key bundled  :', hasKey, pub ? '(must be false)' : '(must be true)');
console.log('html lang        :', (html.match(/<html lang="([^"]+)"/) || [])[1]);
console.log('english heading  :', html.includes('Sign in to'));
console.log('key form present :', html.includes('id="btSalvarChave"'));
console.log('login key form   :', html.includes('id="btSalvarChaveLogin"'));
console.log('app.js locales   :', [...new Set(app.match(/toLocaleString\('([\w-]+)'/g) || [])].join(' '));
console.log('categories       :', (sync.match(/\['(Photos|Videos|Music|Documents|Programs|Archives)'/g) || []).join(' '));
console.log('name / version   :', pkg.name, pkg.version);
console.log('variant marker   :', pkg.variant || '(none)');

const ok = hasKey === !pub && (html.match(/<html lang="([^"]+)"/) || [])[1] === 'en'
  && html.includes('Sign in to') && html.includes('id="btSalvarChave"') && !/pt-BR/.test(app);
console.log('');
console.log(ok ? 'RESULT: OK' : 'RESULT: FAILED');
process.exit(ok ? 0 : 1);
