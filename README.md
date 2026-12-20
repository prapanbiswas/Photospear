# SphereCam

Commercial-grade Android 360° Photo Sphere camera featuring gyro-driven guided capture, crash-resilient native C++17 + OpenCV background stitching in an isolated `:stitcher` process, 2:1 equirectangular JPEG output with Google GPano XMP, and an OpenGL ES 3.0 offline 360° viewer.

## Download and install

![Release APK](../../actions/workflows/release.yml/badge.svg)

1. Open the **Releases** tab on GitHub and select the **latest** release (for example `SphereCam v0.1.0 (build 1)`).
2. Download the attached `SphereCam-v<version>-build<number>.apk` file (and `SHA256SUMS.txt` if you want to verify the download).
3. On your Android device, open the downloaded APK. If Android prompts you, enable **Allow from this source** for your browser or file manager.
4. Tap **Install** and then **Open**.

### Verify checksum (optional)
Download both the APK and `SHA256SUMS.txt` into the same folder, then run:
```bash
sha256sum -c SHA256SUMS.txt
```
Output should end with `OK`.

> **Signing key note:** Android only lets a new APK update over an already-installed version if both APKs were signed with the **same signing key**. If you switch between a debug-signed build and a release-keystore-signed build, uninstall the old version first before installing the new one.

## Prerequisites
- Android Studio (current stable)
- JDK 17 (or container JVM)
- Android SDK Platform 36 (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`)
- NDK `28.2.13676358` and CMake `3.22.1` (from SDK Manager, for `:stitcher` / `cpp/` steps)

## Verification Commands
```bash
gradle :core:test
gradle :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
gradle :app:dependencies --configuration releaseRuntimeClasspath | grep -i -E "camerax|hilt|dagger|room|gson|firebase|play-services"
grep -R "INTERNET" app/src/main/AndroidManifest.xml
```

## Module Map
- `:core` — Pure Kotlin/JVM (`app.spherecam.core`), zero Android imports: spherical math, target grid planner, session/job persistence models, capture state machine, viewer math, GPano XMP parser.
- `:app` — Android application (`app.spherecam`): Jetpack Compose Material 3 UI, `AppContainer` manual DI, Camera2 capture, OpenGL ES 3.0 panorama viewer, orientation sensors, DataStore settings.
- `:stitcher` — Isolated background stitching Android library (`app.spherecam.stitcher`) and JNI bridge to `cpp/`.
- `cpp/` — C++17 + OpenCV + libjpeg-turbo stitching engine and PC CLI/doctest suite.

## Debug Test Session Importer
In debug builds (`app.spherecam.debug`), generate synthetic sessions and push them to the device import folder, then open **Settings → Debug → Import test sessions**:
```bash
bash tools/synth_session/make_all.sh
adb push tools/synth_session/out/<scenario> /sdcard/Android/data/app.spherecam.debug/files/import/
```

