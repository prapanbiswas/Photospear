# PROMPT 26 / 27 — Release engineering: R8, signing, AAB, 16 KB proof, license audit, Play Console checklist
> Part E · Pro features and release · Prerequisite: prompts 1–25 · Output: ~12 files (mostly scripts and documents)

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
A feature-complete app runs in debug. Release builds have only the default R8 setup from step 1; native symbols, signing, store metadata, the licence manifest and the release checklist do not exist.

## 2. YOUR TASK (this prompt only)
Turn the project into something that can be uploaded to Google Play: a minified, signed **release AAB** that is proven **16 KB page-size compatible**, with a verified **licence audit**, the **Play Console declarations** prepared as text, and the documents `docs/ARCHITECTURE.md`, `docs/LICENSE_MANIFEST.md`, `docs/RELEASE_CHECKLIST.md`.

## 3. CONTRACTS (copy exactly)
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
1. **Signing (no secrets in the repo):** `app/build.gradle.kts` reads `keystore.properties` (git-ignored; template `keystore.properties.example` with placeholders) for `storeFile/storePassword/keyAlias/keyPassword`; if the file is absent the release build is produced unsigned with a clear warning. Instructions in `RELEASE_CHECKLIST.md` for generating the upload key and enabling Play App Signing. Never print passwords in logs.
2. **R8/ProGuard:** `isMinifyEnabled = true`, `isShrinkResources = true`; keep rules only where needed (JNI classes `NativeStitcher`/`NativeProgressListener`, serialization models if reflection is used, the `Messenger` handler classes are fine); each rule commented with its reason; `-printusage`/mapping archived by the Gradle task. Run the release build on a phone and exercise: capture, stitch (all presets), viewer, export, language switch — list exact steps and the expected results; a crash that only appears in release is a missing keep rule: find the class from the stack trace and fix it.
3. **Native release settings:** `abiFilters += "arm64-v8a"` only for release; `ndk { debugSymbolLevel = "SYMBOL_TABLE" }` or `FULL` so Play Console can symbolicate native crashes (choose and justify; keep the `.so` stripped in the APK); `-O2` + LTO if it builds, `-fvisibility=hidden` already; `android.packaging.jniLibs.useLegacyPackaging=false` (uncompressed, page-aligned `.so`).
4. **16 KB proof (`scripts/verify_16kb.sh`, extended):** run on the release APK AND on the AAB-extracted universal APK (`bundletool build-apks --mode=universal`, documented command): every `lib/arm64-v8a/*.so` has `LOAD` alignment `2**14`; `zipalign -c -P 16 -v 4` passes; for OpenCV's and `libc++_shared.so`, print the alignment explicitly. Document the fallback decision tree (OpenCV 5.0.0.1 or the from-source build of step 15) if a third-party `.so` is not 16 KB-aligned. Also document how to test on a 16 KB emulator image / developer option (Android 15+ "Boot with 16 KB page size") and what to check.
5. **Licence audit:** `scripts/license_audit.py` (Python 3, stdlib only): reads the Gradle dependency report (`./gradlew :app:dependencies --configuration releaseRuntimeClasspath`) and `cpp/third_party/`, compares against an allow-list (Apache-2.0, MIT, BSD-2/3, ISC, Zlib, IJG, libpng-2.0) and **fails** on GPL/LGPL/AGPL or an unknown licence. Produce `docs/LICENSE_MANIFEST.md` from the verified facts only: component, version, SPDX, source URL, how it is used (linked statically/dynamically), where its notice appears in the app (the step-5 licences screen). Include the OpenCV bundled third-party notices and libjpeg-turbo's three licences. Verify that every `textFile` referenced by `assets/licenses/index.json` exists and is non-empty (extend `LicenseIndexValidator` usage in a Gradle test or script). State plainly what you could not verify offline.
6. **Play Console declarations (prepare text, do not invent facts):** (a) target API 36 (Play requirement since 2026-08-31) and the compile/target settings; (b) **foreground service declaration** for `dataSync` and `mediaProcessing` with a justification (user-initiated, visible notification, 6-hour limit handled in `onTimeout`) and a demo-video script; (c) Data safety: no data collected or shared, no network permission, optional location written only into the user's own photo files; (d) permissions rationale: CAMERA (core), POST_NOTIFICATIONS, optional location; (e) privacy-policy text (offline, local only) as `docs/PRIVACY_POLICY.md` template for the owner to host; (f) content rating notes; (g) store listing draft in English and Bangla (title ≤ 30 chars, short description ≤ 80, full description) — marked "draft for owner review"; (h) 16 KB declaration. Mark every item the owner must verify in the Console.
7. **Docs:** `docs/ARCHITECTURE.md` (module map, process model, data flow diagram in Mermaid or ASCII, session/queue file formats, coordinate frames summary, failure/recovery matrix), `docs/RELEASE_CHECKLIST.md` (ordered, checkable list: versionCode bump, build, 16 KB proof, licence audit, release-device test matrix, Play internal testing → closed → production), `docs/LICENSE_MANIFEST.md`.
8. **Versioning:** `versionName` from `gradle.properties` (`APP_VERSION`), `versionCode` derived from it deterministically (document the formula, e.g. `major*10000 + minor*100 + patch`), shown in Settings → About and in `stitch_report.json`.
9. **Final consistency checks (scripts, fail loudly):** `scripts/check_manifest.sh` (step 25), no `TODO`/`FIXME` in `app/src/main` and `cpp/src`, no debug-only classes referenced from release code paths (`BuildConfig.DEBUG` gates verified by a unit test or grep script), `lintRelease` passes with zero errors.

## 5. PITFALLS
- Never commit keystores or passwords; never echo them.
- R8 can silently strip JNI-called methods: the self-test (Settings, debug) is not available in release — add a release-safe check that runs `nativeSelfTest()` once at the first stitch and logs failures to the stitcher log.
- `bundletool` and `apksigner` are external tools: give exact commands, do not pretend you ran them.
- A "verified" licence claim needs evidence (file, URL); otherwise write "unverified".

## 6. FILES
`app/build.gradle.kts`, `app/proguard-rules.pro`, `stitcher/consumer-rules.pro`, `gradle.properties`, `keystore.properties.example`, `.gitignore`, `scripts/{verify_16kb.sh,license_audit.py,release_build.sh}`, `docs/{ARCHITECTURE,LICENSE_MANIFEST,RELEASE_CHECKLIST,PRIVACY_POLICY,PLAY_CONSOLE_TEXTS}.md`, `app/src/main/assets/licenses/index.json` (final), small Kotlin additions for the release-safe native check.

## 7. ACCEPTANCE
1. `scripts/release_build.sh` (or the documented Gradle commands) produces `app-release.aab` and a universal APK; `verify_16kb.sh` prints PASS for all native libraries; `license_audit.py` exits 0.
2. The release build installs and passes the full manual test list; `lintRelease` has no errors.
3. The human can follow `RELEASE_CHECKLIST.md` top to bottom without asking anything.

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
