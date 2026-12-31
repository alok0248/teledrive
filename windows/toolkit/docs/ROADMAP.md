# Roadmap - what to add to the standalone toolkit

The toolkit now runs the drive without the Tele2Drive app (see `STANDALONE.md`).
These are the concrete, worthwhile additions, in the order I would build them.
Nothing here is committed work - pick what you want and it gets built.

## A. Reliability (do these first - they protect data)

| # | Feature | What it does | Effort |
|---|---|---|---|
| A1 | **Mount watchdog + auto-remount** | a small helper that keeps the drive mounted: restarts the engine if rclone dies, re-mounts after sleep/network loss, logs why. Today a dropped mount is silent. | small |
| A2 | **Start with Windows** | a scheduled task (or shortcut in `shell:startup`) that mounts the letter at logon and retries with backoff. Makes the drive behave like a normal drive. | small |
| A3 | **Index safety net** | write `indice.json` atomically (tmp + rename), keep the last N revisions, and auto-restore from the channel backup if the file is corrupt or older than the channel copy. Also surface the `tombstones` drift seen on 2026-12-13 (toolkit index rev 386 vs app rev 410). | medium |
| A4 | **Upload resume / retry** | remember the parts already accepted for a big file (`.parteNNN`) and resume instead of restarting at offset 0. Telegram uplink is ~0.18 MB/s, so a failed 1 GB upload currently costs hours. | medium |
| A5 | **Free-space and queue reporting** | `bin\status.ps1` shows pending uploads, cache usage, and how many bytes are still queued (currently only visible in `unmount.ps1`). | small |

## B. Drive features parity with the app

| # | Feature | Notes |
|---|---|---|
| B1 | **Folder channels (sync)** | `engine\src\pastas.js` and `sync.js` are already copied: map a drive folder to its own private channel the way the app does, and keep both directions in sync. |
| B2 | **Recycle bin** | the app deletes messages outright. A toolkit-owned bin (`/_recycle`, with a retention setting and a `bin\empty-trash.ps1`) is a genuine safety improvement. |
| B3 | **File encryption (`cifra.js`)** | the engine already refuses encrypted drives on purpose. Adding a real "encrypted drive" mode would let a stolen channel be useless - it needs a passphrase prompt and a key file. |
| B4 | **One-way mirror / backup mode** | `bin\sync.ps1 -Source D:\Photos -Remote /Backup -Delete` to mirror a local tree into the drive, with a manifest and a dry-run diff. |
| B5 | **Multi-account / multi-drive** | run two Telegram accounts (or two channels) side by side: `--profile` on every command, one vault and one index per profile. |

## C. Everyday usability

| # | Feature | Notes |
|---|---|---|
| C1 | **Fix the `symlinks not supported` mount warning** | harmless today (`TROUBLESHOOTING.md`), but it is an ERROR line in every mount log. Candidates: add `--links` to the rclone args, or stop the local WebDAV listing from advertising the root as a symlink. |
| C2 | **`bin\ls.ps1` / `bin\tree.ps1`** | read the index without a mount: instant folder listing, size totals, search by name (`bin\find.ps1 -Pattern *.mkv -MinMB 700`). |
| C3 | **Progress for big copies** | a tiny tray/console progress window fed by the engine's WebDAV activity, so a 1 GB copy does not look frozen. |
| C4 | **Service-style run** | run the engine as a background service (or a hidden scheduled task) with `bin\restart.ps1`, so the drive survives logoff/logon cleanly. |
| C5 | **Automatic test artifacts cleanup** | `scripts\cleanup-selftest.ps1` exists; also purge `/_selftest` nodes and messages on every `test-roundtrip.ps1` run, and refuse to leave test data behind. |

## D. Protocol / power features

| # | Feature | Notes |
|---|---|---|
| D1 | **Rate limiting and time windows** | cap uploads (e.g. only between 01:00-07:00, max N GB/day) - useful on a metered or shared connection. |
| D2 | **Deduplication** | hash-based: if the same file already exists (index + `exists` command), register a reference instead of uploading the bytes again. |
| D3 | **Export/import the whole drive** | one command to write the index plus a manifest to disk and re-upload it later, so the drive can be rebuilt from a local copy without Telegram. |
| D4 | **Telegram-side maintenance** | find orphan messages (not in any index), expired parts, half-finished uploads; report and optionally purge them. |

## Suggested first slice

If you want one small, high-value batch: **A1 + A2 + C1 + C2** - the drive then mounts itself at
logon, survives a dropped rclone, keeps its logs clean, and can be browsed without mounting.
