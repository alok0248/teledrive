# Licensing and provenance

## Where the code in this toolkit came from

| Path | Origin | Notes |
|---|---|---|
| `engine\src\telegram.js` | Tele2Drive | copied unmodified |
| `engine\src\index-store.js` | Tele2Drive | copied unmodified |
| `engine\src\previas.js` | Tele2Drive | copied unmodified |
| `engine\src\cifra.js` | Tele2Drive | copied unmodified |
| `engine\bridge.js` | written for this toolkit | CLI wrapper |
| `bin\*`, `lib\*` | written for this toolkit | PowerShell + Python wrappers |
| `engine\node_modules\*` | npm | `telegram` (GramJS) + `big-integer` |

Upstream: <https://github.com/dimzfrantic/Tele2Drive>
Revision used: `398d2b1af6ad614797206bf064de8a1151c23701` (2026-12-10),
version 0.11.1 - the same commit as the installed app (`Tele2Drive Public` 0.11.1).

The pin lives in `..\engine\REPO-SOURCE.json` (machine-readable: repo, branch, commit, file
list) and is enforced by `scripts\sync-engine.ps1`, which keeps a git checkout in `repo\` and
verifies these four files by SHA-256 before and after copying them.

Tele2Drive is itself an English fork of **Xerife TeleDisco** by Xerife Tech, distributed
under the same terms. Both licence texts are kept next to this file:

* `LICENSE-Tele2Drive.txt` - the fork's licence
* `LICENSE-Tele2Drive-ptBR.txt` - the original Portuguese licence
* `UPSTREAM-README.md` - the upstream readme, for reference

Read those before redistributing this folder. Copying the four source files above is what
lets this toolkit speak the drive's own protocol; nothing in the installed application was
modified.

## Secrets

No credential is stored in this folder.

* The Telegram login is read from `%APPDATA%\tele2drive-public` on every run and handed to
  the engine through the environment of a short-lived child process.
* `logs\*.json` contain message ids and local paths - no tokens.
* If you share this folder, you are sharing code, not an account.
