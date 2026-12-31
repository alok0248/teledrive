"""Toolkit-owned credential vault: makes the installed Tele2Drive app optional.

The app keeps the login in ``%APPDATA%\\tele2drive-public\\dados\\config.json`` with the
api hash and the session encrypted by Electron's ``safeStorage`` (DPAPI + AES-256-GCM).
That is fine while the app exists - but uninstalling it, or a cleanup tool touching the
profile, takes the login with it and the toolkit stops working.

So the vault copies the login ONCE, re-encrypted with the same Windows mechanism that
protects the original (DPAPI, CurrentUser), into ``config\\vault.dat``:

    vault.dat = base64( "T2DV1" | DPAPI( {"apiId","apiHash","session"} ) )
    vault.json = metadata only (dates, lengths, source) -- never a secret

DPAPI is bound to the Windows account, so the file is useless on another machine or to
another user, and no extra password has to be remembered.

Commands
    python vault.py --import [--profile P]   copy the app's live login into the vault
    python vault.py --read                   print the secrets as JSON  (for a caller)
    python vault.py --check                  report the vault structure, no secrets
    python vault.py --remove                 delete the vault
    python vault.py --selftest               encrypt/decrypt round-trip of a dummy value
"""
from __future__ import annotations

import argparse
import base64
import ctypes
import json
import os
import sys
from ctypes import wintypes

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CONFIG_DIR = os.path.join(ROOT, "config")
VAULT_FILE = os.path.join(CONFIG_DIR, "vault.dat")
META_FILE = os.path.join(CONFIG_DIR, "vault.json")
MAGIC = b"T2DV1"
DEFAULT_PROFILE = "tele2drive-public"


class VaultError(RuntimeError):
    pass


class _BLOB(ctypes.Structure):
    _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]


def _blob(data: bytes) -> _BLOB:
    buf = ctypes.create_string_buffer(data, len(data))
    return _BLOB(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))


def dpapi(data: bytes) -> bytes:
    """CryptProtectData for the current user (the file is then readable only by them)."""
    out = _BLOB()
    ok = ctypes.windll.crypt32.CryptProtectData(
        ctypes.byref(_blob(data)), None, None, None, None, 0, ctypes.byref(out)
    )
    if not ok:
        raise VaultError("CryptProtectData failed - cannot write the vault as this Windows user")
    raw = ctypes.string_at(out.pbData, out.cbData)
    ctypes.windll.kernel32.LocalFree(out.pbData)
    return raw


def undpapi(data: bytes) -> bytes:
    out = _BLOB()
    ok = ctypes.windll.crypt32.CryptUnprotectData(
        ctypes.byref(_blob(data)), None, None, None, None, 0, ctypes.byref(out)
    )
    if not ok:
        raise VaultError(
            "Windows refused to decrypt the vault. It was created by a different Windows "
            "user, or the machine/account changed. Re-import it from the app."
        )
    raw = ctypes.string_at(out.pbData, out.cbData)
    ctypes.windll.kernel32.LocalFree(out.pbData)
    return raw


def read_meta() -> dict:
    try:
        with open(META_FILE, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def write_meta(meta: dict) -> None:
    os.makedirs(CONFIG_DIR, exist_ok=True)
    tmp = META_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8", newline="\n") as f:
        json.dump(meta, f, indent=2)
        f.write("\n")
    os.replace(tmp, META_FILE)


def vault_exists() -> bool:
    return os.path.isfile(VAULT_FILE)


def load_vault() -> dict:
    if not vault_exists():
        raise VaultError("no vault yet - run: bin\\vault.ps1 -Import  (while Tele2Drive is installed)")
    with open(VAULT_FILE, "rb") as f:
        raw = base64.b64decode(f.read().strip())
    if raw[:5] != MAGIC:
        raise VaultError("vault.dat is not a toolkit vault (bad magic)")
    data = json.loads(undpapi(raw[5:]).decode("utf-8"))
    for k in ("apiId", "apiHash", "session"):
        if not data.get(k):
            raise VaultError(f"vault is missing {k}")
    return data


def save_vault(secrets: dict, source: str) -> dict:
    payload = json.dumps({k: secrets[k] for k in ("apiId", "apiHash", "session")}).encode("utf-8")
    blob = MAGIC + dpapi(payload)
    os.makedirs(CONFIG_DIR, exist_ok=True)
    tmp = VAULT_FILE + ".tmp"
    with open(tmp, "wb") as f:
        f.write(base64.b64encode(blob))
    os.replace(tmp, VAULT_FILE)
    # never leave a plaintext copy behind
    try:
        os.chmod(VAULT_FILE, 0o600)
    except OSError:
        pass
    meta = {
        "createdAt": __import__("datetime").datetime.now().isoformat(timespec="seconds"),
        "source": source,
        "apiId": secrets["apiId"],
        "apiHashChars": len(secrets["apiHash"]),
        "sessionChars": len(secrets["session"]),
        "protection": "DPAPI (CurrentUser) + base64",
        "note": "metadata only - secrets live in vault.dat",
    }
    write_meta(meta)
    return meta


def cmd_import(profile: str) -> int:
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    try:
        import secret_store  # noqa: E402
    except ImportError as e:
        print(f"ERROR: cannot read the app login ({e})", file=sys.stderr)
        return 2
    try:
        s = secret_store.load_secrets(profile)
    except Exception as e:  # noqa: BLE001 - report plainly
        print(f"ERROR: {e}", file=sys.stderr)
        return 2
    meta = save_vault(s, source="tele2drive-public app profile")
    print("vault written")
    print(f"  file        : {VAULT_FILE}")
    print(f"  api_id      : {meta['apiId']}")
    print(f"  api_hash    : {meta['apiHashChars']} chars")
    print(f"  session     : {meta['sessionChars']} chars")
    print(f"  protection  : {meta['protection']}")
    print("  the app is no longer needed to read the login")
    return 0


def cmd_check() -> int:
    meta = read_meta()
    if not vault_exists():
        print("vault: MISSING")
        if meta:
            print("  (metadata exists but vault.dat is gone - re-import)")
        return 1
    try:
        s = load_vault()
    except VaultError as e:
        print(f"vault: UNREADABLE - {e}")
        return 2
    print("vault: OK (decrypts as this Windows user)")
    print(f"  file        : {VAULT_FILE}")
    print(f"  created     : {meta.get('createdAt', '?')}  from {meta.get('source', '?')}")
    print(f"  api_id      : {len(s['apiId'])} digits")
    print(f"  api_hash    : {len(s['apiHash'])} chars (32-hex)")
    print(f"  session     : {len(s['session'])} chars (GramJS StringSession)")
    print("  secrets were NOT printed")
    return 0


def cmd_read(env: bool) -> int:
    s = load_vault()
    if env:
        for k, name in (("T2D_API_ID", "apiId"), ("T2D_API_HASH", "apiHash"), ("T2D_SESSION", "session")):
            print(f"{k}={s[name]}")
    else:
        json.dump(s, sys.stdout)
    return 0


def cmd_remove() -> int:
    removed = []
    for p in (VAULT_FILE, META_FILE):
        if os.path.isfile(p):
            os.remove(p)
            removed.append(p)
    print("removed: " + (", ".join(removed) if removed else "nothing to remove"))
    return 0


def cmd_selftest() -> int:
    probe = {"apiId": "12345678", "apiHash": "a" * 32, "session": "1" + "b" * 100}
    blob = base64.b64encode(MAGIC + dpapi(json.dumps(probe).encode())).decode()
    back = json.loads(undpapi(base64.b64decode(blob)[5:]).decode())
    ok = back == probe
    print(f"dpapi round-trip: {'OK' if ok else 'FAILED'}")
    return 0 if ok else 1


def main() -> int:
    ap = argparse.ArgumentParser(description="toolkit credential vault")
    ap.add_argument("--import-app", dest="import_app", action="store_true", help="copy the app login into the vault")
    ap.add_argument("--read", action="store_true", help="print the secrets (caller must not log them)")
    ap.add_argument("--env", action="store_true", help="with --read: T2D_* key=value lines")
    ap.add_argument("--check", action="store_true", help="structure only, no secrets")
    ap.add_argument("--remove", action="store_true", help="delete the vault")
    ap.add_argument("--selftest", action="store_true", help="DPAPI round-trip test")
    ap.add_argument("--profile", default=DEFAULT_PROFILE, help="app profile folder inside APPDATA")
    args = ap.parse_args()

    try:
        if args.import_app:
            return cmd_import(args.profile)
        if args.check:
            return cmd_check()
        if args.remove:
            return cmd_remove()
        if args.selftest:
            return cmd_selftest()
        if args.read:
            return cmd_read(args.env)
    except VaultError as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 2
    ap.print_help()
    return 0


if __name__ == "__main__":
    sys.exit(main())
