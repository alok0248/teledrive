"""Read the Telegram credentials that the installed Tele2Drive app already saved.

Why this exists
---------------
The app stores its login in ``%APPDATA%\\tele2drive-public\\dados\\config.json``:

* ``apiId``                        -> plain text
* ``apiHashEnc`` / ``sessionEnc``  -> Electron ``safeStorage`` values

``safeStorage`` on Windows is Chromium's OSCrypt scheme::

    base64( "v10" | nonce(12) | AES-256-GCM ciphertext | tag(16) )
    AES key = DPAPI-unprotect( base64(Local State -> os_crypt.encrypted_key)[5:] )

``[5:]`` skips the ASCII prefix ``"DPAPI"``. The key is bound to *this* Windows
account (CryptProtectData, CurrentUser), so only the logged-in user can unwrap it --
no password prompt, and nothing is decrypted for other users or on other machines.

Usage::

    python secret_store.py --check          # structure only, never prints secrets
    python secret_store.py --json           # {"apiId","apiHash","session"} on stdout
    python secret_store.py --env            # T2D_API_ID=... lines for a caller

Never log the output of ``--json`` / ``--env``.
"""
from __future__ import annotations

import argparse
import base64
import ctypes
import json
import os
import sys
from ctypes import wintypes

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:  # pragma: no cover
    AESGCM = None

# "public" build profile; the personal build stores its data under "tele2drive"
DEFAULT_PROFILE = "tele2drive-public"
SECRET_KEYS = ("apiHash", "session")


class SecretError(RuntimeError):
    """Something about the app's saved login could not be read."""


class _BLOB(ctypes.Structure):
    _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]


def dpapi_unprotect(data: bytes) -> bytes:
    """CryptUnprotectData for the current Windows user."""
    buf = ctypes.create_string_buffer(data, len(data))
    blob_in = _BLOB(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    blob_out = _BLOB()
    ok = ctypes.windll.crypt32.CryptUnprotectData(
        ctypes.byref(blob_in), None, None, None, None, 0, ctypes.byref(blob_out)
    )
    if not ok:
        raise SecretError(
            "Windows refused to unlock the app key (CryptUnprotectData). "
            "Run as the same Windows user that installed Tele2Drive, without elevation."
        )
    out = ctypes.string_at(blob_out.pbData, blob_out.cbData)
    ctypes.windll.kernel32.LocalFree(blob_out.pbData)
    return out


def profile_dir(profile: str) -> str:
    d = os.path.join(os.environ["APPDATA"], profile)
    if not os.path.isdir(d):
        raise SecretError(f"app profile not found: {d}")
    return d


def unlock_key(userdata: str) -> bytes:
    """The AES-256-GCM key Chromium keeps in Local State, unlocked through DPAPI."""
    path = os.path.join(userdata, "Local State")
    if not os.path.isfile(path):
        raise SecretError(f"missing {path}")
    ls = json.load(open(path, encoding="utf-8"))
    enc = (ls.get("os_crypt") or {}).get("encrypted_key")
    if not enc:
        raise SecretError("Local State has no os_crypt.encrypted_key")
    raw = base64.b64decode(enc)
    if raw[:5] != b"DPAPI":
        raise SecretError(f"unexpected key prefix {raw[:5]!r} (expected b'DPAPI')")
    key = dpapi_unprotect(raw[5:])
    if len(key) != 32:
        raise SecretError(f"unwrapped key is {len(key)} bytes, expected 32")
    return key


def open_secret(value: str, key: bytes) -> str:
    """Decrypt one ``*Enc`` field written by Electron safeStorage."""
    raw = base64.b64decode(value)
    if raw[:3] not in (b"v10", b"v11"):
        raise SecretError(f"unexpected secret prefix {raw[:3]!r}")
    if AESGCM is None:
        raise SecretError("the 'cryptography' package is required: pip install cryptography")
    # prefix(3) | nonce(12) | ciphertext | tag(16) -- AESGCM wants the tag appended
    return AESGCM(key).decrypt(raw[3:15], raw[15:], None).decode("utf-8")


def is_encrypted(value: str) -> bool:
    """True when a *Enc field is an Electron safeStorage blob.

    The ``v10`` marker sits inside the base64 payload, so it must be decoded
    first -- testing the base64 text itself would never match.
    """
    try:
        return base64.b64decode(value, validate=True)[:3] in (b"v10", b"v11")
    except Exception:
        return False


def load_secrets(profile: str = DEFAULT_PROFILE, dados_dir: str | None = None) -> dict:
    """Return the app's live login: apiId, apiHash, session (+ useful metadata)."""
    userdata = profile_dir(profile)
    dados = dados_dir or os.path.join(userdata, "dados")
    cfg_path = os.path.join(dados, "config.json")
    if not os.path.isfile(cfg_path):
        raise SecretError(f"missing {cfg_path} - start Tele2Drive once and log in")

    cfg = json.load(open(cfg_path, encoding="utf-8"))
    api_id = str(cfg.get("apiId") or "")
    if not api_id.isdigit():
        raise SecretError("config.json has no numeric apiId - open the app's Options and save the API key")

    def raw_value(name: str) -> str:
        v = cfg.get(name + "Enc") or cfg.get(name)  # tolerate older plain-text configs
        if not v:
            raise SecretError(f"config.json has no {name} - log in to the app first")
        return str(v)

    # Only unlock DPAPI if something really is encrypted (a plain-text config needs no key).
    encrypted = any(is_encrypted(raw_value(k)) for k in SECRET_KEYS)
    key = unlock_key(userdata) if encrypted else None

    def read(name: str) -> str:
        v = raw_value(name)
        return open_secret(v, key) if key is not None else v

    api_hash = read("apiHash")
    session = read("session")
    if len(api_hash) != 32 or any(c not in "0123456789abcdef" for c in api_hash.lower()):
        raise SecretError(f"decrypted api_hash looks wrong ({len(api_hash)} chars)")
    if not session.startswith("1"):
        raise SecretError("decrypted session does not look like a GramJS StringSession")

    return {
        "apiId": api_id,
        "apiHash": api_hash,
        "session": session,
        "profile": profile,
        "configPath": cfg_path,
        "modoEnvio": cfg.get("modoEnvio"),
        "letter": cfg.get("letter"),
        "channel": cfg.get("channel") or None,
        "encryptionOn": bool(cfg.get("chaveCifraEnc") or cfg.get("chaveCifra")),
    }


def main() -> int:
    ap = argparse.ArgumentParser(description="read the Tele2Drive app's saved Telegram login")
    ap.add_argument("--profile", default=DEFAULT_PROFILE, help="app profile folder inside APPDATA")
    ap.add_argument("--json", action="store_true", help="print the secrets as JSON (do not log)")
    ap.add_argument("--env", action="store_true", help="print T2D_* key=value lines instead of JSON")
    ap.add_argument("--check", action="store_true", help="report structure only, never the secrets")
    args = ap.parse_args()

    try:
        s = load_secrets(args.profile)
    except SecretError as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 2

    if args.check or not (args.json or args.env):
        ch = s["channel"] or {}
        print("Tele2Drive login found")
        print(f"  profile       : {s['profile']}")
        print(f"  config        : {s['configPath']}")
        print(f"  api_id        : {len(s['apiId'])} digits")
        print(f"  api_hash      : {len(s['apiHash'])} chars (32-hex)")
        print(f"  session       : {len(s['session'])} chars, GramJS StringSession")
        print(f"  upload mode   : {s['modoEnvio']}      drive letter: {s['letter']}")
        print(f"  channel       : {ch.get('title', '?')}")
        print(f"  encryption    : {'On' if s['encryptionOn'] else 'Off'}")
        print("  secrets were NOT printed")
        return 0

    if args.env:
        for k, name in (("T2D_API_ID", "apiId"), ("T2D_API_HASH", "apiHash"), ("T2D_SESSION", "session")):
            print(f"{k}={s[name]}")
        return 0

    json.dump({k: s[k] for k in ("apiId", "apiHash", "session")}, sys.stdout)
    return 0


if __name__ == "__main__":
    sys.exit(main())
