# Architecture

## Why the app's own engine is reused

The drive is not a plain WebDAV share: files are Telegram messages in a private channel,
and the drive's view of them lives in an index (`indice.json`). Sending a file "by hand"
would create messages the app cannot attribute, so the toolkit does the opposite - it runs
the app's own protocol layer:

```
engine\src\telegram.js      TelegramClient, uploads, channel discovery   (copied from the app)
engine\src\index-store.js   the drive index format                       (copied from the app)
engine\src\previas.js       preview cache                                (dependency)
engine\src\cifra.js         file encryption helpers                      (dependency)
engine\bridge.js            CLI wrapper: whoami / upload / exists / purge
```

`engine\src\webdav.js`, `mount.js`, `sync.js`, `pastas.js` were deliberately **not** copied:
they belong to the app's local WebDAV server and drive mounting, which the toolkit does not
need. `webdav.js` depends only on `index-store.js`, so the protocol layer stands alone.

Consequence: an upload from this toolkit is indistinguishable from one made by the app -
same channel, same `apiId`, same 512 KB chunks, same folder-emoji captions.

## The upload path

```
local file
  └── bridge.js reads it in 512 KB chunks (UP_PARTE)
        └── TelegramStorage.novoEnvio()  -> upload.SaveFilePart / SaveBigFilePart
              └── sendFile() as a document with a caption:  "<folder emoji> /path (part 1/3)"
```

* A **1.9 GB** limit per part (`PART_SIZE`) keeps us below Telegram's 2 GB per-message cap.
  Larger files are split and named `name.parte001`, `name.parte002`, ... - the app's own
  convention, which it recognises when reading such a file back.
* Chunk size (512 KB) and the parallel-send count (6) are the app's values.
* Captions matter: `pastas.js` and `webdav.js` parse them. The toolkit reproduces them
  byte for byte, including the leading folder emoji.

## The drive index, and why `-Register` needs the app closed

`indice.json` maps drive paths to message ids:

```json
{ "path": "/Movies/movie.mkv", "type": "file", "size": 1234,
  "parts": [ { "msgId": 66, "size": 1234 } ] }
```

The mounted drive does **not** read this file on demand - the running app loads it into
memory and serves `Z:` from there, rewriting the file periodically. Therefore:

* writing to `indice.json` while the app runs is pointless at best and is silently reverted;
* `-Register` refuses to run while the app is up, and says so;
* after registering and restarting the app, the file appears on `Z:` (verified: a registered
  200 KB file was readable on `Z:` with a **matching SHA-256**).

Without `-Register` the upload still fully succeeds - it just stays channel-only, i.e. it is
invisible to the app's index until the app imports it (the app can adopt such messages, see
below).

## How the app treats a channel-only upload

`src\pastas.js` imports media found in folder channels. For a message whose caption starts
with the folder emoji it re-parses the original path:

```js
if (legenda.startsWith('📁 ')) {
  const orig = norm(legenda.slice(2).trim());
  const rel  = orig.split('/').slice(2).join('/');   // first two segments are dropped
  ...
}
```

So a channel-only upload is eventually adopted **for a path under a channel-mapped
folder**; a path with no channel behind it simply has nowhere to be imported to. That is the
price of not running the app, and the reason `-Register` exists.

## Keeping `engine\src` honest

Because those four files are copies, they are pinned - `engine\REPO-SOURCE.json` records the
upstream commit and the file list, and `scripts\sync-engine.ps1` keeps a real git checkout in
`repo\` so the copies can always be traced back:

```powershell
scripts\sync-engine.ps1 -Check      # compare engine\src with the pin (no network, no writes)
scripts\sync-engine.ps1             # clone/refresh repo\ and re-copy the pinned files
scripts\sync-engine.ps1 -Check -Commit <sha>   # look at a newer commit before switching
```

Rule of thumb: **`bridge.js` is ours and can be edited freely; `src\` is theirs and must not be
hand-edited.** Fix an upstream file upstream, push it, then re-run the sync with the new commit
so the pin stays meaningful.

## Layout note

`repo\` (the checkout) and `engine\src\` (the copied files) are both generated. The source of
truth for this toolkit lives in the workspace (`staging\telegram_drive`) and is copied to the
target with `scripts\deploy.ps1`, which never overwrites generated folders.

## Verified facts (2026-12-13)

| Behaviour | Evidence |
|---|---|
| Login read from the app profile, no prompt | `bin\status.ps1` / `bin\test-connection.ps1` |
| Same account as the app | `whoami` returned the app's account |
| Upload + message present | `bin\test-roundtrip.ps1` -> `1/1 message(s) present` |
| `-Register` visible on `Z:` after restart | `/ _selftest/registered.bin`, 204800 bytes |
| Byte-identical copy back from the drive | SHA-256 equal |
| Refuses encrypted drives | guard in `bridge.js` (`ENCRYPTED_DRIVE`) |
| Refuses to clobber a running app's index | guard in `bridge.js` (`APP_RUNNING`) |
