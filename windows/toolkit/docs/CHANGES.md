# Changes made for this toolkit

Date: 2026-12-13. Everything below was verified on this machine, not assumed.

## Part 1 - the copy freeze (fixed)

The reason copying to `Z:` froze the desktop was an **app setting**, not a faulty drive:

* upload mode `direto` -> rclone mounted with `--vfs-cache-mode=off`, so every write blocked
  for the entire Telegram upload (~0.18 MB/s: 465 MB took 2439 s, 140 MB took 889 s);
* Explorer blocked on that volume, so Windows closed the shell (`Application Hang 1002`, 15:01:07);
* 14x `can't seek in file without --vfs-cache-mode >= writes` and non-empty `cache\tmp`
  showed writes being thrown away and retried.

Fix applied:

1. `%APPDATA%\tele2drive-public\dados\config.json`: `"modoEnvio": "direto"` -> `"cache"`.
   Exactly one token changed; `sessionEnc` / `apiHashEnc` were verified byte-identical, and a
   backup was written to `config.json.pre-cache-fix.bak`.
2. Tele2Drive restarted.

Verification:

| Before | After |
|---|---|
| mount `--vfs-cache-mode=off` | mount `--vfs-cache-mode=full --vfs-cache-max-size=12G ...` |
| 140 MB copy = 889 s | 140 MB copy = **0.15 s** |
| `Application Hang` in event log | **no new hang events** |

The 50 MB limit is also gone (WinFsp is installed, full mode is active).

## Part 2 - the toolkit on `E:`

Built `E:\automation\telegram_drive` and verified it end to end:

* reads the login the app already saved (no password prompt, nothing copied off the app profile);
* uploads through the app's own engine, from the app's own account;
* `-Register` adds a file to the drive index so it appears on `Z:` (app closed), verified by
  restarting the app and reading the file back - **SHA-256 identical** to the source.

Bugs found and fixed while building (each one was real, not theoretical):

| Bug | Fix |
|---|---|
| Encrypted field detected by testing the base64 text for `v10` | decode first, then check the bytes - the marker is inside the payload |
| GramJS logged colourised INFO lines over the JSON reply | filter `console.log` in `bridge.js` (our reply uses `stdout.write`) |
| `setLogLevel` patch disabled the app's own suppression | force level `error` instead of no-op'ing |
| GramJS update loop kept the process alive ~40 s after upload | explicit `finish()` - flush stdout, then exit |
| PowerShell 5.1 treated the engine's stderr progress as a terminating error | local `$ErrorActionPreference='Continue'` around the child process |
| `ConvertFrom-Json` choked on engine noise | parse only the JSON line containing an `ok` field |
| Editing the index while the app ran silently did nothing (and would be reverted) | `-Register` now refuses (`APP_RUNNING`) unless the app is closed |

## Test artifacts, and their removal

Self-tests created real Telegram messages and one index entry. All were removed:

* messages purged (`bridge.js purge --match "/_selftest/"`, 5 messages);
* `indice.json` cleaned of `/_selftest` (file count back to 235);
* `Z:` re-checked after a restart: no `_selftest` folder remains.

## Part 3 - keeping it traceable, and cleanly laid out (2026-12-13)

The toolkit uploads with the app's own protocol layer, so those four files are copies of an
upstream repo. That is now explicit instead of implied:

* **`engine/REPO-SOURCE.json`** pins the exact origin of `engine\src`:
  `dimzfrantic/Tele2Drive`, branch `main`, commit `398d2b1` (v0.11.1) - the same commit as the
  installed app.
* **`scripts/sync-engine.ps1`** keeps a real git checkout in `repo\` and refreshes
  `engine\src` from that commit, comparing SHA-256 hashes. `-Check` is a read-only drift test;
  `-Commit <sha>` inspects another commit without switching. It refuses to clobber a dirty
  checkout and copies nothing it cannot verify.
* **`scripts/deploy.ps1`** copies this toolkit to its target folder and never overwrites
  generated data (`engine\node_modules`, `engine\src`, `repo`, `config\settings.json`, `logs`,
  `tmp`). `-Prune` removes files in the target that the source no longer has.
* **`scripts/verify-toolkit.ps1`** moved out of `bin\` (it is maintenance, not a user entry
  point) and no longer hard-codes `E:\` - it checks whatever tree it lives in.
* Layout is now folder-wise: `bin` = things you run, `scripts` = maintenance, `lib` = shared
  code, `engine` = protocol layer, `repo` = upstream checkout, `config`/`docs`/`logs`/`tmp` =
  settings, documentation, run output, scratch.

Verified on the target machine:

| Check | Result |
|---|---|
| `bin\status.ps1` | `--vfs-cache-mode=full`, `drive: Z: mounted`, login OK (`upload mode: cache`) |
| `bin\test-connection.ps1` | signed in with the app's saved session, channel `Tele2Drive`, no password prompt |
| `bin\test-roundtrip.ps1` | 64 KB uploaded, **1/1 message present**, then cleaned up |
| `scripts\verify-toolkit.ps1` | 17 files checked, all syntax checks passed (PowerShell + Node + Python) |
| `scripts\sync-engine.ps1` | cloned `repo\` at commit `398d2b1`, all 4 engine sources identical, re-check clean |
| `scripts\cleanup-selftest.ps1` | removed the round-trip test message; index clean, `Z:\_selftest` absent |
| secret scan of the deployed toolkit | no session blob / API hash anywhere outside the app profile |

Bugs found and fixed in the new maintenance scripts while running them (each one real):

| Bug | Fix |
|---|---|
| `$MyInvocation`/`$PSScriptRoot` used inside a `param()` default is null -> `Split-Path` crash | resolve the root in the body instead |
| `"{0}^{commit}" -f $Commit` makes PowerShell's format operator throw (braces are now a placeholder) | build the ref with string concatenation |
| `git checkout`'s normal "HEAD is now at ..." on stderr aborted the script under `$ErrorActionPreference='Stop'` | run git through a wrapper that collects stderr and reports the exit code |
| the dirty-checkout guard tripped on `--no-checkout` clones (everything staged as deleted) | only refuse when the tree actually has content *and* edits |
| `cleanup-selftest.ps1` read `indice.json` as `.files` | the index is `{ app, version, rev, savedAt, nodes[], meta }` - filter `nodes[].path` |
| `verify-toolkit.ps1` hard-coded `E:\` and missed `engine\src` | takes the root from `$PSScriptRoot`, hides `node_modules`/`repo` noise |

Auth handling is unchanged and stays as designed: the login is read from
`%APPDATA%\tele2drive-public` on every run (DPAPI + Electron `safeStorage`), passed to the
engine through the child process environment, and never printed, copied to `E:` or written to a log.

## Left in place on purpose

* App setting `modoEnvio=cache` - this is the fix; do not revert it.
* `C:\Windows\Installer` (recreated earlier, needed by every MSI install).
* The app itself was only stopped/started; no binaries were modified.

---

## Part 4 - standalone mode, and the bug that hid behind a dry run (2026-12-13)

The toolkit no longer depends on the installed app. Work done and verified:

* **`docs\STANDALONE.md`** - dependency matrix (what comes from the app, what replaces it),
  the login and rclone resolution order, the bring-up sequence that must happen *before* an
  uninstall, and the post-uninstall "what still works / what stops" table.
* **`docs\MIGRATION.md`** - the exact pre-uninstall checklist, uninstall steps, post-uninstall
  verification commands, and rollback to the `.exe`.
* **`docs\ROADMAP.md`** - prioritized feature list (reliability, app parity, usability,
  protocol features) for what to build next.
* **`bin\install.ps1`** step 4 now accepts the toolkit vault, so re-installing the toolkit
  after the app is gone does not fail.
* **`lib\paths.py`** `DEFAULT_CONFIG` gained `authSource`, `dataDir`, `letter`, `cacheSizeGB`,
  `rclone`, `phpIndexUrl`, `phpDataUrl` - the keys `lib\common.ps1` already used, so
  `--write-defaults` no longer writes a settings.json that is missing them.

### The real bug: a dry run passed, every real upload died

`engine\t2d.js` -> `resolveChannel()` returned the saved channel object early when
`canalExiste()` answered, so `store.ensureChannel()` was never called. But
`TelegramStorage.peer` is assigned **only** inside `ensureChannel()`, so it stayed `null`;
`concluir()` then called `client.sendFile(null, ...)` and GramJS threw

```
Cannot use 'in' operator to search for 'className' in null
```

because its own guard is `typeof entity === "object" && "className" in entity`, and
`typeof null === "object"` (`node_modules\telegram\Utils.js:109`, `_raiseCastFail`).

Why it took a while to find: `--dry-run` returns before `sendFile`, so the dry run printed
`{"ok":true,"dryRun":true}` while every real upload failed in ~3 s. The error is also caught
by the CLI's own envelope, so `--trace-uncaught` printed no stack.

Fix: `resolveChannel()` now always derives the peer from the saved channel via
`ensureChannel(cfg.channel)` (which validates it with `channels.GetChannels` and never creates
a channel when the saved one is valid), falls back to search/create only if validation fails,
and `cmdUpload()` fails fast with code `NO_PEER` if a peer is still missing.

### Verified after the fix (real Telegram, no app involved)

| Check | Result |
|---|---|
| `scripts\selftest-standalone.ps1` | 10 checks, 0 failures (throwaway sandbox, cleaned up) |
| `bin\vault.ps1 -Verify` | signed in, `credentials came from: vault` |
| real upload without the app | `msgId 93`, 1 MiB, channel `Tele2Drive` |
| upload with `-Register` | `msgId 94`, toolkit index revision `388` |
| `bin\mount.ps1 -Letter T -AllowWhileAppRuns` | mounted, `rcloneFrom: "toolkit"`, `vendor\rclone.exe`, cache in `cache\` |
| read back from `T:` | `/ _selftest/probe5.bin` 1048576 bytes, **SHA-256 identical** to the source |
| `bin\unmount.ps1` | clean (pid file removed, no stray rclone) |

### Known cosmetic issue (not fixed yet, tracked as C1 in the roadmap)

Every toolkit mount logs one ERROR line:

```
2026/12/13 18:19:33 ERROR : symlinks not supported without the --links flag: /
```

The mount, listings, uploads and byte-exact reads all work with it present; it comes from the
local WebDAV listing of the root. It is noise in the log, not a failure.

### Two more real bugs found while verifying the cleanup path

Both were caught by actually running the cleanup, not by reading it.

| Bug | Detail | Fix |
|---|---|---|
| `purge --match` rejected | `scripts\cleanup-selftest.ps1` calls `purge --match '/_selftest/'`, but `t2d.js` only implemented `purge --ids 1,2,3`, so it failed with `engine failed: usage: purge --ids 1,2,3` and test messages were never removed. | `cmdPurge` now accepts `--match <text>` with `--limit N` and `--dry-run`, in addition to `--ids`. The dry-run path `return`s before deleting (it used to be able to fall through and delete anyway). |
| `purge` deleted nothing but reported success | `src\telegram.js` line 327 reads `if (ref && ref.type !== 'channel') return;` and our stored channel reference (`config\drive.json`) was `{id, hash, title}` with no `type`. Every `deleteMessages(ids, channel)` therefore returned immediately - the CLI printed `deleted: 2` twice for the same two messages. | channel references now carry `type: 'channel'` (both branches of `resolveChannel`), and `cmdPurge` normalises the ref with `{...channel, type: 'channel'}` before deleting. |

Verified afterwards with a fresh message: dry run `wouldDelete:1` -> real run `deleted:1` -> dry run `wouldDelete:0`. Before the fix the last dry run kept reporting the same ids forever.
