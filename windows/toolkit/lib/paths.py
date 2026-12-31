"""Shared helpers for the telegram_drive toolkit (Python side).

Only stdlib + optional `cryptography` (used by secret_store). Importing this module
must never print a secret; callers decide what to surface.
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CONFIG_DIR = os.path.join(ROOT, "config")
DOCS_DIR = os.path.join(ROOT, "docs")
LOGS_DIR = os.path.join(ROOT, "logs")
TMP_DIR = os.path.join(ROOT, "tmp")
ENGINE_DIR = os.path.join(ROOT, "engine")

DEFAULT_CONFIG = {
    "profile": "tele2drive-public",
    "engineCommand": "node",
    "nodeModulesPath": None,
    "uploadPartSize": 524288,
    "verifyAfterUpload": True,
    "authSource": "auto",
    "dataDir": None,
    "letter": "Z",
    "cacheSizeGB": 12,
    "rclone": None,
    "phpIndexUrl": None,
    "phpDataUrl": None,
}


def load_config(path: str | None = None) -> dict:
    """Toolkit settings; returns defaults when the file is absent or unreadable."""
    p = path or os.path.join(CONFIG_DIR, "settings.json")
    cfg = dict(DEFAULT_CONFIG)
    try:
        cfg.update(json.load(open(p, encoding="utf-8")))
    except (OSError, ValueError):
        pass
    return cfg


def save_config(cfg: dict, path: str | None = None) -> str:
    p = path or os.path.join(CONFIG_DIR, "settings.json")
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w", encoding="utf-8", newline="\n") as f:
        json.dump(cfg, f, indent=2)
        f.write("\n")
    return p


def find_node() -> str:
    """node.exe, preferring PATH and falling back to the standard install."""
    exe = shutil.which("node")
    if exe:
        return exe
    for c in (r"C:\Program Files\nodejs\node.exe", r"C:\Program Files (x86)\nodejs\node.exe"):
        if os.path.isfile(c):
            return c
    raise RuntimeError("node.exe not found - install Node.js LTS")


def find_node_modules() -> str | None:
    """node_modules holding the `telegram` package (the app ships one we can reuse)."""
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    candidates = [
        os.path.join(here, "engine", "node_modules"),
        os.path.join(here, "node_modules"),
        r"C:\Program Files\Tele2Drive Public\resources\app.asar.unpacked\node_modules",
    ]
    for c in candidates:
        if os.path.isdir(os.path.join(c, "telegram")):
            return c
    return None


def ensure_dirs() -> None:
    for d in (CONFIG_DIR, LOGS_DIR, TMP_DIR):
        os.makedirs(d, exist_ok=True)


def run(cmd: list[str], **kw) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, capture_output=True, text=True, **kw)


def main() -> int:
    if "--write-defaults" in sys.argv:
        p = save_config(dict(DEFAULT_CONFIG))
        print(f"wrote {p}")
        return 0

    cfg = load_config()
    print("telegram_drive toolkit")
    print(f"  root        : {ROOT}")
    print(f"  node        : {find_node()}")
    nm = find_node_modules()
    print(f"  node_modules: {nm or 'NOT FOUND (run bin/install.ps1)'}")
    print(f"  profile     : {cfg['profile']}")
    try:
        sys.path.insert(0, os.path.join(ROOT, "lib"))
        import secret_store  # noqa: E402

        s = secret_store.load_secrets(cfg["profile"])
        print(f"  login       : OK (api_id {len(s['apiId'])} digits, session {len(s['session'])} chars)")
        print(f"  upload mode : {s['modoEnvio']}   drive: {s['letter']}:")
    except Exception as e:  # noqa: BLE001 - report, never crash
        print(f"  login       : NOT AVAILABLE - {e}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
