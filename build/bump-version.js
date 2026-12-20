'use strict';
// Bumps the patch version by +1 and keeps the display strings in sync.
// Run before every build (build-teledrive.bat calls it).
const fs = require('fs');
const path = require('path');

const root = path.join(__dirname, '..');
const pkgPath = path.join(root, 'package.json');
const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));
const m = String(pkg.version || '').match(/^(\d+)\.(\d+)\.(\d+)/);
if (!m) { console.error('Invalid version in package.json:', pkg.version); process.exit(1); }
const patch = Number(m[3]) + 1;
const next = `${m[1]}.${m[2]}.${patch}`;
const disp = `${m[1]}.${m[2]}.${String(patch).padStart(3, '0')}`; // 0.0.8 -> 0.0.008

pkg.version = next;
fs.writeFileSync(pkgPath, JSON.stringify(pkg, null, 2) + '\n');

try {
  const lockPath = path.join(root, 'package-lock.json');
  const lock = JSON.parse(fs.readFileSync(lockPath, 'utf8'));
  lock.version = next;
  if (lock.packages && lock.packages['']) lock.packages[''].version = next;
  fs.writeFileSync(lockPath, JSON.stringify(lock, null, 2) + '\n');
} catch (e) { console.error('package-lock update skipped:', e.message); }

const edit = (file, fn) => {
  const p = path.join(root, file);
  try {
    const s = fs.readFileSync(p, 'utf8');
    const o = fn(s);
    if (o !== s) fs.writeFileSync(p, o);
  } catch (e) { console.error(`skip ${file}:`, e.message); }
};
edit('renderer/index.html', (s) => s.replace(/(id="versaoApp">v)\d+\.\d+\.\d+(<)/, `$1${disp}$2`));
edit('src/telegram.js', (s) => s.replace(/(appVersion:\s*')\d+\.\d+\.\d+(')/g, `$1${disp}$2`));
edit('README.md', (s) => s.replace(/version-\d+\.\d+\.\d+%20beta/g, `version-${disp}%20beta`).replace(/Version \d+\.\d+\.\d+ beta/g, `Version ${disp} beta`));
edit('build/wait-unlock.js', (s) => s.replace(/TeleDrive-(?:Public-)?\d+\.\d+\.\d+-(setup|portable)\.exe/g, `TeleDrive-Public-${next}-$1.exe`));

console.log(`version -> ${next} (display v${disp})`);