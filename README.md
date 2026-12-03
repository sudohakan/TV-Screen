<div align="center">

<img src="docs/icon-512.png" alt="TV Screen" width="160" />

# TV Screen

**Serves an Android TV box's current screen as a JPEG over HTTP, without the screen-capture consent dialog.**

[![License](https://img.shields.io/badge/license-MIT-green?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/android-11%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Java](https://img.shields.io/badge/java-11%2B-orange?style=flat-square)](https://adoptium.net)

</div>

## Features

- Runs as an accessibility service and uses `AccessibilityService.takeScreenshot` (Android 11+), so no MediaProjection prompt appears and nothing has to be confirmed on the TV.
- `GET /screen.jpg` returns a fresh frame. The platform allows one capture per second; a request inside that window gets the last frame, and a failed capture returns `503` instead of an old picture.
- `GET /health` answers `ok` for monitoring.
- The accessibility service description is English, with a Turkish translation for Turkish-language devices.
- Starts again by itself after a reboot once the service is enabled.

## Installation

Requirements: JDK 11+, Android SDK with `build-tools` and one `platforms/android-*` (`ANDROID_SDK`, default `~/android-sdk`). No Gradle.

```bash
cp signing.env.example signing.env   # point it at your keystore; the file is git-ignored
./build.sh                           # build/TvEkran.apk
adb install -r build/TvEkran.apk
```

Android installs an update over an existing copy only when both are signed with the same key, so keep a backup of your keystore. It never enters this repo. Updating the APK over the old one keeps the accessibility permission.

## Usage

Enable **TV Screen** in Settings > Device Preferences > Accessibility, then open `http://<box-address>:8085/screen.jpg`.

| Endpoint | Response |
|---|---|
| `GET /screen.jpg` | Current screen as JPEG, `503` when the capture failed |
| `GET /click?text=<text>[&n=<k>]` | Clicks the k-th visible node whose text or description contains the text (case-insensitive), or its clickable parent; `ok <matches>` or `404` |
| `GET /tap?x=<px>&y=<px>` | Taps that point through the accessibility gesture API. Boxes without a touch screen cancel injected gestures (`400 gesture cancelled`); use `/click` there |
| `GET /health` | `ok` |

The HTTP server on port 8085 has no authentication: anyone on the same network can see the screen and tap on it. Install it only on a trusted home network and never forward the port to the internet.

## Project structure

```
AndroidManifest.xml                 accessibility service, minSdk 30
src/dev/hakan/tvekran/
  ScreenService.java                screenshot capture + minimal HTTP server
res/                                icons, TV banner, service config and description
build.sh                            aapt2 + javac + d8 + apksigner, no Gradle
```

## License

MIT, see [LICENSE](LICENSE).
