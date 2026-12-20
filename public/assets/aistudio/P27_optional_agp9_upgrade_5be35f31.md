# PROMPT 27 / 27 — OPTIONAL: toolchain upgrade (AGP 9.x / Gradle 9.x / newer Compose BOM / compileSdk 37.x)
> Part E · Pro features and release · Do this ONLY after a successful release (step 26) and a Git tag · Output: ~8 files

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
The project builds with the pinned toolchain (AGP 8.13.2, Gradle 8.13, Kotlin 2.2.x, Compose BOM 2025.10.00, compileSdk/targetSdk 36). It has been released or is release-ready and tagged in Git. Newer toolchains exist and some libraries now require them.

## 2. YOUR TASK (this prompt only)
Upgrade the build toolchain in a controlled, reversible way: first **research the current official migration notes**, then upgrade in small verified steps with a rollback point after each. Do not change features, UI or algorithms.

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

## 4. REQUIREMENTS
1. **Research first (mandatory):** read the official release notes and migration guides for the target versions (AGP, Gradle, Kotlin, Compose BOM, Navigation/Lifecycle/DataStore if they must move, NDK/CMake compatibility, OpenCV AAR compatibility). If you cannot browse, STOP and ask the human to paste the relevant sections. List every breaking change that applies to THIS project (built-in Kotlin, new DSL, R8 changes, `compileSdk` extension syntax, namespace/`BuildConfig` defaults, Prefab/CMake handling, ProGuard defaults, lint rule changes). Do not rely on memory.
2. **Plan with rollback:** propose an ordered set of upgrade steps (for example: Gradle only → AGP → Kotlin/Compose → compileSdk → libraries), each ending with `./gradlew :core:test :app:assembleDebug :app:lintDebug assembleRelease` and `scripts/verify_16kb.sh`; each step is one Git commit with the exact command to revert. The human approves the plan before step 1 starts.
3. **Execute step by step:** change versions only in `gradle/libs.versions.toml` and the minimum script syntax; keep the previous values in comments with the date. After the native build changes, re-run the host tests (`scripts/host_build.sh`) and one on-device stitch (STANDARD) and one capture.
4. **Compatibility matrix:** produce `docs/TOOLCHAIN_UPGRADE.md`: old → new versions, reasons, breaking changes handled, verification results, known warnings, how to roll back.
5. **Stop conditions:** if OpenCV/NDK/16 KB alignment regresses or a Play requirement conflicts, stop, revert that step and report.

## 5. PITFALLS
- Upgrading AGP, Kotlin, Compose and compileSdk in one commit makes failures impossible to localise.
- Prefab/CMake/NDK behaviour can change with AGP; the 16 KB proof and the native self-test are the guard.
- Do not raise `minSdk`, do not change `applicationId`, do not touch signing.
- Do not "fix" deprecations by deleting functionality.

## 6. FILES
`gradle/libs.versions.toml`, `gradle/wrapper/gradle-wrapper.properties`, root and module `build.gradle.kts` (syntax only), `settings.gradle.kts`, `docs/TOOLCHAIN_UPGRADE.md`, `docs/ARCHITECTURE.md` (versions table).

## 7. ACCEPTANCE
1. Every upgrade step passes the verification command list and is a separate commit.
2. The release AAB builds, passes the 16 KB proof and the licence audit, and the app behaves identically on the phone (capture → stitch → viewer).
3. `docs/TOOLCHAIN_UPGRADE.md` lets the owner repeat or revert the upgrade.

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
