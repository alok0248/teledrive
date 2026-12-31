# telegram_drive

Automation for the **Tele2Drive** Telegram drive, reusing the login that the installed
app has *already* saved, so scripts can put files into the same Telegram account without
signing in again or handling phone numbers / 2FA / QR codes.

Target machine layout:

```
E:\automation\telegram_drive\
├── bin\        entry points you run            (install, status, test-*, upload)
├── lib\        shared code                     (PowerShell helpers + Python login reader)
├── engine\     the Telegram protocol engine    (bridge + app source subset + node_modules)
├── scripts\    maintenance                     (sync-engine.ps1, verify-toolkit.ps1)
├── repo\       git checkout of the upstream app (created by scripts\sync-engine.ps1)
├── config\     toolkit settings                (settings.json)
├── docs\       architecture, auth, troubleshooting, licences
├── logs\       one JSON file per upload
└── tmp\        scratch space for test files
```

## Quick start

```powershell
# 1. one-time setup (installs the engine deps, verifies it can read the app login)
powershell -NoProfile -ExecutionPolicy Bypass -File E:\automation\telegram_drive\bin\install.ps1

# 2. is everything healthy?
powershell -NoProfile -ExecutionPolicy Bypass -File E:\automation\telegram_drive\bin\status.ps1

# 3. prove the saved login works (signs in, reads the account + channel)
powershell -NoProfile -ExecutionPolicy Bypass -File E:\automation\telegram_drive\bin\test-connection.ps1

# 4. full end-to-end check: upload a small file and verify it landed
powershell -NoProfile -ExecutionPolicy Bypass -File E:\automation\telegram_drive\bin\test-roundtrip.ps1
```

## Maintenance

```powershell
# syntax-check every script in the toolkit (PowerShell, Node, Python)
... -File E:\automation\telegram_drive\scripts\verify-toolkit.ps1

# are engine\src\* still identical to the pinned upstream commit? (no network, no writes)
... -File E:\automation\telegram_drive\scripts\sync-engine.ps1 -Check

# clone/refresh repo\ and re-copy engine\src from the pinned commit
... -File E:\automation\telegram_drive\scripts\sync-engine.ps1
```

The upstream commit the engine came from is pinned in `engine\REPO-SOURCE.json`, and
`repo\` holds a full git checkout for tracing and upgrades - see `engine\README.md`.

## Uploading

```powershell
# send a file to the Telegram channel (safe while the app is running)
... -File bin\upload.ps1 -File 'D:\movie.mkv' -Remote '/Movies/movie.mkv'

# also make it show up on the mounted drive (Z:) -- needs Tele2Drive CLOSED
... -File bin\upload.ps1 -File 'D:\movie.mkv' -Remote '/Movies/movie.mkv' -Register

# check the arguments without sending anything
... -File bin\upload.ps1 -File 'D:\movie.mkv' -Remote '/Movies/movie.mkv' -DryRun
```

Each run writes its result to `logs\upload_<timestamp>.json`.

## What is verified working

| Check | Result |
|---|---|
| Reads the app's login without any password prompt | yes - `bin\status.ps1`, `bin\test-connection.ps1` |
| Signs in to the app's own Telegram account | yes - same account as the app |
| Uploads a file, message confirmed present | yes - `bin\test-roundtrip.ps1` |
| `-Register` makes the file appear on `Z:` after restart | yes |
| Downloaded copy is byte-identical to the source | yes - SHA-256 match |

## Where things are

* The **engine** is the app's own upload code (`engine\src\telegram.js`), so messages are
  created exactly as the app creates them, with the same captions and the same channel.
* The **login** is read from `%APPDATA%\tele2drive-public` on every run - see
  `docs\AUTH.md`. Nothing is copied to `E:` and no secret is ever printed.
* **Naming rules** and limits (1.9 GB per part, 512 KB chunks, the drive index) are
  described in `docs\ARCHITECTURE.md`.

## Limits worth knowing

* `-Register` cannot work while the app is running: the app owns the drive index and
  rewrites it. The wrapper reports this instead of silently losing the change.
* A drive with **encryption turned on** is refused: uploading plain files into an
  encrypted drive would corrupt the naming scheme. Use the app for that drive.
* Upload speed is your Telegram uplink (measured ~0.16 MB/s here), not the disk.

See `docs\TROUBLESHOOTING.md` before changing anything in the installed app.
