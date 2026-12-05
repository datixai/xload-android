<p align="center"><img src="icon-512.png" width="96" alt="Xload logo"></p>

# Xload for Android

Free, open source download manager for Android, built for slow and unstable internet. It downloads each file over many connections at the same time and resumes exactly where it stopped, even after the phone restarts.

**[Developed by Datix AI](https://datixai.com)**

## Features

- **Many connections per file** (up to 16), with dynamic splitting so no connection sits idle
- **Pause and resume** at any time, even after the app is closed or the phone restarts
- **Share to Xload**: in Chrome or any app, tap Share on a link and pick Xload. Download links can also be opened with Xload
- **Live progress**: downloaded / total, speed, time left, and every connection with its own progress
- **Keeps going in the background** with a notification and a Pause all button
- **Safe for huge files**: data is forced to storage every 2 seconds, the server file version is checked on resume, every byte range is checked, free space is checked first
- **Queue**: choose how many files download at the same time, add links to download later
- **Wi-Fi only** option and a **speed limit**
- **Auto retry** every minute when the internet drops
- Files are saved to **Downloads/Xload**
- No ads, no pop-ups, no tracking, no paid version

## Install

1. On your phone, open the [Releases page](https://github.com/datixai/xload-android/releases) and download `Xload-android-<version>.apk`.
2. Open the file and allow installing from your browser when Android asks.
3. Open Xload. Allow notifications so you can see download progress.

Needs Android 10 or newer.

## Use it

- Tap **+** and paste a link (a copied link is filled in for you), or
- In your browser, long-press a download link, choose **Share link**, then **Xload**.

## Build it yourself

Needs JDK 17 and the Android SDK (or Android Studio):

```sh
gradle assembleRelease
```

Every push is built automatically by GitHub Actions (see `.github/workflows/build.yml`), and tagged versions are published on the Releases page.

## How it works

1. Xload asks the server for the file size and whether it allows byte ranges.
2. The file is created in Downloads/Xload and split into parts, one per connection.
3. Each connection downloads its own byte range and writes it straight into its place in the file.
4. When a connection finishes early, the largest unfinished part is split and a new connection takes half.
5. Progress that is confirmed on storage is saved, so after a crash Xload continues from the last confirmed byte.

## Xload on every platform

| Platform | Repository | Download |
|---|---|---|
| Windows 10 and 11 | [datixai/xload](https://github.com/datixai/xload) | Xload.exe |
| macOS (Apple Silicon) | [datixai/xload-mac](https://github.com/datixai/xload-mac) | Xload-mac.dmg |
| Linux (Ubuntu, Debian, Mint, Fedora, Arch...) | [datixai/xload-linux](https://github.com/datixai/xload-linux) | .deb or .tar.gz |
| Android 10 and newer | [datixai/xload-android](https://github.com/datixai/xload-android) | Xload.apk |

All versions are free and open source (MIT licence): no ads, no pop-ups, no tracking, no paid version.

---

**[Developed by Datix AI](https://datixai.com)**. Free and open source under the [MIT licence](LICENSE).
