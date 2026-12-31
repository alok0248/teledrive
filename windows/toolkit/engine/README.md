# engine

The Telegram protocol layer this toolkit uploads with. It is **the app's own code**, not a
re-implementation, so an upload from here is indistinguishable from one the app made.

```
engine\
├── bridge.js            CLI wrapper we wrote        (whoami / upload / exists / purge)
├── package.json         engine deps                 (telegram, big-integer)
├── package-lock.json    pinned dep versions
├── REPO-SOURCE.json     which upstream commit engine\src came from
├── src\                 copies of the app's source  (do not hand-edit; see below)
│   ├── telegram.js      TelegramClient, channel discovery, uploads
│   ├── index-store.js   the drive index (indice.json) format
│   ├── previas.js       preview cache
│   └── cifra.js         encryption helpers
└── node_modules\        installed by bin\install.ps1
```

## Where `src\` comes from

`REPO-SOURCE.json` pins the exact commit. `repo\` (created by `scripts\sync-engine.ps1`) holds
a full git checkout of the upstream repo so the sources can be traced and refreshed:

```powershell
# read-only: are engine\src\* still identical to the pinned commit?
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\sync-engine.ps1 -Check

# clone repo\ if needed, go to the pinned commit, refresh engine\src\, verify hashes
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\sync-engine.ps1

# compare with a newer commit without copying anything yet
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\sync-engine.ps1 -Check -Commit <sha>
```

Rule: **edit `bridge.js` freely, never hand-edit `src\`.** If a source file needs a change,
make it upstream, push, then re-run the sync so the pin stays meaningful.
`webdav.js`, `mount.js`, `sync.js` and `pastas.js` are intentionally not copied - they belong
to the app's local WebDAV server and drive mounting (see `..\docs\ARCHITECTURE.md`).
