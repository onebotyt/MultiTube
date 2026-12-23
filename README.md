# MultiTube

Lightweight Android multi-instance WebView player built with Kotlin, `androidx.webkit` Multi-Profile isolation, and an Android 14 `mediaPlayback` foreground service.

## Download Latest APK
- **Direct APK download (always latest):** [MultiTube-latest.apk](https://github.com/onebotyt/MultiTube/releases/latest/download/MultiTube-latest.apk)
- **Latest Release page (notes & versioned APK):** [GitHub Releases — Latest](https://github.com/onebotyt/MultiTube/releases/latest)
- **Auto-update feed (`version.json`):** [version.json](https://github.com/onebotyt/MultiTube/releases/latest/download/version.json)

## Features
- Create unlimited isolated instances (`+ Add` / `Create 2`) with separate cookies & storage via `WebViewCompat.setProfile` (`MULTI_PROFILE`) when supported by Android System WebView.
- Inner container scrolling fixed (`requestDisallowInterceptTouchEvent`) while dragging on a card's top or bottom bar scrolls between containers.
- Controls distributed cleanly across top (`Name`, `Focus`, `Close`) and bottom (`Back`, `Reload`, `URL`, `Mute`, `Sleep`) bars for both List and 2-Column Grid modes.
- Live RAM meter + per-instance **Sleep / Wake** mode to keep memory usage comfortable on 4 GB / 6 GB RAM phones.
- Background keep-alive (`mediaPlayback` foreground service + partial wake lock & Wi-Fi lock) with notification **Stop** button.
- **Built-in in-app updater:** Automatically checks GitHub Releases (`releases/latest/download/version.json`) on launch (and via **Info → Check Update**), downloads the APK with live progress, and triggers Android's in-place update installer without losing saved instances or profiles.

## Automatic Releases (CI/CD)
Every push to `main` triggers [`.github/workflows/android-release.yml`](.github/workflows/android-release.yml):
1. Auto-increments `versionCode` (`100 + github.run_number`) and `versionName` (`1.2.<run_number>`).
2. Signs the APK using the persistent keystore stored in GitHub Actions Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) so updates always install in place.
3. Publishes a GitHub Release with:
   - `MultiTube-v<versionName>.apk`
   - `version.json` (read by the in-app updater)

## Vivo T3 Lite Setup
After installing, tap the **Info (`i`)** button → **Open App Info** → **Battery** → **Unrestricted** so Funtouch OS 14 does not stop background playback.
