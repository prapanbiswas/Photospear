# PROMPT 05 / 27 — Settings, Open-Source Licenses screen, onboarding, permission helpers
> Part A · App shell, UI/UX and the 360° viewer · Prerequisite: prompt 04 works · Output: ~16 files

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
Steps 1–4 gave you: themed shell + navigation, Home/Gallery on a demo `SessionLibrary`, the 360° viewer (gyro, projections, GPano, share) and a `SettingsRepository` (DataStore) that so far holds only `viewer_gyro_default` and `last_seen_version`. Routes `settings`, `settings/licenses` and `onboarding` still show `ComingNextScreen`.

## 2. YOUR TASK (this prompt only)
Finish the "app chrome": a complete **Settings** screen backed by the full `SettingsRepository`, the legally required **Open Source Licenses** screen (data-driven, offline, full texts), a 4-page **onboarding**, and reusable **runtime-permission helpers** for the later camera/notification/location flows. Settings that control features built later are stored now and consumed later.

## 3. CONTRACTS (copy exactly)
### CONTRACT `nav_settings` — navigation routes, deep link, settings keys, UI rules

**Routes (`Routes.kt`, Navigation Compose, string routes):** `home`, `gallery`, `viewer/{sessionId}`, `capture`, `queue`, `settings`, `settings/licenses`, `onboarding`, and `settings/camera` (camera diagnostics; **created by step 10 — earlier steps must not create it**). Start destination: `onboarding` on first run (flag `onboarding_done`), else `home`. Deep link: `spherecam://viewer/{sessionId}` (declared in the manifest on `MainActivity` and in the `viewer` composable's `deepLinks`). Capture and viewer hide the system bars (immersive) and restore them on exit. Predictive back must work everywhere (`enableEdgeToEdge()` in `MainActivity`; targetSdk 36 enforces edge-to-edge).

**Settings (`SettingsRepository`, Jetpack DataStore Preferences; defaults in parentheses):**
`default_preset` (`HIGH`), `jpeg_quality` (`-1` = use the preset default), `keep_raw_frames` (`true`), `awb_lock` (`true`), `hdr_enabled` (`false`), `location_tagging` (`false`; strictly optional, never requested unless the user turns it on), `haptics` (`true`), `shutter_sound` (`false`), `grid_density` (`NORMAL` | `DENSE`), `stitch_only_charging` (`false`), `viewer_gyro_default` (`false`), `onboarding_done` (`false`), `last_seen_version` (`""`).

**UI rules:** dark-first Material 3 theme (also a light theme); every screen handles loading / empty / error states; all user-visible strings in `res/values/strings.xml` (no hard-coded literals in composables) so that a Bangla `values-bn` can be added in step 25; touch targets ≥ 48 dp; contentDescription on every icon button; no network access anywhere (the app declares NO `INTERNET` permission).

**Capture UI vocabulary (used by steps 8–12):** *reticle* = fixed crosshair at screen centre; *target* = a planned node projected on screen; *current target* = the next uncaptured node; *ring* = a latitude row of nodes (ring 0 = horizon, +1/+2 = up, −1/−2 = down, zenith/nadir = single-node rings); states: `IDLE → READY → HOLDING → CAPTURING → COOLDOWN → (next target | FINISHED)`.

**License data format (`app/src/main/assets/licenses/index.json`):**
```json
{ "schemaVersion": 1, "components": [
  { "id": "opencv", "name": "OpenCV", "version": "4.14.0", "spdx": "Apache-2.0",
    "copyright": "Copyright (C) 2000-2026, Intel Corporation, OpenCV Foundation and contributors",
    "url": "https://opencv.org", "textFile": "apache-2.0.txt", "usedIn": "native stitching engine",
    "notice": null } ] }
```
Each `textFile` exists in `assets/licenses/` and is an **upstream license text copied byte-for-byte** — you must NOT type or paraphrase license texts. Provide `scripts/fetch_licenses.sh` (bash, `set -euo pipefail`, `curl -fsSL`) that downloads the upstream files into `app/src/main/assets/licenses/` and exits non-zero on any HTTP error; the human runs it once and commits the files. Upstream sources to use: Apache-2.0 → `https://www.apache.org/licenses/LICENSE-2.0.txt` (saved as `apache-2.0.txt`, shared by all Apache components); MIT texts → the `LICENSE`/`LICENSE.MIT` file of each project at its pinned tag; BSD/IJG/zlib → the project's own license file. If you are unsure of an exact upstream URL, write the script entry as a clearly labelled `MANUAL:` step and tell the human which file to copy — never guess.

## 4. REQUIREMENTS
1. **`SettingsRepository`:** all keys/defaults of CONTRACT `nav_settings` as a `Flow<AppSettings>` (one immutable data class) plus `suspend fun update { copy(...) }`; enums stored by name; unknown stored values fall back to defaults; unit-testable parsing in `:core` (`AppSettings`, `GridDensity`, `JpegQualityRule`: `effectiveQuality(preset, userValue)` clamps to the preset's allowed range from CONTRACT `presets` — add `core/stitch/Presets.kt` with `QualityPreset` exactly as in CONTRACT `presets`, tests included).
2. **Settings screen (`ui/settings/`):** sections — *Capture* (AWB lock, Pro HDR [row shown but disabled with the text "Available in a later update" until `FeatureFlags.PRO_HDR` = true; create `FeatureFlags` object with `PRO_HDR = false`], grid density Normal/Dense, haptics, shutter sound), *Quality* (default preset as 4 selectable cards with size + a plain-language note such as "Best for sharing" / "Studio: slow, needs ≥ 3 GB free RAM"; JPEG quality slider limited to the preset range with a "Preset default" reset; keep raw frames switch with the storage consequence explained), *Processing* (stitch only while charging), *Location* (opt-in switch "Add location to photos": turning it ON requests coarse/fine location at that moment; if denied the switch returns to OFF with a snackbar; capture never asks for location), *Viewer* (gyro by default), *Storage* (computed size of `filesDir/sessions` off the main thread, "Delete raw frames of stitched spheres" with confirmation; works on an empty directory), *About* (name, version/build from `BuildConfig`, "Open Source Licenses", "Privacy: this app works offline and has no internet permission").
3. **Licenses screen:** `LicensesViewModel` loads `index.json` from assets (kotlinx-serialization, off the main thread), sorted by name; list rows (name, version, SPDX badge, "used in"); detail page (copyright line, URL as plain text with an "Open in browser" button that fires `ACTION_VIEW` and degrades gracefully if no browser, optional NOTICE text, then the full license text from `textFile` in a monospaced scrollable `Text` — read lazily, cached). Search field. Initial `index.json` entries for the libraries that exist NOW: Kotlin stdlib & kotlinx (coroutines, serialization), AndroidX (core, activity, lifecycle, navigation, datastore, exifinterface if used) and Jetpack Compose/Material — all Apache-2.0 sharing `apache-2.0.txt`. Later steps append: OpenCV + its bundled third-party notices, libjpeg-turbo (IJG + BSD-3-Clause), nlohmann/json (MIT). A JVM/instrumented-free unit test in `:core` (`LicenseIndexValidator`) checks that every `textFile` named in a given index exists in a given file list, ids are unique, SPDX ∈ {Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, ISC, Zlib, IJG, libpng-2.0} and rejects anything containing `GPL`.
4. **Onboarding (`ui/onboarding/`):** `HorizontalPager` with 4 pages (1 "Capture full 360° spheres", 2 "Follow the dots — hold still, the shutter fires itself" with a small looping Compose animation of a dot grid, 3 "Stitching runs in the background — keep using your phone", 4 "Private by design: offline, no account; location is optional"), page indicator, Skip, Next/Get started → sets `onboarding_done` and navigates to `home` (popping onboarding).
5. **Permission helpers (`ui/permissions/`):** `rememberPermissionRequester(permission: String, onResult: (Boolean) -> Unit)` using `rememberLauncherForActivityResult(RequestPermission)` (no third-party lib), `PermissionRationaleDialog`, `Context.hasPermission(p)`, `Activity.shouldShowRationale`, and an `openAppSettings(context)` helper. Include API-aware notification permission logic (`POST_NOTIFICATIONS` only on API ≥ 33). Used later by steps 10, 11 and 13 and by Settings now.
6. **Manifest:** add only `ACCESS_COARSE_LOCATION` and `ACCESS_FINE_LOCATION` (requested at runtime only from the Settings switch). Still NO `INTERNET`. Declare `<queries>` for `ACTION_VIEW https` so the browser button works on API 30+.
7. Wire the three routes into `AppNavHost` (replace `ComingNextScreen` for them); start destination logic: `onboarding` if `!onboarding_done`.

## 5. PITFALLS
- Do not read DataStore on the main thread with `runBlocking`; expose `Flow` + `collectAsStateWithLifecycle`.
- License texts are legal documents: copy, never retype; `apache-2.0.txt` must be the exact upstream file.
- Do not request location at app start or on capture. Do not add background-location permissions.
- A slider writing DataStore on every drag tick is wasteful — commit on `onValueChangeFinished`.
- `HorizontalPager` pages must be restorable (`rememberPagerState`), and Skip must not leave a back-stack loop.

## 6. FILES
`core/stitch/Presets.kt` (+test), `core/settings/{AppSettings,JpegQualityRule}.kt` (+tests), `core/licenses/LicenseIndex.kt` + `LicenseIndexValidator.kt` (+tests), `app/data/{SettingsRepository(modify),StorageUsage}.kt`, `app/FeatureFlags.kt`, `app/ui/settings/{SettingsScreen,SettingsViewModel,PresetCards}.kt`, `app/ui/settings/licenses/{LicensesScreen,LicenseDetailScreen,LicensesViewModel}.kt`, `app/ui/onboarding/{OnboardingScreen,OnboardingViewModel}.kt`, `app/ui/permissions/PermissionHelpers.kt`, `app/src/main/assets/licenses/index.json`, `scripts/fetch_licenses.sh`, `nav/AppNavHost.kt` (modify), `AndroidManifest.xml`, `strings.xml`.

## 7. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` pass (license validator, preset and settings tests included).
2. Fresh install → onboarding shows once; "Skip" and "Get started" both land on Home; reinstall-less relaunch goes straight to Home.
3. Every setting survives killing the app; selecting a preset clamps the quality slider correctly (STANDARD 85–100 … STUDIO 95–100); the HDR row is visibly disabled.
4. Location switch: ON → system dialog; deny → switch returns OFF; grant → stays ON; nothing else in the app asks for location.
5. After the human runs `scripts/fetch_licenses.sh`: Settings → Open Source Licenses lists the components, the detail page shows the full Apache-2.0 text and the copyright line; works in airplane mode.
6. `grep -R INTERNET app/src/main/AndroidManifest.xml` prints nothing.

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
