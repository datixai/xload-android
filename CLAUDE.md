# Xload for Android (Datix AI)

Context file for Claude on any PC. Read this first. Update "Status", "Next steps" and the "Progress log" at the end of every work session.

## What the project is
Native Android version (Kotlin, Jetpack Compose) of Xload, the free multi-connection download manager.
Part of the Xload family: Windows (datixai/xload), Mac (datixai/xload-mac), Linux (datixai/xload-linux), Android (this). Own Datix AI product, free and open source (MIT), public on GitHub.

## Status (2026-12-06)
- Done: engine (segments, dynamic split, If-Range and ETag checks, Content-Range checks, fsync every 2 s with saved = confirmed bytes, free space check, auto retry), queue, Wi-Fi only, speed limit, foreground service with notification, share and open-with intents, Compose UI with details per connection, credit link to datixai.com.
- Built only on GitHub Actions; not yet run on a real phone or emulator by us.

## Key decisions
1. minSdk 29 (Android 10): files go to Downloads/Xload through MediaStore (IS_PENDING while downloading), with no storage permission.
2. Foreground service type specialUse (dataSync is limited to 6 hours a day on Android 15).
3. Builds run on GitHub Actions with Gradle 8.11.1, AGP 8.7.3, Kotlin 2.1.0.
4. Release APK is signed with the CI debug key, so it installs anywhere. Updates may need an uninstall until a fixed release key is set up (needs the owner's OK; keep the key out of git).

## Folder structure
```
app/src/main/java/ai/datix/xload/
  Engine.kt          download engine
  Manager.kt         list, queue, settings, saving
  DownloadService.kt foreground service and notifications; XloadApp
  MainActivity.kt    Compose UI
app/src/main/res/    icons, theme
.github/workflows/build.yml
```

## How to set up and run
- Build: gradle assembleRelease (JDK 17 + Android SDK), or push and download the APK artifact from GitHub Actions.
- Release: push a tag v<version>; the workflow publishes the APK on the Releases page.

## Known problems / risks
- Unfinished files in MediaStore expire after about a week if untouched; Xload renews them each time a download starts.
- Not tested on a device yet.

## Next steps
1. Test on a phone (install the APK, share a link from Chrome, pause, restart phone, resume).
2. Fixed release signing key (owner decision).
3. Publish on F-Droid and Google Play.

## Rules for this project
- No em or en dashes anywhere.
- Keep this project's files only in this folder.
- Git: commit as the local identity, no Claude attribution, ask before every push.
- Keep the "Developed by Datix AI" credit linked to https://datixai.com.

## Progress log
- 2026-12-06: Project created and pushed to GitHub (public). Built by GitHub Actions.
- 2026-12-06: v1.1.0 released. Privacy pass: removed location, PC and local folder notes from this file; no keys, tokens or user paths in the repo.
