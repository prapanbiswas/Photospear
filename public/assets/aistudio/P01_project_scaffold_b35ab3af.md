# PROMPT 01 / 27 — Project scaffold & toolchain
> Part A · App shell, UI/UX and the 360° viewer · Prerequisite: none (empty folder) · Output: ~16 small files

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
Nothing exists. You are creating the empty-but-buildable skeleton of the repo `spherecam/`.

## 2. YOUR TASK (this prompt only)
Create the Gradle multi-module project with modules `:core` (pure Kotlin/JVM) and `:app` (Android application) that **builds, installs and shows a Compose screen**, with the pinned toolchain, a version catalog, a minimal manifest, manual DI container, and one passing unit test per module. No features yet — features start in prompt 02.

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
1. **Root files:** `settings.gradle.kts` (`pluginManagement` + `dependencyResolutionManagement` with `google()` and `mavenCentral()` only, `rootProject.name = "SphereCam"`, `include(":core", ":app")`), root `build.gradle.kts` (plugins declared with `apply false`), `gradle.properties` (`org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8`, `android.useAndroidX=true`, `android.nonTransitiveRClass=true`, `kotlin.code.style=official`, `org.gradle.caching=true`, `org.gradle.parallel=true`), `.gitignore` (Android Studio, Gradle, `local.properties`, `*.keystore`, `cpp/third_party/*` except `LICENSE*`), `gradle/wrapper/gradle-wrapper.properties` pointing at Gradle 8.13 (`distributionUrl=https\://services.gradle.org/distributions/gradle-8.13-bin.zip`). You cannot create `gradle-wrapper.jar` (binary): tell the human to run `gradle wrapper --gradle-version 8.13` once, or let Android Studio generate it.
2. **`gradle/libs.versions.toml`:** versions, libraries and plugins exactly as in CONTRACT `versions`. Library aliases use dashes (`androidx-core-ktx`) so Gradle exposes `libs.androidx.core.ktx`. Include only what this step uses plus the Compose BOM, Material3, activity-compose, lifecycle, navigation-compose, datastore (declared but may stay unused until step 5), kotlinx-coroutines, kotlinx-serialization-json, JUnit, kotlin-test, coroutines-test.
3. **`:core/build.gradle.kts`:** plugins `org.jetbrains.kotlin.jvm` + `org.jetbrains.kotlin.plugin.serialization`; `kotlin { jvmToolchain(17) }`; dependencies `kotlinx-serialization-json`, `kotlinx-coroutines-core`; test deps JUnit4 + kotlin-test + coroutines-test. NO `android` plugin. Add `src/main/kotlin/app/spherecam/core/CoreVersion.kt` (`object CoreVersion { const val SESSION_SCHEMA_VERSION = 1; const val NAME = "spherecam-core" }`) and `CoreVersionTest.kt`.
4. **`:app/build.gradle.kts`:** plugins `com.android.application`, `org.jetbrains.kotlin.android`, `org.jetbrains.kotlin.plugin.compose`, `org.jetbrains.kotlin.plugin.serialization`; `namespace = "app.spherecam"` (NEVER `package=` in the manifest); `compileSdk=36`, `minSdk=26`, `targetSdk=36`, `applicationId="app.spherecam"`, `versionCode=1`, `versionName="0.1.0"`; `buildFeatures { compose = true; buildConfig = true }`; Java/Kotlin 17 (`compileOptions` + `kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }` — do not use the deprecated `kotlinOptions`); build types `debug` (applicationIdSuffix `.debug`, versionNameSuffix `-debug`) and `release` (`isMinifyEnabled=true`, `isShrinkResources=true`, default proguard file + `proguard-rules.pro` with an explanatory header only); `packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }`; `lint { abortOnError = true; warningsAsErrors = false }`; dependencies: `project(":core")`, Compose BOM (`platform`) + `ui`, `ui-tooling-preview`, `material3`, `activity-compose`, `lifecycle-runtime-compose`, `lifecycle-viewmodel-compose`, `navigation-compose`, `core-ktx`, coroutines-android; debug `ui-tooling`; test deps as in `:core`.
5. **Manifest:** `<uses-feature android:glEsVersion="0x00030000" android:required="true"/>`; `<uses-feature android:name="android.hardware.camera" android:required="false"/>`; same `required="false"` for `android.hardware.sensor.gyroscope` and `android.hardware.sensor.accelerometer` (the app must still install on devices lacking them and then explain why capture is unavailable); NO `INTERNET` permission; `android:allowBackup="false"`; `android:enableOnBackInvokedCallback="true"`; `MainActivity` exported launcher with `android:configChanges="orientation|screenSize|screenLayout|keyboardHidden|smallestScreenSize|uiMode"` (the GL viewer must not be recreated on rotation) and `android:windowSoftInputMode="adjustResize"`; `Application` class `.SphereCamApp`. Later steps add the permissions/services they need — do not add any now.
6. **Kotlin sources (`app/src/main/kotlin/app/spherecam/`):** `SphereCamApp : Application` (builds `AppContainer`); `AppContainer(appContext: Context)` with lazily created members `appContext`, `ioDispatcher = Dispatchers.IO`, `applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)` (later steps add repositories here); `MainActivity : ComponentActivity` calling `enableEdgeToEdge()` and `setContent { MaterialTheme { Surface { Text("SphereCam") } } }` (the real theme arrives in step 2); a helper `Context.container` extension.
7. **Resources:** `strings.xml` (`app_name` = "SphereCam"), adaptive launcher icon built only from vector drawables (a simple sphere/latitude-lines glyph on a dark background; no bitmap assets), `themes.xml` (`Theme.SphereCam` extending `android:Theme.Material.NoActionBar`), `data_extraction_rules.xml` excluding everything, `backup_rules.xml`.
8. **Root `README.md`:** prerequisites (Android Studio current stable, JDK 17, SDK platform 36, NDK 28.2.13676358 and CMake 3.22.1 from SDK Manager), the commands in section 6, and the module map from CONTRACT `repo_layout`.

## 5. PITFALLS (known AI failure modes — avoid them)
- AGP 8.13 + Kotlin 2.2: apply `org.jetbrains.kotlin.plugin.compose`; there is NO `composeOptions { kotlinCompilerExtensionVersion }` any more.
- `namespace` belongs in `build.gradle.kts`; a `package` attribute in the manifest is an error.
- Do not add `kapt`, `ksp`, Hilt, Room, CameraX, Gson, Coil or any library not in CONTRACT `versions`.
- Do not write a `gradle-wrapper.jar`, keystores or `local.properties`.
- `:core` must compile with `./gradlew :core:test` on a machine with no Android SDK — no `android.*` imports there, ever.
- Version-catalog accessors: alias `androidx-core-ktx` ⇒ `libs.androidx.core.ktx`; plugin alias `kotlin-compose` ⇒ `libs.plugins.kotlin.compose`.

## 6. FILES TO CREATE
`settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `.gitignore`, `README.md`, `gradle/libs.versions.toml`, `gradle/wrapper/gradle-wrapper.properties`, `core/build.gradle.kts`, `core/src/main/kotlin/app/spherecam/core/CoreVersion.kt`, `core/src/test/kotlin/app/spherecam/core/CoreVersionTest.kt`, `app/build.gradle.kts`, `app/proguard-rules.pro`, `app/src/main/AndroidManifest.xml`, `app/src/main/kotlin/app/spherecam/{SphereCamApp,AppContainer,MainActivity}.kt`, `app/src/main/res/values/{strings,themes}.xml`, `app/src/main/res/xml/{data_extraction_rules,backup_rules}.xml`, `app/src/main/res/drawable/ic_launcher_foreground.xml`, `app/src/main/res/mipmap-anydpi-v26/{ic_launcher,ic_launcher_round}.xml`, `app/src/main/res/values/ic_launcher_background.xml`.

## 7. ACCEPTANCE (the human runs these)
1. `gradle wrapper --gradle-version 8.13` (once), then `./gradlew :core:test` → BUILD SUCCESSFUL, 1 test passed.
2. `./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest` → BUILD SUCCESSFUL.
3. Install on a phone: the app launches to a dark/light themed screen showing "SphereCam"; rotating the phone does not restart the activity.
4. `./gradlew :app:dependencies --configuration releaseRuntimeClasspath | grep -i -E "camerax|hilt|dagger|room|gson|firebase|play-services"` prints nothing.
5. `grep -R "INTERNET" app/src/main/AndroidManifest.xml` prints nothing.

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
