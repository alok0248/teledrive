'use strict';
// Keeps only the current version's installer/portable in dist-public and removes build metadata.
// Run after every build (build-teledrive.bat calls it).
const fs = require('fs');
const path = require('path');

const root = path.join(__dirname, '..');
const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8'));
const ver = pkg.version;
const dir = path.join(root, 'dist-public');
if (!fs.existsSync(dir)) { console.log('dist-public not found, nothing to prune.'); process.exit(0); }

let removed = 0;
for (const f of fs.readdirSync(dir)) {
  const m = /^TeleDrive-(?:Public-)?(\d+\.\d+\.\d+)-(setup|portable)\.exe(\.blockmap)?$/.exec(f);
  const metadata = f === 'latest.yml' || f === 'builder-debug.yml';
  if ((m && m[1] !== ver) || metadata) {
    try { fs.rmSync(path.join(dir, f), { force: true }); removed++; } catch { }
  }
}
console.log(`pruned ${removed} old file(s); kept TeleDrive-${ver}-*`);