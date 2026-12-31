"""Consistent SQLite snapshots for the toolkit's DB backup (telegram_drive).

Uses the sqlite3 online-backup API, so the copy is transactionally consistent even while
another process is writing to the database. Stdlib only - no extra dependency.

    python lib/db_snapshot.py --src live.db --out snap.db
    python lib/db_snapshot.py --info --src live.db

Prints a single JSON object on stdout. Nothing secret is involved.
"""
from __future__ import annotations

import argparse
import json
import os
import sqlite3
import sys
import time


def _connect_readonly(src: str) -> sqlite3.Connection:
    """Open the source read-only when possible (never mutate it); fall back to a normal
    connection for WAL databases that need to touch -shm/-wal to be read."""
    uri = "file:" + src.replace("\\", "/") + "?mode=ro"
    try:
        return sqlite3.connect(uri, uri=True, timeout=30)
    except sqlite3.Error:
        return sqlite3.connect(src, timeout=30)


def snapshot(src: str, out: str) -> dict:
    if not os.path.isfile(src):
        return {"ok": False, "error": f"database not found: {src}"}
    out_dir = os.path.dirname(os.path.abspath(out))
    os.makedirs(out_dir, exist_ok=True)
    if os.path.exists(out):
        os.remove(out)  # sqlite backup refuses to overwrite; a stale file here is ours

    started = time.time()
    con = _connect_readonly(src)
    try:
        con.execute("PRAGMA busy_timeout=30000")
        dst = sqlite3.connect(out, timeout=30)
        try:
            con.backup(dst)          # copies the whole database atomically
            dst.commit()
            # quick integrity confirmation on the copy
            check = dst.execute("PRAGMA quick_check").fetchone()
        finally:
            dst.close()
    except sqlite3.Error as e:  # noqa: BLE001 - report, never crash
        return {"ok": False, "error": f"snapshot failed: {e}"}
    finally:
        con.close()

    return {
        "ok": True,
        "src": os.path.abspath(src),
        "out": os.path.abspath(out),
        "bytes": os.path.getsize(out),
        "integrity": (check[0] if check else "unknown"),
        "durationMs": int((time.time() - started) * 1000),
    }


def info(src: str) -> dict:
    if not os.path.isfile(src):
        return {"ok": False, "error": f"not found: {src}"}
    return {"ok": True, "src": os.path.abspath(src), "sizeBytes": os.path.getsize(src)}


def main() -> int:
    ap = argparse.ArgumentParser(description="telegram_drive SQLite snapshot")
    ap.add_argument("--src", required=True, help="source .db / .sqlite file")
    ap.add_argument("--out", help="destination snapshot file")
    ap.add_argument("--info", action="store_true", help="just report the source size")
    args = ap.parse_args()

    result = info(args.src) if args.info else snapshot(args.src, args.out)
    if not args.info and not args.out:
        result = {"ok": False, "error": "give --out <file> (or --info)"}
    print(json.dumps(result))
    return 0 if result.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
