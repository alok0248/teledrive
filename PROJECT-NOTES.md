# Tele2Drive — English rebuild notes

Personal fork of [XerifeTech-code/xerife-teledisco](https://github.com/XerifeTech-code/xerife-teledisco)
v0.10.0: translated to English, renamed to **Tele2Drive**, new theme/layout/icon, no YouTube links,
and a built-in form for using your own Telegram app key.

Upstream is kept as the `upstream` remote (branch `upstream/main`) so updates can be rebased in.

## Build

Requires Node 20+ and Windows. On this machine the caches must live off the system drive (C: is
nearly full):

```bash
export npm_config_cache="E:/Hermes/data/cache/npm"
export ELECTRON_CACHE="E:/Hermes/data/cache/electron"
export electron_config_cache="E:/Hermes/data/cache/electron"
export ELECTRON_BUILDER_CACHE="E:/Hermes/data/cache/electron-builder"
npm install
node node_modules/electron/install.js   # if the electron binary is missing
npm test
npx electron-builder --win nsis portable
```

Two variants are built from the same tree. Only one thing differs: whether the Telegram app key
(`src/chave-api.dat`) is bundled.

| | Personal | Public |
|---|---|---|
| command | `npm run dist:personal` | `npm run dist:public` |
| config | `package.json` → `build` | `build/public.config.js` |
| output | `dist/` | `dist-public/` |
| app key | embedded, works out of the box | **not** embedded, user pastes their own in Options |
| productName | Tele2Drive | Tele2Drive Public |
| appId | com.headhuntrr.tele2drive | com.headhuntrr.tele2drive.public |
| artifacts | `Tele2Drive-0.10.0-setup.exe` / `-portable.exe` | `Tele2Drive-Public-0.10.0-setup.exe` / `-portable.exe` |

`npm run dist` builds both. Different productName/appId means both can be installed side by side
(separate folders, shortcuts and uninstall entries).

Artifacts:
- `dist/Tele2Drive-0.10.0-setup.exe` — NSIS installer, also installs WinFsp
- `dist/Tele2Drive-0.10.0-portable.exe`
- `dist-public/Tele2Drive-Public-0.10.0-setup.exe`
- `dist-public/Tele2Drive-Public-0.10.0-portable.exe`

Helpers:
- `npm run clean` — removes electron-builder/NSIS staging left in `%TEMP%` (`ns*.tmp`, `t-XXXXXX`);
  `npm run clean -- --all` also removes `dist\win-unpacked`. It is chained at the end of
  `npm run dist`, and skips locked entries (a portable copy running from `%TEMP%` locks its own).
- `node build/verify-asar.js [--public]` — checks a packaged bundle: English UI, categories, and
  that the key is present (personal) or absent (public)
- `node build/check-wiring.js` — every element id used by the renderer exists in the HTML
- `python3 build/gerar-icone-tele2drive.py` — regenerates `assets/icon.png` and `assets/icon.ico`

## App key (Telegram api_id / api_hash)

`src/chave-api.dat` is gitignored and is not in upstream. It is written from `.apikey.txt`
(two lines: api_id, api_hash) with `node build/definir-chave.js <api_id> <api_hash>`.

Two ways to supply a key at runtime:
1. Built-in key: `src/chave-api.dat`, baked into the build (what this build uses).
2. User key: Options → *Telegram app key* → *Use my own api_id and api_hash*. The public build has
   no built-in key, so it starts on this path and the form opens by itself. Stored in
   `config.json` with `apiHash` encrypted by Windows DPAPI; the hash is never shown again after
   saving. Changing the key signs the user out, because the session belongs to the old api_id.

`engine._api()` prefers the user key and falls back to the built-in one.

## What changed vs upstream

- **English everywhere**: UI, log lines, error messages, installer `DetailPrint`, build metadata.
- **Rename**: `productName`/`shortcutName` Tele2Drive, `appId` `com.headhuntrr.tele2drive`,
  portable data folder `Tele2Drive-dados`, cache folder `Tele2Drive-cache`, drive label and WebDAV
  root name `Tele2Drive`, `deviceModel` shown in Telegram → Tele2Drive.
- **Theme + layout**: Telegram-blue palette (`#2aabee` family) and a top navigation bar instead of
  the left sidebar. Footer carries the credit.
- **Icon**: generated from `build/gerar-icone-tele2drive.py` (drive body + upload badge, 16–256 px ICO).
- **No YouTube**: the footer links, the `abrirLink` IPC channel and the "open YouTube when the
  window is closed" behaviour are all gone.
- **App key form**: see above.
- **Category folders**: `Fotos→Photos`, `Vídeos→Videos`, `Músicas→Music`, `Documentos→Documents`,
  `Programas→Programs`, `Compactados→Archives`, `Outros→Other`, plus an idempotent index-only
  migration (`migrarCategorias`) that runs at startup.
- **Phone login** no longer assumes Brazil: the old code injected `+55` and validated DDD lengths.
- Tests updated for the new strings, plus a migration/idempotency test.

## Intentionally NOT changed

- `CHANNEL_TITLE` is now `Tele2Drive` (the channel is created with this name at first login), but
  `CHANNEL_MARK = '#teledisco-v1'` stays: it is the marker used to find the channel again. Changing
  it makes the app create a second channel and ignore the existing one.
- `app: 'xerife-teledisco'` inside the index JSON stays as-is: nothing reads it, and keeping it
  keeps the index format identical to upstream.
- The XOR key in `src/chave-api.js` stays as-is (it obfuscates the embedded key file).
- "Based on Xerife TeleDisco" credit stays in the footer, per LICENCA.txt.

## Repository

Source mirror: <https://github.com/alok0248/teledrive> (public).

The GitHub upload/release scripts were removed on purpose: this project is source-first and does
**not** upload build artifacts. The in-app update notice only *reads*
`api.github.com/repos/alok0248/teledrive/releases/latest` to tell the user when a newer release
exists; nothing is ever pushed by the app or by the build. `electron-builder` always runs with
`--publish never`.

Sensitive files (`chave-api.dat`, `.apikey.txt`, `src/api_pass.txt`, `dados/`, `config.json`,
`registro.log`, `dist/`, `dist-public/`) stay gitignored and must never be committed.

Docs are English-only now: `README.md` is the Tele2Drive README, `LICENSE` is the English version
of the terms, `LICENCA.txt` is the original Portuguese text (authoritative). The Portuguese
`LEIA-ME.md` and the upstream screenshots in `docs/imagens/` were removed — they showed the old
Portuguese sidebar UI.

## Update notice

`src/atualizacao.js` asks `api.github.com/repos/alok0248/teledrive/releases/latest` whether a
newer release exists and the renderer shows a banner with a link to it. At most once a day
(`config.atualizacao.checadoEm`); a failed attempt still counts as an attempt, so an offline or
rate-limited machine does not hammer the API. "Skip this version" stores `config.atualizacaoIgnorada`
and the banner stays away until something newer appears.

It is deliberately **not** `electron-updater`:

- the portable build has no install location, so it cannot update itself — a real auto-updater
  would silently only ever work for the installer build;
- the NSIS target here is `oneClick: false` + `allowToChangeInstallationDirectory: true`, which
  electron-updater supports worst;
- with no code-signing certificate an interrupted self-update is worse than no self-update: the
  user is left with a half-written install and there is no telemetry to notice it.

Consequences worth remembering: nothing downloads automatically, so a release only reaches people
who click the banner. And a build from before this feature has no check at all — 0.10.0 users will
never see a banner, they have to download once by hand.

`abrirAtualizacao` refuses any URL that is not `https://github.com/<REPO>/releases/...`.

Tests: `test/test-atualizacao.js` (comparison, cache interval, skip logic, fetch contract — offline)
and `build/verify-update-banner.js` (real renderer in a hidden Electron window: banner hidden/shown,
download click, skip click).

## Known limitations

- WinFsp must be installed for the drive to accept files over 50 MB. The installer bundles
  `vendor/winfsp.msi`; in dev mode the app offers an "Install WinFsp" button. Without it the app
  falls back to `net use`, which needs an interactive credential prompt.
- `test/test-drive.js` needs WinFsp installed; the other five suites run offline.
- No code-signing certificate: SmartScreen warns only for files that carry a Mark-of-the-Web, so a
  locally built installer shows no warning — one copied from the internet will.
- Vendor binaries (`vendor/rclone.exe` 1.76.0, `vendor/winfsp.msi` 2.2.26323) are gitignored and
  must be downloaded again on a fresh clone.
- The embedded key stays extractable from the .exe (XOR obfuscation). If this build is ever shared,
  build a variant without `src/chave-api.dat` so each user must enter their own key.
