# How the login is reused

## Where the app keeps it

The **Public** build of Tele2Drive stores its state in its Electron profile:

```
%APPDATA%\tele2drive-public\
├── Local State                                   <- Chromium OSCrypt key (DPAPI-wrapped)
└── dados\
    ├── config.json                               <- settings + encrypted secrets
    ├── indice.json                               <- the drive's file index
    └── registro.log                              <- app log
```

`config.json` holds:

| Field | Meaning |
|---|---|
| `apiId` | Telegram API id, plain text |
| `apiHashEnc` | Telegram API hash, encrypted |
| `sessionEnc` | GramJS `StringSession`, encrypted |
| `channel` | `{ id, hash, title }` of the private storage channel |
| `modoEnvio` | `direto` (no disk cache) or `cache` |
| `letter` | drive letter to mount |

## How those `*Enc` values are encrypted

Tele2Drive uses Electron's `safeStorage`, which on Windows is Chromium's OSCrypt:

```
value      = base64( "v10" | nonce(12) | AES-256-GCM ciphertext | tag(16) )
AES key    = DPAPI_Unprotect( base64( Local State -> os_crypt.encrypted_key )[5:] )
```

Two details that matter (both cost time to get right):

1. The `encrypted_key` blob starts with the ASCII marker `DPAPI`, which must be **stripped**
   before calling `CryptUnprotectData`.
2. The `v10` marker is inside the **decoded** bytes, not in the base64 text - so a check
   like `value.startswith('v10')` never matches.

`lib\secret_store.py` implements exactly this and is the only place that decrypts anything.

## Why no password prompt is needed

`CryptProtectData` / `CryptUnprotectData` are bound to the **current Windows user** on this
machine. Running as the same user who installed the app is enough; running elevated as a
*different* account fails with "The data is invalid". Nothing is exported, and the decrypted
values live only in the memory of the short-lived engine process.

## How the values are handed over

```
bin\upload.ps1
   └── lib\common.ps1  Invoke-Bridge      (reads the login via python secret_store.py --json)
         └── engine\bridge.js             credentials arrive as T2D_API_ID / T2D_API_HASH / T2D_SESSION
               └── engine\src\telegram.js  the app's own TelegramClient
```

They are passed through the **child process environment** only - never on a command line
(visible in the process list) and never written to a file. `common.ps1` restores the parent
environment afterwards.

## Verified on this machine

| Check | Output (no secrets shown) |
|---|---|
| `bin\status.ps1` | `config: ...\tele2drive-public\dados\config.json`, `session: 369 chars, GramJS StringSession`, `upload mode: cache` |
| `bin\test-connection.ps1` | `connected with the app's saved login` -> account + channel `Tele2Drive` |
| `bin\test-roundtrip.ps1` | upload + `1/1 message(s) present` |

Both scripts read the login **fresh on every run**; there is no cached copy on `E:` and no
step asks for a phone number, code or 2FA password.

## When it breaks

| Symptom | Cause | Fix |
|---|---|---|
| `app profile not found` | app never started, or the personal build is installed | start Tele2Drive once, or set `profile` in `config\settings.json` |
| `Windows refused to unlock the app key` | different/elevated Windows account | run as the user who owns the profile |
| `the saved Telegram session is no longer valid` | session revoked in Telegram | log in again in the app |
| `config.json has no apiHash` | app not logged in yet | log in to the app |

Turning encryption **on** in the app does not affect reading the login, but it does change
how files are stored - the toolkit refuses to upload to such a drive on purpose.