# TeleDrive for Android

Turn Telegram into a personal cloud drive on Android. Files are stored as messages in a
private Telegram channel, while the app exposes them through a local drive UI, FTP / SMB
sharing, a system DocumentsProvider ("external drive") and a backup/sync engine.

## Features

- **Files tab** – browse local storage, the Telegram drive and mounted remote drives.
- **Mounts** – add FTP/SMB remote profiles and expose them in the system file picker.
- **Share** – run FTP (default port 2121) and SMB servers on Wi-Fi/LAN with per-user
  accounts and folder visibility flags.
- **Status** – service overview, active sessions/profiles, nearby devices and recent
  activity log.
- **Settings** – light/dark theme, Telegram API credentials, QR account linking,
  background operation, backup folders with conflict handling, and resumable upload
  transfers.

## Requirements

- Android 8.0 (API 26) or newer
- A Telegram account and your own `api_id` / `api_hash` from
  [my.telegram.org](https://my.telegram.org)

## Build

```bat
gradlew.bat assembleRelease
```

For a signed release build create `keystore.properties` in this folder (not tracked):

```properties
storeFile=teledrive.jks
storePassword=...
keyAlias=...
keyPassword=...
```

The APK is written to `app\build\outputs\apk\release\app-release.apk`.
`build-apk.bat` wraps the same command.

## Project layout

```
app\src\main\java\com\teledrive\android\        UI, service, VFS, sync, upload queue, provider
app\src\main\java\com\teledrive\android\core\   MTProto client, FTP/SMB servers, auth, VFS router
app\libs\                                        bundled jars (MTProto crypto, SMB, QR)
app\src\main\res\                                theme, strings, launcher icon
```

## License

See the project root license terms. Telegram is a trademark of Telegram FZ-LLC; this app
is not affiliated with Telegram.
