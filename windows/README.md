<p align="center">
  <img src="assets/icon.png" width="128" alt="TeleDrive icon">
</p>

<h1 align="center">TeleDrive</h1>

<p align="center">
  <b>Turn Telegram into an unlimited drive on Windows.</b><br>
  A drive letter in File Explorer (e.g. <code>T:</code>) with everything stored in a private channel of your own Telegram account.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/version-1.0.008%20beta-2AABEE?style=for-the-badge" alt="Version 1.0.008 beta">
  <img src="https://img.shields.io/badge/Windows-10%20%7C%2011-2B2B2B?style=for-the-badge&logo=windows" alt="Windows 10 and 11">
  <img src="https://img.shields.io/badge/UI-English-3DFF9A?style=for-the-badge" alt="English UI">
</p>

> [!IMPORTANT]
> **This is an unofficial English fork.** TeleDrive is a modified copy of
> [Xerife TeleDisco](https://github.com/XerifeTech-code/xerife-teledisco) by **Xerife Tech**,
> translated to English and rebranded. All credit for the original program goes to Xerife Tech.
> This fork is not affiliated with Xerife Tech or with Telegram.

> [!WARNING]
> **Beta: test it with files you can afford to lose.** The program may still have bugs nobody has
> found yet. Do not put family photos, personal documents or the only copy of anything in here.
> Keep anything irreplaceable somewhere else too.

---

## What it is

TeleDrive mounts Telegram as a **disk drive** on Windows. After signing in, a drive letter
appears in File Explorer, just like a USB stick: you copy, open, rename and delete files normally.
Behind the scenes each file becomes a message in a private channel named **TeleDrive**, created
automatically in your own account.

Telegram does not limit how much you store in total, only the size of a single file (2 GB).
TeleDrive splits larger files into parts automatically, so from your side it is **unlimited
space with no file-size limit**.

## Download

| File | What it is |
|---|---|
| [**TeleDrive-Public-0.0.9-setup.exe**](../../releases/latest/download/TeleDrive-Public-0.0.9-setup.exe) | Installs with a shortcut, starts with Windows and installs WinFsp |
| [**TeleDrive-Public-0.0.9-portable.exe**](../../releases/latest/download/TeleDrive-Public-0.0.9-portable.exe) | Runs without installing; keeps data in the `TeleDrive-dados` folder next to the .exe |

Both builds ship **without a Telegram app key**: on first run you paste your own `api_id`/`api_hash`
from [my.telegram.org](https://my.telegram.org) (*API development tools*) — see
[Telegram app key](#telegram-app-key-api_id--api_hash) below.

Requirements: Windows 10 or 11 (64-bit) and a Telegram account. If Windows shows "Windows protected
your PC", click **More info › Run anyway** (the program has no paid code-signing certificate).

## Features

- **Easy sign-in:** QR code (default) or phone number, with two-step verification support.
- **Saved login:** signs in by itself on start and after a reboot; without internet it keeps
  retrying instead of losing the session.
- **Drive in File Explorer:** drive letter of your choice, mounted automatically.
- **Direct upload, no filling up C:** files copied to the drive go straight to Telegram with no
  temporary copy and no disk cache. It can be slower, but it uses no local space. If you prefer
  the fast copy (and direct editing of files), turn on **Options › Cache on disk** and pick the
  cache size and folder, including on another disk.
- **Optional encryption:** enable it in Options and every file is encrypted on your PC (AES-256)
  before it goes to Telegram. Only a scrambled file with a random name remains there — nobody can
  open it, not even Telegram itself. It only opens through TeleDrive, with your account and your
  password. Off by default.
- **Sync schedule:** every 5 minutes up to once a day, or daily at a time you choose.
- **Files of any size:** split into parts of up to 2 GB without you noticing.
- **Move, rename and copy without re-uploading anything:** only the index changes.
- **Import what is already in Telegram:** pull files from Saved Messages, groups and channels,
  organised into Photos, Videos, Music, Documents, Programs, Archives and Other, using no extra
  space.
- **Folders = private channels:** each folder created on the drive becomes a private channel, and
  each private channel created on your phone becomes a folder. Works both ways, renaming included.
- **Several computers:** sign in with the same account on another PC and the drive looks the same;
  changes are merged instead of one PC overwriting the other.
- **Fast icons and thumbnails:** a load cache (size of your choice, from off up to 10 GB) plus
  background pre-loading of thumbnails for photos, videos, PDFs, documents and program icons.
- **System tray:** closing the window does not unmount anything; the app keeps running quietly.
- **Update notice:** at most once an hour the app asks GitHub whether a newer release exists and shows a
  banner with a link to it. Nothing is downloaded or installed automatically.
- **Log file** (`registro.log` inside the data folder) for troubleshooting.

## How it works

```
Windows Explorer ──► T: (WinFsp + rclone; direct upload, no disk cache)
                          │ WebDAV on 127.0.0.1 (random port + token)
                          ▼
                 built-in server (src/webdav.js)
                   │ index: folders/files → messages   (src/index-store.js)
                   ▼
                 Telegram — private channel "TeleDrive"   (src/telegram.js, GramJS/MTProto)
```

- Every file becomes a message (document) in the private channel; anything above 1.9 GB is split
  into parts.
- **Streaming upload:** the bytes Windows copies are sent to Telegram in 512 KB chunks, several at
  a time, with no temporary file. A file only enters the index after Telegram confirms it.
- **Encryption (optional):** AES-256-CTR per file with a random master key. The index only holds
  that key "wrapped" by your password (scrypt + AES-256-GCM); on the PC it is protected by Windows
  (DPAPI). CTR mode allows opening any slice (video, thumbnail) without downloading the whole file.
- The **index** lives in `dados\indice.json` and also in the channel (a pinned message). On a new
  PC the app finds the channel and restores the index; with two PCs the indexes are merged
  three-way.
- Reads happen on demand: opening a video does not download the whole file. For icons and
  thumbnails only the start of the file is read (and the icon section of `.exe` files).
- The local server only accepts connections from `127.0.0.1` with a token regenerated on every
  mount.

## Telegram app key (api_id / api_hash)

TeleDrive talks to the **official Telegram API** through [GramJS](https://github.com/gram-js/gramjs),
the same public API Telegram offers to developers who build their own clients. To use it, an
application has to be registered at [my.telegram.org](https://my.telegram.org) (*API development
tools*), which hands out two values:

| Value | What it is |
|---|---|
| `api_id` | number that identifies the application to Telegram |
| `api_hash` | secret code that goes with the `api_id` |

There are two ways to supply a key:

1. **Built in** — `src/chave-api.dat` is baked into the build, so whoever installs it only has to
   sign in. This is how the personal build works.
2. **Your own** — *Options › Telegram app key › Use my own api_id and api_hash*. The **public**
   build ships without a key, so it opens on this form. The hash is stored in `config.json`
   encrypted with Windows DPAPI and is never shown again after saving. Changing the key signs the
   user out, because the session belongs to the old `api_id`.

**Why the key is not in this repository:** the API terms require every developer to keep their
`api_hash` secret. If it were public, anyone could use it in other programs, and abuse could get
the key blocked. `src/chave-api.dat` is therefore gitignored, and so is `.apikey.txt`. If you build
from source, register your own application and write your key:

```bash
node build/definir-chave.js <api_id> <api_hash>
```

Never use the keys of official Telegram clients (Android, iPhone, Desktop): it is against the terms
and can get accounts blocked.

> TeleDrive uses the official API but is not made by or affiliated with Telegram.

## FAQ

**Is it official? Is it safe for my account?** It uses the official Telegram API with its own key,
registered at Telegram's developer portal. It is not a Telegram app, but it connects the way
Telegram allows and documents.

**Is it free?** Yes. The space comes from your own Telegram account, which is free. No Premium
needed.

**Can anyone else see my files?** No. They live in private channels of your account with no public
link. The program has no server of its own.

**If I uninstall it, do I lose my files?** No. Everything stays in your Telegram; install it again,
sign in with the same account and the drive comes back.

**What is it not good for?** Files that change all the time (databases, an installed game). Use it
to store and read: photos, videos, documents, installers, courses and backups.

**Why did copying get slower?** Since 0.10 the copy goes **straight** to Telegram without passing
through a cache on C:. The Windows progress bar shows the real upload speed. If you prefer the fast
copy, choose **Options › Cache on disk**.

**What if I forget the encryption password?** Encrypted files cannot be recovered by anyone.
That is why it is optional and off by default. Write the password down somewhere safe.

**Is WinFsp required?** It ships with the installer. Without it the app falls back to the native
Windows mode, limited to 50 MB per file.

## Build from source

Requires **Node.js 20+** and Windows.

```bash
git clone https://github.com/headhuntrr/tele2drive.git
cd tele2drive
npm install
```

1. **Telegram app key:** create an app at [my.telegram.org](https://my.telegram.org) → *API
   development tools* and store your `api_id`/`api_hash` (written encrypted to
   `src/chave-api.dat`, which is not in the repository):
   ```bash
   node build/definir-chave.js <api_id> <api_hash>
   ```
2. **Support binaries** in `vendor/` (not in the repository, they are binaries):
   - `vendor/rclone.exe` — [rclone for Windows 64-bit](https://rclone.org/downloads/) (MIT)
   - `vendor/winfsp.msi` — [WinFsp 2.x](https://github.com/winfsp/winfsp/releases) (GPLv3 with
     FLOSS exception)
3. Run and build:
   - `rodar.bat` — open in development mode
   - `npm test` — test suites (the real drive test needs WinFsp installed)
   - `npm run dist:personal` — installer + portable into `dist\` (app key embedded)
   - `npm run dist:public` — installer + portable into `dist-public\` (no app key; the user enters
     their own)
   - `npm run dist` — both

Helper scripts:

| Command | What it does |
|---|---|
| `node build/verify-asar.js [--public]` | checks a packaged bundle: English UI, categories, key present (personal) or absent (public) |
| `node build/check-wiring.js` | every element id used by the renderer exists in the HTML |
| `node build/verify-login-flow.js` | drives the login screen in Electron |
| `npm run clean` | removes electron-builder/NSIS staging left in `%TEMP%` (`-- --all` also removes `dist\win-unpacked`) |
| `python3 build/gerar-icone-tele2drive.py` | regenerates `assets/icon.png` and `assets/icon.ico` |

Build notes, the differences against upstream and the known limitations are in
[PROJECT-NOTES.md](PROJECT-NOTES.md).

## Project structure

| Folder / file | What it is |
|---|---|
| `main.js`, `preload.js` | Electron main process, tray and the safe bridge to the UI |
| `renderer/` | interface (HTML, CSS, JS) |
| `src/engine.js` | ties everything together: login, index, server, mount, sync |
| `src/upload.js` | the shared upload path: part split, captions, encryption, folder channel |
| `src/telegram.js` | Telegram connection (GramJS), chunked upload/download, preview cache |
| `src/webdav.js` | local WebDAV server the drive talks to |
| `src/index-store.js` | index of folders and files |
| `src/mount.js` | mounting with rclone + WinFsp (or `net use`) |
| `src/sync.js`, `src/pastas.js` | conversation sync and folders = private channels |
| `src/previas.js`, `src/miniaturas.js` | load cache and icon/thumbnail pre-loader |
| `src/cifra.js` | optional file encryption (password key vault, AES-256) |
| `src/chave-api.js` | reads/writes the embedded Telegram app key |
| `test/` | automated tests (`npm test`) |
| `build/` | icon generator, installer script (WinFsp), key writer, verification helpers |

Important code rule: never use `fs.*Sync` on drive letters inside the main process. It serves the
drive's files itself, and a synchronous call freezes everything. Use `fs.promises`.

## Security and privacy

- **Everyone uses their own account.** Channel, index and session stay on the machine and account
  of whoever is using it.
- **Session encrypted by Windows** (DPAPI, through Electron's `safeStorage`), with a backup copy of
  the config file. Lost the PC? End the session on your phone under Settings › Devices.
- **Optional file encryption** with your own password: not even Telegram can open the contents.
- **The program never asks for your account password**, only the Telegram code or the two-step
  password if you have one.
- **No telemetry**, no third-party server in the middle: your PC talks straight to Telegram.
- **Beta:** TeleDrive is still being tested. Do not use it as the only place for important files.
  Telegram was not designed as a backup service either: keep a copy of anything irreplaceable in
  more than one place.

## License and credits

Free to use personally and at work; see [LICENSE](LICENSE) (English) and the original
[LICENCA.txt](LICENCA.txt) (Portuguese, authoritative). Not affiliated with Telegram.

Original program **Xerife TeleDisco** © 2026 **Xerife Tech** ·
[youtube.com/@xerifetech](https://www.youtube.com/@xerifetech) ·
[github.com/XerifeTech-code/xerife-teledisco](https://github.com/XerifeTech-code/xerife-teledisco)

English fork and rebrand lineage: **dimzfrantic → headhuntrr** (as credited in the app footer).

This repository: [github.com/alok0248/teledrive-windows](https://github.com/alok0248/teledrive-windows).

Built with [Electron](https://www.electronjs.org/), [GramJS](https://github.com/gram-js/gramjs)
(MIT), [rclone](https://rclone.org/) (MIT) and [WinFsp](https://winfsp.dev/) (GPLv3 with FLOSS
exception; see `vendor/LICENSE-winfsp.txt`).
