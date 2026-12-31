# Troubleshooting

## The drive freezes while copying (the original problem)

**Cause.** The app's upload mode was `direto` ("direct"), which mounts rclone with
`--vfs-cache-mode=off`. With no disk cache, every write to `Z:` blocks until the whole
Telegram upload finishes. Telegram uplink here measured ~0.17-0.19 MB/s, so a 465 MB file
held the caller for ~41 minutes; Explorer blocked on that I/O, and Windows declared the
shell unresponsive (`Application Hang 1002`). Secondary damage: `can't seek in file without
--vfs-cache-mode >= writes` retries and 0.5-1 GB of abandoned temp files.

**Fix.** Tele2Drive Public -> Options -> Upload mode -> **"Com cache"** -> Save, then restart
the app. rclone then runs with:

```
--vfs-cache-mode=full --vfs-cache-max-size=12G --vfs-cache-max-age=168h --vfs-write-back=3s
```

**Result after the fix** (measured): a 140 MB copy to `Z:` returned in **0.15 s** instead of
889 s, with no new `Application Hang` events.

Still hanging? Check the app log for the mount line and the mode:

```powershell
bin\status.ps1
```

or read the last mount directly:

```powershell
Get-Content "$env:APPDATA\tele2drive-public\dados\registro.log" | Select-String 'Mounting with rclone' | Select-Object -Last 1
```

`(direct upload, no disk cache)` means the setting did not take effect.

## `Native mode failed (net use)` / "Install WinFsp"

The app falls back to Windows' WebDAV client, which has a **50 MB per-file limit**. It does
this when WinFsp is missing. Install order:

1. Let the app install the WinFsp MSI it ships (`resources\vendor\winfsp.msi`).
2. If that fails with MSI error **1632**, check that `C:\Windows\Installer` exists - some
   "cleaner" tools delete it, and every MSI install then fails. Recreate the folder and retry.
3. Confirm: `Get-Service WinFsp.Launcher` is *Running*, and
   `C:\Program Files (x86)\WinFsp\bin\winfsp-x64.dll` exists.

Messages about `net use` in the log can also be **stale** from before WinFsp was installed -
look at the timestamp, not just the text.

## Toolkit errors

| Message | Meaning / fix |
|---|---|
| `python not found` | install Python 3, or make sure `python` is on PATH |
| `the 'cryptography' package is required` | `python -m pip install cryptography` |
| `E_... 'node' not found` | install Node.js LTS |
| `missing credentials` | the env vars did not reach the engine - run through `bin\upload.ps1`, not `node bridge.js` directly |
| `the saved Telegram session is no longer valid` | log in again in Tele2Drive |
| `Tele2Drive is running, and it owns the drive index` | close the app before using `-Register` |
| `this drive has encryption turned on` | turn encryption off in the app, or upload via the app |
| `engine returned no usable reply` | GramJS printed something unexpected; check `logs\` and rerun |
| `refusing to upload an empty file` | Telegram cannot store 0-byte files |

## Diagnosing slow uploads

Upload time = file size / Telegram uplink. Measure the link:

```powershell
bin\test-roundtrip.ps1 -SizeKB 512
```

The reported MB/s is the real uplink speed. Large files are expected to take minutes; what
matters is that the copy to `Z:` returns immediately (cache mode `full`), not that it uploads fast.

## Housekeeping

* `cache\tmp` under the app data folder should stay near empty. Gigabytes there mean aborted
  writes - see the freeze section above.
* Old rclone mount caches are cleaned by the app on start ("Disk space freed: ...").
* Toolkit leftovers: `E:\automation\telegram_drive\tmp` (scratch) and `logs` (one JSON per run)
  can be deleted freely.
* Channel messages created by `test-roundtrip.ps1` are small but real; delete them if you like:

```powershell
# while the app is CLOSED (they are not in the index, so nothing breaks)
node engine\bridge.js purge --match "/_selftest/"
```

## Engine sync (`scripts\sync-engine.ps1`)

| Message | Meaning / fix |
|---|---|
| `no repo\ checkout yet` | run the script without `-Check` to clone it |
| `repo\ has local changes` | commit or discard them in `repo\` (the checkout is meant to stay clean) |
| `could not check out <sha>` | the commit is not on the remote; push it first or pass the right `-Commit` |
| `... DIFFERS from the pin` | `engine\src` was hand-edited or the pin is stale; re-run without `-Check` to refresh, or commit upstream and update the pin |
| `unlisted files in engine\src` | someone added a file the pin does not mention; add it to `REPO-SOURCE.json` or remove it |

Editing `engine\src` by hand is the usual reason for drift - make the change in `repo\`
(upstream), push, then re-run the sync.

## Do not

* **Do not edit `config.json` while the app is running** - it rewrites the file and your change
  is lost. Stop the app, edit, then start it.
* **Do not point network/disk "cleaner" tools at `C:\Windows\Installer`** - it breaks repair
  and uninstall for every MSI-based app.
