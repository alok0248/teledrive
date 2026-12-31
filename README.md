# TeleDrive

Telegram as a drive and S3-compatible storage.

One repository for all three apps (same version, same GitHub release update channel):

- `windows/` — TeleDrive for Windows (Electron). Drive mount, FTP/network access, S3 gateway.
- `android/` — TeleDrive for Android (APK). Files/Mounts, FTP/SMB sharing, S3 server.
- `unix/` — TeleDrive S3 gateway for Linux/macOS (Ubuntu, Debian, ...) using Node.js + rclone.

## Downloads and updates

Every release is published on the [Releases page](https://github.com/alok0248/teledrive/releases) with tag `vX.Y.Z`:

- `TeleDrive-Public-<version>-setup.exe` / `-portable.exe` — Windows. The installer installs over the previous version; settings and files stay.
- `TeleDrive-Android-<version>.apk` — Android. Installs over the previous version; settings and linked accounts stay.
- `TeleDrive-Unix-<version>.tar.gz` — Unix gateway package (update with `unix/update.sh`).

All three check `https://api.github.com/repos/alok0248/teledrive/releases/latest` and ask before installing:

- Windows: Options → Check for updates (or the update banner) → **Update now**. It downloads the installer and runs it.
- Android: Settings → About → Check for updates (also checked when the app starts) → **Update**. It downloads the APK and opens the system installer.
- Unix: `./teledrive-s3.sh` reports available updates; `./update.sh` asks, downloads and installs over the current `unix/` folder.

## Building

- Windows: `cd windows && npm install && npm run dist:public` (place `rclone.exe` in `windows/vendor/`; output in `windows/dist-public/`).
- Android: `cd android && ./gradlew assembleRelease` (APK in `android/app/build/outputs/apk/release/`; release signing reads `android/keystore.properties`).
- Unix: `cd unix && bash install.sh` (downloads rclone, installs Node dependencies; optional `sudo ./install-service.sh` for systemd).
