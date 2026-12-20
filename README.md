# SphereCam

Commercial-grade Android 360° Photo Sphere camera featuring gyro-driven guided capture, crash-resilient native C++17 + OpenCV background stitching in an isolated `:stitcher` process, 2:1 equirectangular JPEG output with Google GPano XMP, and an OpenGL ES 3.0 offline 360° viewer.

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

