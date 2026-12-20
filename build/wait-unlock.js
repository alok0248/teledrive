// Waits until the build outputs are no longer locked, then exits 0.
// electron-builder does not fail on a locked output file: it prints
// "output file is locked for writing ... waiting for unlock..." and hangs forever. The usual
// cause is the packaged app still running from that very file, so wait for it to close first.
// Usage: node build/wait-unlock.js [timeoutMinutes] [--quiet]
'use strict';
const fs = require('fs');
const path = require('path');

const raiz = path.join(__dirname, '..');
const alvos = [
  'dist-public/TeleDrive-Public-0.0.10-setup.exe',
  'dist-public/TeleDrive-Public-0.0.10-portable.exe',
].map((p) => path.join(raiz, p));

const limiteMin = Number(process.argv[2]) || 20;
const quiet = process.argv.includes('--quiet');

function livre(arquivo) {
  try {
    const fd = fs.openSync(arquivo, 'r+');
    fs.closeSync(fd);
    return true;
  } catch (e) {
    return e.code !== 'EBUSY' && e.code !== 'EPERM';   // missing file is fine: nothing to lock
  }
}

const inicio = Date.now();
const limite = limiteMin * 60 * 1000;

function tentar() {
  const presos = alvos.filter((a) => !livre(a));
  if (!presos.length) {
    if (!quiet) console.log('outputs are free - starting the build');
    process.exit(0);
  }
  if (Date.now() - inicio > limite) {
    console.log('still locked after ' + limiteMin + ' min:');
    for (const p of presos) console.log('  ' + path.relative(raiz, p));
    console.log('close the app that runs from those files and try again.');
    process.exit(1);
  }
  if (!quiet) {
    const s = Math.round((Date.now() - inicio) / 1000);
    if (s % 30 === 0) console.log('waiting for the app to close (' + s + 's): ' + presos.map((p) => path.basename(p)).join(', '));
  }
  setTimeout(tentar, 2000);
}

tentar();
