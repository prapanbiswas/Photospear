# SphereCam Third-Party License Manifest

This manifest lists only verified dependencies present in `gradle/libs.versions.toml`, `scripts/fetch_third_party.sh`, `scripts/build_opencv_android.sh`, and `app/src/main/assets/licenses/index.json`.

**Policy allow-list:** `Apache-2.0`, `MIT`, `BSD-2-Clause`, `BSD-3-Clause`, `ISC`, `Zlib`, `IJG`, `libpng-2.0`.
**Forbidden:** GPL, LGPL, AGPL, `opencv_contrib`, `OPENCV_ENABLE_NONFREE`, FFmpeg, Hugin, Enblend, Exiv2, Firebase/Crashlytics, Play Services/ML Kit, ad/analytics SDKs.

**In-app notice location:** **Settings → Open Source Licenses** (reads `app/src/main/assets/licenses/index.json` and bundled verbatim license text files).

## 1. Runtime Dependencies

| Component | Version | SPDX | Source URL | Link / Usage | In-App License File |
|---|---|---|---|---|---|
| AndroidX Activity Compose | `1.10.1` | `Apache-2.0` | https://developer.android.com/jetpack/androidx/releases/activity | Gradle AAR (R8-processed DEX) | `apache-2.0.txt` |
| AndroidX Core KTX | `1.18.0` | `Apache-2.0` | https://developer.android.com/jetpack/androidx/releases/core | Gradle AAR (R8-processed DEX) | `apache-2.0.txt` |
| AndroidX DataStore Preferences | `1.1.7` | `Apache-2.0` | https://developer.android.com/jetpack/androidx/releases/datastore | Gradle AAR (R8-processed DEX) | `apache-2.0.txt` |
| AndroidX Lifecycle (`runtime-ktx`, `runtime-compose`, `viewmodel-compose`) | `2.8.7` | `Apache-2.0` | https://developer.android.com/jetpack/androidx/releases/lifecycle | Gradle AAR (R8-processed DEX) | `apache-2.0.txt` |
| AndroidX Navigation Compose | `2.8.9` | `Apache-2.0` | https://developer.android.com/jetpack/androidx/releases/navigation | Gradle AAR (R8-processed DEX) | `apache-2.0.txt` |
| AndroidX ExifInterface (`:stitcher`) | `1.4.1` | `Apache-2.0` | https://developer.android.com/jetpack/androidx/releases/exifinterface | Gradle AAR (R8-processed DEX) | `apache-2.0.txt` (covered via AndroidX notice; see Section 4) |
| Jetpack Compose & Material 3 | BOM `2024.09.00` | `Apache-2.0` | https://developer.android.com/jetpack/compose | Gradle AAR (R8-processed DEX) | `apache-2.0.txt` |
| Kotlin Standard Library | `2.4.21` | `Apache-2.0` | https://kotlinlang.org | Gradle JAR (R8-processed DEX) | `apache-2.0.txt` |
| kotlinx.coroutines (`core`, `android`) | `1.10.2` | `Apache-2.0` | https://github.com/Kotlin/kotlinx.coroutines | Gradle JAR/AAR (R8-processed DEX) | `apache-2.0.txt` |
| kotlinx.serialization (`json`) | `1.8.1` | `Apache-2.0` | https://github.com/Kotlin/kotlinx.serialization | Gradle JAR (R8-processed DEX) | `apache-2.0.txt` |
| OpenCV (core, imgproc, imgcodecs, features2d, flann, calib3d, stitching, photo) | `4.14.0` | `Apache-2.0` | https://opencv.org | **Static** link into `libspherecam_stitcher.so` via `scripts/build_opencv_android.sh` (`OPENCV_ENABLE_NONFREE=OFF`, `BUILD_JAVA=OFF`, `WITH_FFMPEG=OFF`) | `opencv-4.14.0-license.txt` |
| libjpeg-turbo | `3.2.0` | `BSD-3-Clause` (with `IJG` and `Zlib` terms) | https://github.com/libjpeg-turbo/libjpeg-turbo | **Static** link (`libjpeg.a`) into `libspherecam_stitcher.so` and OpenCV `imgcodecs` | `libjpeg-turbo-3.2.0-license.txt` |
| nlohmann/json | `3.12.0` | `MIT` | https://github.com/nlohmann/json | Header-only (`json.hpp`) compiled into `libspherecam_stitcher.so` | `nlohmann-json-3.12.0-license.txt` |
| Android NDK C++ Runtime (`libc++_shared.so`) | NDK `28.2.13676358` | `Apache-2.0` (LLVM exception) | https://developer.android.com/ndk | **Dynamic** `.so` bundled under `lib/arm64-v8a/libc++_shared.so` | Not separately listed in `index.json`; see Section 4 |

## 2. Test-Only Dependencies (Not Shipped in Release APK/AAB)

| Component | Version | SPDX | Usage |
|---|---|---|---|
| JUnit 4 | `4.13.2` | `EPL-1.0` (test scope only) | Host JVM unit tests (`testImplementation`) |
| kotlin-test | `2.4.21` | `Apache-2.0` | Host JVM unit tests (`testImplementation`) |
| kotlinx-coroutines-test | `1.10.2` | `Apache-2.0` | Host JVM coroutine tests (`testImplementation`) |
| doctest | `2.4.12` | `MIT` | Native C++ host unit tests (`cpp/tests/`, not compiled for Android) |

## 3. Special Multi-License & Bundled Third-Party Notices

### libjpeg-turbo 3.2.0 (Three Compatible Permissive Licenses)
Per verbatim excerpt bundled in `app/src/main/assets/licenses/libjpeg-turbo-3.2.0-license.txt` and `index.json`:
1. **IJG (Independent JPEG Group) License** (`README.ijg`) — requires attribution: *"This software is based in part on the work of the Independent JPEG Group."*
2. **Modified (3-clause) BSD License** (`BSD-3-Clause`).
3. **zlib License** (`Zlib`) — covers SIMD source code and zlib portions, subsumed by the IJG License for `cjpeg`/`djpeg`/libjpeg API.

### OpenCV 4.14.0 Bundled Third-Party Libraries
- Built from source via `scripts/build_opencv_android.sh` with:
  - `-DBUILD_SHARED_LIBS=OFF` (static archives linked into `libspherecam_stitcher.so`)
  - `-DOPENCV_ENABLE_NONFREE=OFF` (no SURF or patented algorithms)
  - `-DWITH_FFMPEG=OFF`, `-DWITH_CUDA=OFF`, `-DWITH_OPENCL=OFF`, `-DWITH_GSTREAMER=OFF`, `-DWITH_GTK=OFF`, `-DWITH_QT=OFF`, `-DWITH_VTK=OFF`, `-DWITH_TIFF=OFF`, `-DWITH_WEBP=OFF`, `-DWITH_JASPER=OFF`, `-DWITH_OPENEXR=OFF`, `-DWITH_OPENJPEG=OFF`
  - `-DWITH_JPEG=ON -DBUILD_JPEG=OFF` (uses static `libjpeg-turbo 3.2.0`)
  - `-DBUILD_ZLIB=ON` (zlib, permissive `Zlib` license)
  - `-DWITH_PNG=ON -DBUILD_PNG=ON` (libpng, permissive `libpng-2.0` license)
- Note: `index.json` includes the verbatim upstream `opencv/3rdparty` readme excerpt, which mentions `ffmpeg`, `libtiff`, `jasper`, and `openexr`. Those optional libraries are **disabled** in `scripts/build_opencv_android.sh` and are not linked into SphereCam.
- The `org.opencv:opencv:4.14.0` Maven AAR is commented out in `gradle/libs.versions.toml` because its prebuilt `libopencv_java4.so` omits `cv::detail::BestOf2NearestMatcher`.

## 4. Toolchain Version Note

This repository currently builds on **Gradle 9.3.1**, **AGP 9.1.1**, **Kotlin 2.4.21** (built-in Kotlin in AGP 9), **Compose BOM 2024.09.00**, and **NDK 28.2.13676358** (see `gradle/libs.versions.toml`). These differ from earlier draft contract numbers and are recorded here verbatim as found in the repo.

## 5. Offline-Unverified Items (Verify Before Production Release)

The following items could **not** be fully verified in this container without fetched native trees and external POM fetches:
1. Live Maven dependency resolution (`python3 scripts/license_audit.py --run-gradle`) **passed** with zero forbidden dependencies. It surfaced these transitive coordinates not explicitly listed in `index.json`: `com.google.guava:listenablefuture:1.0`, `com.squareup.okio:okio:3.4.0`, `com.squareup.okio:okio-jvm:3.4.0`, and `org.jetbrains:annotations:13.0` / `23.0.0` (verify their upstream POM licenses and add notice entries if desired before production release).
2. Exact license text files inside `cpp/third_party/opencv-src/3rdparty/libpng/LICENSE` and `zlib/LICENSE` (not fetched in this container; run `scripts/fetch_third_party.sh` and `scripts/build_opencv_android.sh` to inspect).
3. Binary symbol audit of the compiled `libspherecam_stitcher.so` confirming zero FFmpeg/nonfree symbols (`scripts/check_symbols.sh` after native build).
4. Optional explicit entries in `index.json` for `androidx-exifinterface` (`1.4.1`), bundled `zlib`/`libpng` (exact versions bundled inside OpenCV 4.14.0 source tree), and `libc++_shared.so` (LLVM/Apache-2.0 with LLVM Exception).
5. Legal sign-off on commercial distribution notices for closed-source Play Store publishing.
