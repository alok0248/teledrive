# Migration - from the Tele2Drive .exe to the standalone toolkit

Goal: uninstall the Tele2Drive Public app and keep using the same Telegram drive
(same account, same channel, same files) with `E:\automation\telegram_drive` only.

Everything below was verified on this machine on 2026-12-13. Do the **Before** part while the
app is still installed - three of the four pieces can only be taken from the app.

## Before uninstalling (while the app still works)

| # | Command | Why it matters |
|---|---|---|
| 1 | `bin\vault.ps1 -Import` | copies the login into `config\vault.dat`, DPAPI-encrypted for your Windows account. **The single most important step** - without it nothing can sign in once the profile is deleted. |
| 2 | `bin\vault.ps1 -Verify` | proves the vault alone can sign in (it prints the account, ask for no password). |
| 3 | `scripts\vendor-rclone.ps1` | keeps the toolkit's own `vendor\rclone.exe`; the app's copy disappears with the app. |
| 4 | `bin\index.ps1 -Import` | seeds `data\indice.json` from the channel backup, falling back to the app's file. |
| 5 | `bin\index.ps1 -Backup` | pushes that index back into the Telegram channel so the drive can rebuild itself on any machine. |
| 6 | `bin\status.ps1` | final check: no `from the app - vendor it before uninstalling` warning left. |

Then close the app and prove a mount works without it:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File bin\unmount.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File bin\mount.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File bin\unmount.ps1
```

If that mount and unmount cleanly, the toolkit is independent of the app.

## Optional, but worth doing

* `bin\index.ps1 -Export E:\automation\telegram_drive\tmp\indice-export.json` - a readable
  copy of the drive index outside Telegram.
* Keep a copy of the accessibility note below in mind: the **Telegram account** holds the
  files, not the app. Uninstalling the app never touches the channel.

## Uninstalling

1. Quit Tele2Drive from its tray icon (it keeps an rclone mount alive otherwise).
2. Windows Settings -> Apps -> installed apps -> **Tele2Drive Public** -> Uninstall.
3. Delete the leftover profile only if you want the app's cached previews gone:
   `%APPDATA%\tele2drive-public`. **Do this only after step 1-4 above succeeded** - the
   encrypted login lives there (`dados\config.json`).
4. Leave **WinFsp** installed (a separate product, still needed to mount a letter) and leave
   `C:\Windows\Installer` alone.

## After uninstalling - verify

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File bin\status.ps1
```
Expected: `login: vault OK`, `app login: not available`, `installed: False`,
`running: False`, `rclone: ... [yours]`, `WinFsp: True`.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File bin\vault.ps1 -Verify
powershell -NoProfile -ExecutionPolicy Bypass -File bin\mount.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File bin\upload.ps1 -File <any file> -Remote /_selftest/x.bin -Register
```

The `installed app : False` / `(no log)` lines in `status.ps1` are expected, not errors.

## Rollback (going back to the .exe)

Nothing here is destructive to the drive itself, so rolling back is easy:

1. Re-install Tele2Drive Public; it finds the same Telegram account when you log in again
   (the toolkit never changed the account or the channel).
2. Your vault and toolkit index still exist in `E:\automation\telegram_drive\config` and
   `data` - nothing is deleted by an uninstall of the app.
3. If both ever mount the same letter, stop one of them first (`bin\unmount.ps1`, or quit the app).
4. If the app refuses to read its own history, use `bin\index.ps1 -Backup` first: the channel
   backup is what the app imports when its local index is rebuilt.

## What was changed to make standalone mode work

| Fix | Why |
|---|---|
| `t2d.js` `resolveChannel()` now always calls `store.ensureChannel(...)` from the saved channel | `TelegramStorage.peer` is only assigned inside `ensureChannel`; the old early return left it `null`, so every real upload died with GramJS's `Cannot use 'in' operator to search for 'className' in null`. A dry run passed, which is why it stayed hidden. |
| `t2d.js` `cmdUpload()` fails clearly with `NO_PEER` | so a null peer is reported as a tool error instead of a library crash. |
| `bin\install.ps1` step 4 accepts the vault | previously it required the installed app; a re-install after the uninstall would have failed. |
| `lib\paths.py` `DEFAULT_CONFIG` gained the settings keys used by `lib\common.ps1` | `--write-defaults` used to write a settings.json missing `authSource`, `dataDir`, `letter`, `cacheSizeGB`, `rclone`, `phpIndexUrl`, `phpDataUrl`. |

## Known cosmetic warning

Each toolkit mount logs this once:

```
ERROR : symlinks not supported without the --links flag: /
```

It comes from the local WebDAV listing of the root and is harmless - listings, uploads,
downloads and byte-for-byte reads all work with it present. See `TROUBLESHOOTING.md`.
