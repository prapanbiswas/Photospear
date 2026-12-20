# PROMPT 15 / 27 — Native scaffold: CMake (PC + Android), third-party fetch, JNI bridge, self-test, 16 KB proof
> Part D · Native stitching engine · Prerequisite: prompt 14 · Output: ~18 files · NO stitching algorithm yet

## 0. PROJECT CAPSULE (identical in every prompt — read fully, it is binding)

**Product.** "SphereCam" (working title): a commercial-grade Android 360° Photo Sphere camera. Guided capture (gyro-driven target grid) → crash-resilient background stitching (C++17 + OpenCV, in an isolated `:stitcher` process) → 2:1 equirectangular JPEG with Google GPano XMP → built-in offline 360° viewer. Closed-source, monetizable.

**Role.** You are a principal Android + computer-vision engineer. You work on ONE step of a 27-step build. Earlier steps already exist in the repo; later steps are not your job. Do not build ahead, do not rename or "improve" things from earlier steps.

**Fixed decisions (do not change them):**
- Kotlin + Jetpack Compose (Material 3). Single-activity. Manual DI via `AppContainer` (no Hilt/Dagger/KSP/kapt). No Room. State persisted as JSON files (kotlinx-serialization) with atomic writes (write temp file, fsync, rename).
- Gradle modules: `:core` (pure Kotlin/JVM, no Android imports, fast unit tests), `:app` (Android application), `:stitcher` (Android library: background service, job queue, JNI bridge and the NDK/CMake native engine; created in step 13, native code added from step 15). The C++ sources live in the repo-root `cpp/` folder so they can also be built and tested on a PC.
- Root package `app.spherecam`; applicationId `app.spherecam`; core package `app.spherecam.core`; native lib `libspherecam_stitcher.so`.
- minSdk 26, targetSdk 36, compileSdk 36, JDK 17, arm64-v8a only in release (x86_64 allowed in debug for emulators). NDK 28.2.13676358 (16 KB page-aligned by default), CMake 3.22+, C++17.
- Camera: Camera2 directly (NOT CameraX): per-frame manual exposure bursts, AWB/AE locks and TotalCaptureResult metadata are required.
- Viewer: custom OpenGL ES 3.0 renderer (full-screen quad + fragment shader). No PanoramaGL, no WebView, no three.js.
- Stitching: custom `cv::detail` pipeline, never `cv::Stitcher::stitch()`. Detectors: SIFT (default) or AKAZE. Never SURF, never opencv_contrib, never `OPENCV_ENABLE_NONFREE`.
- Only permissive licenses: Apache-2.0, MIT, BSD-2/3, ISC, zlib, IJG. No GPL/LGPL/AGPL anywhere (Hugin, Enblend, Exiv2, GPL FFmpeg are forbidden). Never type a license text from memory — copy it from the upstream LICENSE file.
- Location tagging is strictly optional; capture must never depend on a location permission.

**Quality rules for everything you write:**
1. Complete, compilable code. No `TODO`, no `...`, no "rest unchanged", no pseudo-code, no stub that pretends to work. If something belongs to a later step, define the interface now and say so in the report.
2. Never invent an API. If you are not sure a method/class/flag exists in the pinned version, say so and use the documented alternative. Do not guess Gradle/AGP/OpenCV syntax silently.
3. Every numeric constant gets a name and a one-line comment saying where the number comes from.
4. Every function with non-trivial math or parsing gets a unit test with concrete expected values (JUnit4 for Kotlin, doctest for C++).
5. Never hold more than one full-resolution image in RAM unless the step explicitly says so. Release `cv::Mat` buffers as soon as they are consumed.
6. Never block the main thread: no file/JSON/bitmap/JNI work on it.
7. Public names, JSON field names, intent actions and file paths must match the CONTRACTS section exactly (case-sensitive). If a contract is wrong or missing something you need, STOP and report it instead of inventing a variation.
8. Keep each file focused (< ~400 lines). Prefer many small files over one giant file.

**Build/run facts you can rely on:** the human has Android Studio, a real arm64 phone, and a PC with CMake + a C++17 compiler. You cannot run anything — so write code that is easy to verify, and list exact commands for the human to run.

## 1. WHERE WE ARE
`:stitcher` exists (service, queue, `FakeStitchEngine`); the app works end to end with the fake engine. There is no C++ code, no `cpp/` folder, no NDK configuration.

## 2. YOUR TASK (this prompt only)
Create the native build system and prove the toolchain: the `cpp/` tree that builds on a **PC** (host CMake + CLI + doctest) and on **Android** (Gradle → CMake → `libspherecam_stitcher.so`), the third-party fetch script, the JNI bridge with `nativeVersion` / `nativeSelfTest` / `nativeCancel`, request-JSON parsing and validation, 16 KB alignment verification, and a debug-only "Native self-test" row. `nativeStitch` validates the request and then returns `INTERNAL_ERROR (8)` with the log line "pipeline not built yet" — it must NOT pretend to stitch. The real service keeps using `FakeStitchEngine` until step 23.

## 3. CONTRACTS (copy exactly)
### CONTRACT `jni_api` — Kotlin ⇄ C++ boundary (binding)

**Kotlin (`:stitcher`, package `app.spherecam.stitcher`):**
```kotlin
interface NativeProgressListener {
    /** Called from the native worker thread. Rate-limited natively to ≤ 10 calls/s. */
    fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int)
    fun onLog(level: Int, message: String)          // 0=DEBUG 1=INFO 2=WARN 3=ERROR
}
object NativeStitcher {
    init { System.loadLibrary("spherecam_stitcher") }
    external fun nativeVersion(): String                       // e.g. "spherecam-native 1.0.0 (opencv 4.14.0, libjpeg-turbo 3.2.0)"
    external fun nativeSelfTest(): String                      // JSON, see below
    external fun nativeStitch(requestJson: String, listener: NativeProgressListener): Int   // returns StitchErrorCode.code
    external fun nativeCancel()                                // thread-safe; sets an atomic flag polled ≥ every 100 ms
}
```
**C++:** methods are bound with `RegisterNatives` in `JNI_OnLoad` (explicit signatures, no name-mangling reliance): `nativeVersion()Ljava/lang/String;`, `nativeSelfTest()Ljava/lang/String;`, `nativeStitch(Ljava/lang/String;Lapp/spherecam/stitcher/NativeProgressListener;)I`, `nativeCancel()V`. Cache `JavaVM*`; attach worker threads with `AttachCurrentThread`; hold the listener as a `NewGlobalRef`; delete it on every exit path (RAII). No C++ exception may cross the JNI boundary — catch `std::exception`, `cv::Exception` and `...` and map to an error code. Never throw Java exceptions for normal failures.

**`nativeSelfTest()` JSON:** `{"abi":"arm64-v8a","opencv":"4.14.0","nonfree":false,"hasSift":true,"hasAkaze":true,"hasMertens":true,"hasDetailStitching":true,"jpegTurbo":"3.2.0","pageSize":16384 or 4096}` — each `has*` is proven by actually constructing the object (e.g. `cv::SIFT::create()`, `cv::createMergeMertens()`, `cv::detail::BestOf2NearestMatcher`).

**Request JSON (Kotlin → C++), `schemaVersion` 1:**
```json
{ "schemaVersion": 1,
  "sessionDir": "<abs>/sessions/<id>",
  "outputJpegPath": "<abs>/sessions/<id>/out/pano.jpg",
  "viewerProxyPath": "<abs>/sessions/<id>/out/pano_view.jpg",
  "thumbPath": "<abs>/sessions/<id>/out/pano_thumb.jpg",
  "reportPath": "<abs>/sessions/<id>/stitch_report.json",
  "canvasWidth": 8192, "jpegQuality": 98,
  "featureType": "SIFT", "memoryBudgetMb": 600, "maxThreads": 4, "degradeLevel": 0,
  "hdrFusion": false,
  "software": "SphereCam 1.0.0",
  "exif": { "make": "Xiaomi", "model": "23049PCD8G", "dateTimeOriginal": "2026:11:22 10:15:30",
            "gps": null },
  "poseHeadingDeg": null }
```
`canvasWidth` must be even and `canvasHeight = canvasWidth/2`. `gps` is `null` or `{ "lat": 23.8, "lon": 90.4, "altM": 12.0 }` (only when the user enabled location tagging).

**Stage ids (`stageId`) and labels:** `0 PREFLIGHT "Preparing"`, `1 HDR_FUSE "Merging exposures"`, `2 FEATURES "Extracting features"`, `3 MATCHING "Matching neighbours"`, `4 ALIGNMENT "Aligning 360° sphere"`, `5 SEAMS "Balancing sun & shade"`, `6 BLEND "Blending"`, `7 ENCODE "Exporting JPEG"`, `8 FINALIZE "Finishing"`. `current/total` = item counters inside a stage (e.g. 14/32 frames, strip 2/6); `0/0` when not applicable.

**Error codes (`StitchErrorCode`, shared by Kotlin enum and C++ enum):** `0 OK`, `1 CANCELLED`, `2 INVALID_REQUEST`, `3 IO_ERROR`, `4 NO_SPACE`, `5 BUDGET_INFEASIBLE`, `6 ALIGNMENT_FAILED`, `7 OUT_OF_MEMORY`, `8 INTERNAL_ERROR`. A native crash (SIGSEGV/SIGABRT) kills only the `:stitcher` process; the Kotlin side detects process death (see `service_ipc`).

**Progress weights (percent of total; used by C++ and by `FakeStitchEngine`; if `hdrFusion=false` HDR_FUSE=0 and the others are re-normalised to sum 100):**
`PREFLIGHT 1, HDR_FUSE 20, FEATURES 20, MATCHING 10, ALIGNMENT 5, SEAMS 10, BLEND 40, ENCODE 12, FINALIZE 2` (the last 8 stages sum to 100; with HDR enabled multiply them by 0.8). Percent is monotonic non-decreasing; stages resumed from a checkpoint jump straight to their end percent.

### CONTRACT `versions` — pinned toolchain (use exactly; do not "upgrade" silently)

| Item | Pin | Status |
|---|---|---|
| JDK | 17 | verified (AGP 8.13 requirement) |
| Gradle wrapper | 8.13 | verified (AGP 8.13 requires 8.13) |
| Android Gradle Plugin | 8.13.2 (`com.android.application` / `com.android.library`) | verified; supports compileSdk ≤ 36.1 |
| Kotlin + Compose compiler plugin | 2.2.20 (`org.jetbrains.kotlin.android`, `org.jetbrains.kotlin.plugin.compose`, `org.jetbrains.kotlin.plugin.serialization`, `org.jetbrains.kotlin.jvm` for `:core`) | from pre-2026 knowledge; any 2.2.x–2.3.x is acceptable |
| compileSdk / targetSdk / minSdk | 36 / 36 / 26 | verified (Google Play requires targetSdk ≥ 36 for new apps/updates since 2026-08-31) |
| NDK | 28.2.13676358 (`ndkVersion`) | verified exists; NDK ≥ r28 builds 16 KB-aligned by default |
| CMake | 3.22.1 (SDK Manager) | |
| OpenCV (Android) | `org.opencv:opencv:4.14.0` from Maven Central, Prefab enabled | verified exists (2026-07-22). Do NOT use 5.0.0 (unaligned libc++ in the original AAR); 5.0.0.1 is acceptable only if 4.14.0 fails alignment checks |
| libjpeg-turbo | git tag `3.2.0`, built from source with CMake | verified exists |
| nlohmann/json | tag `v3.12.0`, single header | MIT |
| doctest | tag `v2.4.12`, single header | MIT |
| Compose BOM | `androidx.compose:compose-bom:2025.10.00` (Material3 1.4.x) | from pre-2026 knowledge. Newer BOMs (e.g. 2026.11.01) need compileSdk 37.1 + AGP 9 → that is step 27 |
| kotlinx-coroutines-android | 1.10.2 | known-good |
| kotlinx-serialization-json | 1.9.0 | known-good |
| androidx.core:core-ktx | 1.17.0 | known-good |
| androidx.activity:activity-compose | 1.11.0 | known-good |
| androidx.lifecycle (runtime-ktx, runtime-compose, viewmodel-compose) | 2.9.4 | known-good |
| androidx.navigation:navigation-compose | 2.9.5 | known-good |
| androidx.datastore:datastore-preferences | 1.1.7 | known-good |
| androidx.exifinterface:exifinterface | 1.4.1 | known-good |
| JUnit 4 / kotlin-test / kotlinx-coroutines-test | 4.13.2 / Kotlin version / 1.10.2 | known-good |

**Resolution rule.** "known-good" = true to the best of the author's knowledge but not re-checked online. If Gradle cannot resolve a pinned version, pick the nearest STABLE version (never alpha/beta/rc/dev), record the change in `gradle/libs.versions.toml` with a comment, and tell the human in the REPORT. All versions live ONLY in `gradle/libs.versions.toml`; module scripts reference `libs.*`.

**Forbidden dependencies (automatic reject):** CameraX, Hilt/Dagger, Room, KSP/kapt, Gson/Moshi, Glide/Coil/Picasso (use `BitmapFactory`/`ImageDecoder` directly), Firebase/Crashlytics, Google Play Services/ML Kit, any ad/analytics SDK, any WebView-based viewer, opencv_contrib, FFmpeg.

### CONTRACT `repo_layout` — final repository tree (a step creates only the files its FILES list names)

```
spherecam/                              (repo root = Gradle root project "SphereCam")
├─ settings.gradle.kts  build.gradle.kts  gradle.properties  .gitignore
├─ gradle/libs.versions.toml  gradle/wrapper/*
├─ core/                                 :core  (Kotlin/JVM, NO android.* imports)
│  └─ src/main/kotlin/app/spherecam/core/
│     ├─ math/      Vec3.kt Mat3.kt Quat.kt FrameMath.kt Angles.kt
│     ├─ grid/      GridNode.kt GridPlanner.kt Adjacency.kt CoverageChecker.kt
│     ├─ session/   SessionStatus.kt SessionSummary.kt SessionModels.kt SessionJson.kt AtomicFile.kt SessionIds.kt SessionStore.kt FileSessionStore.kt
│     ├─ capture/   SteadyDetector.kt BlurBudget.kt OverlayProjection.kt NodeMath.kt QuatAverager.kt CaptureStateMachine.kt CaptureSession.kt CaptureRunner.kt ShutterPort.kt …
│     ├─ camera/    CameraGeometry.kt CameraSelection.kt CoverFit.kt
│     ├─ stitch/    Presets.kt ProgressMap.kt StitchJobModels.kt JobQueueStore.kt StitchErrorCode.kt DegradePolicy.kt StitchMessages.kt …
│     └─ viewer/    ViewerMath.kt GpanoParser.kt
│  src/test/kotlin/app/spherecam/core/...   (mirrors main)
├─ app/                                  :app  (Android application, package app.spherecam)
│  └─ src/main/
│     ├─ AndroidManifest.xml  res/…  assets/licenses/…
│     └─ kotlin/app/spherecam/
│        ├─ SphereCamApp.kt  MainActivity.kt  AppContainer.kt
│        ├─ nav/        Routes.kt AppNavHost.kt
│        ├─ ui/theme/   Color.kt Type.kt Theme.kt Dimens.kt
│        ├─ ui/components/  (shared composables)
│        ├─ ui/home/  ui/gallery/  ui/viewer/  ui/capture/  ui/queue/  ui/settings/  ui/onboarding/
│        ├─ viewer/gl/  PanoGlView.kt PanoRenderer.kt ShaderSources.kt TextureLoader.kt
│        ├─ sensors/    OrientationSource.kt
│        ├─ camera/     CameraGateway.kt FakeCameraGateway.kt CameraCapabilities.kt Camera2Controller.kt Camera2Gateway.kt
│        ├─ data/       SettingsRepository.kt SessionLibrary.kt MediaStoreExporter.kt StorageGuard.kt
│        └─ stitch/     StitchClient.kt StitchEnqueuer.kt StitchEnqueuerImpl.kt
├─ stitcher/                             :stitcher  (Android library, package app.spherecam.stitcher; created in step 13)
│  ├─ build.gradle.kts  src/main/AndroidManifest.xml
│  └─ src/main/kotlin/app/spherecam/stitcher/
│     StitchService.kt JobRunner.kt StitchEngine.kt FakeStitchEngine.kt NativeStitchEngine.kt
│     NativeStitcher.kt NativeProgressListener.kt NotificationHelper.kt ServiceIpc.kt MemoryProbe.kt
├─ cpp/                                  all C++17 (Android build via :stitcher, PC build via cpp/CMakeLists.txt)
│  ├─ CMakeLists.txt
│  ├─ include/spherecam/   api.hpp request.hpp session.hpp frames.hpp memory_plan.hpp checkpoint.hpp image_io.hpp
│  │                       features.hpp matching.hpp alignment.hpp warp.hpp gain.hpp seams.hpp tiles.hpp
│  │                       jpeg_region.hpp compose.hpp jpeg_writer.hpp xmp.hpp exif.hpp proxy.hpp finalize.hpp
│  │                       pipeline.hpp hdr_fusion.hpp report.hpp progress.hpp eval.hpp …
│  ├─ src/                 (one .cpp per header)   src/jni/jni_bridge.cpp
│  ├─ cli/stitch_cli.cpp   (PC runner: `stitch_cli --session <dir> --width 4096 --out <dir>`)
│  ├─ tests/               doctest tests, one file per module
│  └─ third_party/         (filled by scripts/fetch_third_party.sh; not committed except LICENSE copies)
├─ tools/synth_session/    (Python 3 generator of synthetic sessions with ground truth)
├─ scripts/                fetch_third_party.sh  host_build.sh  verify_16kb.sh  sync_licenses.gradle.kts-or-task
└─ docs/                   ARCHITECTURE.md  LICENSE_MANIFEST.md  RELEASE_CHECKLIST.md
```
Namespaces: Kotlin `app.spherecam.*`; C++ `spherecam::*`. JNI class: `app.spherecam.stitcher.NativeStitcher`. The tree is a guide, not a checklist: the FILES list of each prompt is authoritative (names there win over names here). If a later step needs a file not listed here, add it in the nearest matching folder and mention it in the REPORT.

## 4. REQUIREMENTS
1. **`scripts/fetch_third_party.sh`** (bash, `set -euo pipefail`, no network assumptions beyond `git`/`curl -fsSL`): into `cpp/third_party/`: `git clone --depth 1 --branch 3.2.0 https://github.com/libjpeg-turbo/libjpeg-turbo`, `nlohmann/json.hpp` from the `v3.12.0` tag's `single_include`, `doctest/doctest.h` from tag `v2.4.12`; copy each project's LICENSE file to `cpp/third_party/licenses/<name>.LICENSE` byte-for-byte. Any URL you are not sure of becomes a labelled `MANUAL:` step. Never type license texts.
2. **`cpp/CMakeLists.txt`** (C++17, min CMake 3.22): static library `spherecam_core` (all pipeline code, no JNI), executable `stitch_cli` (stub `main` that prints the version and `--selftest` JSON; real runner in step 22), test executable `spherecam_tests` (doctest, `ctest` registered), shared library `spherecam_stitcher` ONLY when `SPHERECAM_ANDROID` is ON (JNI + `spherecam_core`). Options: `-Wall -Wextra -Werror` on our targets only, `-fvisibility=hidden`, `-ffunction-sections`, link flags `-Wl,--gc-sections -Wl,--exclude-libs,ALL`. libjpeg-turbo via `add_subdirectory` with `ENABLE_SHARED=OFF`, `WITH_TURBOJPEG=OFF`, `WITH_JAVA=OFF`; link its static `jpeg-static` target. OpenCV: `find_package(OpenCV CONFIG REQUIRED COMPONENTS core imgproc imgcodecs features2d flann calib3d stitching photo)` (host: `-DOpenCV_DIR=...` from a system install, documented in the README of `cpp/`; Android: prefab package from the Maven AAR).
3. **OpenCV-on-Android decision (do not guess):** first list what the pinned AAR really contains (`unzip -l opencv-4.14.0.aar | grep -i -E "prefab|\.so|\.a$"`) and tell the human to paste the listing if you cannot see it. Then choose and document ONE strategy: (A) link the prefab `opencv_java4` shared module, or (B) link prefab static modules. Duplicate JPEG symbols between OpenCV's bundled libjpeg and ours are a real risk: keep ours hidden (`--exclude-libs,ALL`), and provide `scripts/check_symbols.sh` (`llvm-nm -D --defined-only` on the packaged `.so`, fail if `jpeg_*` or `cv::` symbols leak). If neither strategy links, write `scripts/build_opencv_android.sh` (CMake + NDK toolchain, modules limited to the list above, `BUILD_SHARED_LIBS=OFF`, no contrib, no nonfree, no Java) as the fallback and say so in the REPORT.
4. **Gradle (`:stitcher`):** `ndkVersion = "28.2.13676358"`, `externalNativeBuild { cmake { path = file("../cpp/CMakeLists.txt"); version = "3.22.1" } }`, `defaultConfig` CMake arguments `-DSPHERECAM_ANDROID=ON`, `-DANDROID_STL=c++_shared`, `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, `-DCMAKE_BUILD_TYPE=Release` (also for debug: native debug builds are too slow to test), `abiFilters`: `arm64-v8a` (+ `x86_64` in debug only), `buildFeatures { prefab = true }`, dependency `org.opencv:opencv:4.14.0` from the version catalog, `packaging { jniLibs { useLegacyPackaging = false; pickFirsts += "**/libc++_shared.so" } }`. Consumer ProGuard rules keeping `NativeStitcher`, `NativeProgressListener` and their members (JNI calls them by name).
5. **C++ sources:** `include/spherecam/api.hpp` (`StitchErrorCode`, version string), `request.hpp/.cpp` (`StitchRequest` struct, `parseRequest(const std::string&) -> Result<StitchRequest>` with strict validation: schemaVersion 1, absolute paths, `canvasWidth` even and in 2048–12288, `jpegQuality` 50–100, `featureType` ∈ SIFT/AKAZE, `memoryBudgetMb` 128–2048, `degradeLevel` 0–3; unknown fields ignored; errors map to code 2 with a message), `cancel.hpp` (global atomic flag + `isCancelled()`), `log.hpp` (levels, sink callback), `src/jni/jni_bridge.cpp` per CONTRACT (`JNI_OnLoad`, `RegisterNatives` with explicit signatures, `JavaVM` cache, global-ref RAII for the listener, catch-all at the boundary), `selftest.cpp` (CONTRACT JSON; each `has*` proven by constructing the object; `pageSize` from `sysconf(_SC_PAGESIZE)`; `nonfree` from `cv::getBuildInformation()` check for `NONFREE: NO`/absent).
6. **Kotlin:** `NativeStitcher`, `NativeProgressListener` exactly per CONTRACT; `NativeStitchEngine : StitchEngine` (loads the library lazily, maps `nativeStitch` codes to `StitchErrorCode`, wires cancellation to `nativeCancel`) — compiled but NOT selected by the service yet; a `NativeSelfTestRow` in Settings → About, debug builds only, running on `Dispatchers.Default` and showing the JSON in a dialog.
7. **Scripts:** `scripts/host_build.sh` (configure, build, `ctest --output-on-failure`), `scripts/verify_16kb.sh` (for each `.so` in the APK/AAB: `llvm-objdump -p` PT_LOAD `align 2**14` check; `zipalign -c -P 16 -v 4 <apk>`; print PASS/FAIL per file).
8. **Tests (doctest):** request parsing — valid; odd width; missing field; relative path; bad quality; unknown field ignored; `degradeLevel` 4; cancel flag set/reset; error-code numeric values equal CONTRACT.
9. **Licenses:** append OpenCV (Apache-2.0 + the third-party notices that ship inside the OpenCV package — list what the AAR/source contains and include them in `NOTICE` text, do not paraphrase), libjpeg-turbo (IJG + BSD-3-Clause + zlib components, copied from its `LICENSE.md`), nlohmann/json (MIT) to the step-5 `index.json` and `fetch_licenses.sh`.

## 5. PITFALLS
- Never use `cv::xfeatures2d`, SURF, contrib or nonfree; the self-test must prove `nonfree:false`.
- `RegisterNatives` signatures must match the Kotlin declarations exactly; a mismatch only fails at runtime — the self-test is the proof.
- Do not ship `libopencv_java4.so` twice (AAR + your own build) and do not mix OpenCV versions.
- Exceptions must never cross JNI; the listener global ref must be released on every path.
- No algorithm code, no image decoding beyond what the self-test needs.

## 6. FILES
`cpp/{CMakeLists.txt,README.md,include/spherecam/{api,request,cancel,log}.hpp,src/{request,selftest,cancel,log}.cpp,src/jni/jni_bridge.cpp,cli/stitch_cli.cpp,tests/{main,test_request,test_api}.cpp}`, `scripts/{fetch_third_party.sh,host_build.sh,verify_16kb.sh,check_symbols.sh}` (+ `build_opencv_android.sh` only if needed), `stitcher/{build.gradle.kts,consumer-rules.pro,src/main/kotlin/.../{NativeStitcher,NativeProgressListener,NativeStitchEngine}.kt}`, `gradle/libs.versions.toml` (OpenCV), Settings debug row, license index + script updates, `.gitignore`.

## 7. ACCEPTANCE
1. PC: `scripts/fetch_third_party.sh && scripts/host_build.sh` → all doctest cases pass (state the OpenCV install you used).
2. `./gradlew :app:assembleDebug` builds the native library for arm64-v8a (and x86_64 debug).
3. Phone: Settings → About → Native self-test (debug) shows `"nonfree":false, "hasSift":true, "hasAkaze":true, "hasMertens":true, "hasDetailStitching":true, "pageSize":4096 or 16384`.
4. `scripts/verify_16kb.sh app/build/outputs/apk/debug/*.apk` prints PASS for every arm64-v8a `.so`; `scripts/check_symbols.sh` prints no leaked `jpeg_*`.
5. Pressing "Stitch now" still uses the fake engine and works as before.

## DELIVERY PROTOCOL (follow exactly)

1. **Plan first (max 15 lines):** list the files you will create/modify, in the order you will write them. Wait for nothing — then start.
2. **Output one file at a time.** For each file print its path on its own line, then ONE fenced code block with the COMPLETE file. No ellipses, no "unchanged" markers. For a modified file, print the whole new file.
3. **If you are running out of room,** finish the current file, then write `CONTINUE FROM: <next file path>` and stop. The human will reply "continue" and you resume at that file without repeating earlier ones.
4. **Never mix concerns:** do not touch files that are not in the FILES list unless a compile error forces it — if so, say exactly why.
5. **End with a REPORT** (plain text, short):
   - `DONE:` what now works, in one line per feature.
   - `HUMAN CHECKLIST:` the exact commands to run and the exact result expected (copy the acceptance list, mark each item "you verify").
   - `NOT VERIFIED:` everything you could not test (you cannot run code) — be honest.
   - `ASSUMPTIONS:` any decision you had to make that the prompt did not cover.
   - `NEXT:` the single next prompt number.
6. **If the human pastes a build/test error,** fix the root cause, print only the changed files in full, and explain the cause in two sentences. Do not rewrite unrelated code.
7. **Files you cannot see:** if a file from an earlier step is needed and is not visible to you, ask the human to paste it (list the exact paths) BEFORE writing code that depends on it. Never guess its contents or re-create it from memory.
