# Standalone mode - running without the Tele2Drive .exe

The toolkit was first built as a helper for the installed app. The goal of standalone mode is
the opposite: the app can be **uninstalled** and everything still works. This page is the
audit of every place the toolkit touches the app, and what replaces it.

## Dependency matrix

| What | Where it comes from today | Survives uninstalling the app? | Toolkit-owned replacement |
|---|---|---|---|
| Telegram login (`apiId`, `apiHash`, session) | `%APPDATA%\tele2drive-public\dados\config.json` (DPAPI / Electron `safeStorage`) | **no** - the uninstaller removes the profile | `config\vault.dat` - `bin\vault.ps1 -Import` |
| Protocol engine (`telegram.js`, index format, ...) | `engine\src\*.js` copied from the upstream repo | **yes** - plain files in the toolkit | pinned in `engine\REPO-SOURCE.json` |
| Our CLI over that engine | `engine\t2d.js` | **yes** | ours, edit freely |
| Engine dependencies (`telegram`, `big-integer`) | `engine\node_modules` | **yes** | `bin\install.ps1` (`npm install`) |
| `rclone.exe` (WebDAV -> drive letter) | `C:\Program Files\Tele2Drive Public\resources\vendor\rclone.exe` | **no** | `vendor\rclone.exe` - `scripts\vendor-rclone.ps1` |
| WinFsp | system-wide MSI install (`C:\Program Files (x86)\WinFsp`) | **yes** - separate product, its own uninstall entry | system component, verified by `bin\status.ps1` |
| Drive index (`indice.json`) | app profile `dados\indice.json` | **no** | `data\indice.json` + the backup that lives inside the Telegram channel - `bin\index.ps1 -Import` / `-Backup` |
| Settings (letter, upload mode) | app `config.json` | **no** | `config\settings.json` |
| Node.js, Python 3 + `cryptography` | system | **yes** | prerequisite, checked by `bin\install.ps1` |

The login is the only piece that genuinely disappears, which is why it is copied first.

## Where the login actually comes from at run time

`lib\relay.ps1` -> `Get-ToolLogin` tries the sources in this order:

1. `config\vault.dat`, when it exists (`settings.authSource = "auto"`, the default);
2. `%APPDATA%\tele2drive-public\dados\config.json`, if the app is still installed.

`authSource` in `config\settings.json` can force one of them: `"vault"`, `"app"` or `"auto"`.
Either way the secrets reach the engine only through the child process environment
(`T2D_API_ID`, `T2D_API_HASH`, `T2D_SESSION`) - never a command line, never a log, never `E:`.

`engine\t2d.js` has the same fallback built in (`credsFromVault()` reads
`config\vault.dat` through `lib\vault.py --read`), so a detached mount process works with no
environment at all.

## Where rclone comes from at run time

`lib\common.ps1` -> `Get-RclonePath` order:

1. `settings.rclone` (an explicit path);
2. `vendor\rclone.exe` (ours);
3. `C:\Program Files\Tele2Drive Public\resources\vendor\rclone.exe` (the app's - flags itself as not owned);
4. `rclone` on `PATH`.

`bin\status.ps1` says which one is in use and warns `from the app - vendor it before uninstalling`
when it is not ours.

## Bring-up order (do all of this WHILE the app is still installed)

```powershell
# 1. keep the login
powershell -NoProfile -ExecutionPolicy Bypass -File bin\vault.ps1 -Import
powershell -NoProfile -ExecutionPolicy Bypass -File bin\vault.ps1 -Verify

# 2. keep rclone
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\vendor-rclone.ps1

# 3. keep the drive index (channel backup first, then the app's file)
powershell -NoProfile -ExecutionPolicy Bypass -File bin\index.ps1 -Import

# 4. prove a mount works without the app (close the app first, it owns Z:)
powershell -NoProfile -ExecutionPolicy Bypass -File bin\unmount.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File bin\mount.ps1
```

Step 3 matters: the channel backup is the only copy of the index that survives the profile
being deleted, and the toolkit can push its own index back into the channel with
`bin\index.ps1 -Backup`.

## After the uninstall - what still works, what stops

| Works | Stops |
|---|---|
| `bin\status.ps1`, `bin\vault.ps1`, `bin\index.ps1`, `bin\upload.ps1` | reading the login from the app profile (vault takes over) |
| `bin\mount.ps1` / `bin\unmount.ps1` (own rclone + own index) | `bin\status.ps1` "installed app"/"last mount" lines now print `False` / `(no log)` - expected |
| `bin\test-connection.ps1`, `bin\test-roundtrip.ps1` | the app's own UI, obviously |
| `scripts\sync-engine.ps1` (needs the repo checkout, not the app) | `bin\vault.ps1 -Import` (nothing left to import from) |

`bin\install.ps1` step 4 checks the app login; it is happy when either source works, so a
re-install after the uninstall still succeeds as long as the vault exists.

## Known limits (by design, not bugs)

* **Encrypted drives are refused** - uploading plain files into an encrypted drive would break
  the app's naming scheme.
* **One letter at a time** - the app and the toolkit both want the configured letter; stop the
  app, or mount on another letter with `-AllowWhileAppRuns`.
* **`-Register` writes only the toolkit index** (`data\indice.json`). The app's own profile index
  is not touched, so there is no "close the app first" requirement anymore.
* **A big copy is not finished when the copy returns** - upload mode `cache` means bytes go to
  the local cache first; `bin\unmount.ps1` waits for the queue to drain (or `-Force`).

## Verification

```powershell
scripts\selftest-standalone.ps1     # engine + credential handling, in a throwaway sandbox
bin\status.ps1                      # one screen: toolkit, login, drive, rclone, WinFsp
bin\vault.ps1 -Verify               # real sign-in using ONLY the vault
```

Green everywhere means the app is optional.
