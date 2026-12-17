// Removes old installers, unpacked folders, and update metadata from dist\ and dist-public\
// so only the current .exe installers (and any runtime data) stay.
// Runs before and after every build.
const fs = require('fs');
const path = require('path');
const { version } = require('../package.json');
const RAIZ = path.join(__dirname, '..');
const RE = /^TeleDrive-(?:Public-)?(\d+\.\d+\.\d+)-/;
const LIXO = new Set(['win-unpacked', 'builder-debug.yml', 'latest.yml']);

for (const sub of ['dist', 'dist-public']) {
  const dir = path.join(RAIZ, sub);
  if (!fs.existsSync(dir)) continue;
  for (const f of fs.readdirSync(dir)) {
    const isJunk = LIXO.has(f) || f.endsWith('.blockmap');
    const m = RE.exec(f);
    const isOldInstaller = m && m[1] !== version;
    if (!isJunk && !isOldInstaller) continue;
    try {
      fs.rmSync(path.join(dir, f), { recursive: true, force: true });
      console.log('removed:', sub + '/' + f);
    } catch (e) {
      console.log('in use (close the app and run again):', sub + '/' + f);
    }
  }
}
