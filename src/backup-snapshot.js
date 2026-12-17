'use strict';
// Produces a consistent copy of a file for backup. For SQLite databases it prefers the
// sqlite3 CLI's ".backup" (a transactionally consistent snapshot even while the DB is in use);
// for anything else, or when sqlite3 is not installed, it returns the file as-is.
const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

const SQLITE_MAGIC = 'SQLite format 3\u0000';

function isSqlite(p) {
  try {
    const fd = fs.openSync(p, 'r');
    const buf = Buffer.alloc(16);
    try { fs.readSync(fd, buf, 0, 16, 0); } finally { fs.closeSync(fd); }
    return buf.toString('latin1') === SQLITE_MAGIC;
  } catch { return false; }
}

function sqliteCli() {
  for (const c of ['sqlite3', 'sqlite3.exe']) {
    try { execFileSync(c, ['-version'], { stdio: 'ignore', windowsHide: true }); return c; } catch { /* keep looking */ }
  }
  return null;
}

/**
 * Returns { path, temp, consistent, kind, note }.
 * `temp: true` means `path` is a throwaway file the caller must delete.
 */
function snapshot(src, tmpDir) {
  if (!isSqlite(src)) return { path: src, temp: false, consistent: true, kind: 'file' };
  const cli = sqliteCli();
  if (!cli) {
    return { path: src, temp: false, consistent: false, kind: 'sqlite', note: 'sqlite3 CLI not found - the database was copied as-is; close it for a clean copy' };
  }
  fs.mkdirSync(tmpDir, { recursive: true });
  const out = path.join(tmpDir, `snap-${Date.now()}-${process.pid}.db`);
  try {
    execFileSync(cli, [src, `.backup '${out.replace(/'/g, "''")}'`], { stdio: 'ignore', windowsHide: true });
    if (fs.existsSync(out) && fs.statSync(out).size > 0) {
      return { path: out, temp: true, consistent: true, kind: 'sqlite' };
    }
    return { path: src, temp: false, consistent: false, kind: 'sqlite', note: 'sqlite3 ".backup" produced no file - copied as-is' };
  } catch (e) {
    return { path: src, temp: false, consistent: false, kind: 'sqlite', note: `sqlite3 ".backup" failed (${e.message}) - copied as-is` };
  }
}

module.exports = { snapshot, isSqlite };