# PROMPT 02 / 27 — Design system, navigation shell, Home & Gallery screens
> Part A · App shell, UI/UX and the 360° viewer · Prerequisite: prompt 01 builds · Output: ~30 small files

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
Prompt 01 produced `:core` + `:app` that build and show a bare Compose screen. `AppContainer` exists with `appContext`, `ioDispatcher`, `applicationScope`. There is no theme, navigation or real UI yet.

## 2. YOUR TASK (this prompt only)
Build the visual identity and the navigable UI shell: theme, reusable components, navigation graph with all routes, the **Home** screen and the **Gallery** screen — driven by an abstract `SessionLibrary` (real sessions arrive in step 7; until then a debug-only demo library fills the UI so every state can be tested on the phone). No camera, no viewer rendering, no native code.

## 3. CONTRACTS (copy exactly)
### CONTRACT `nav_settings` — navigation routes, deep link, settings keys, UI rules

**Routes (`Routes.kt`, Navigation Compose, string routes):** `home`, `gallery`, `viewer/{sessionId}`, `capture`, `queue`, `settings`, `settings/licenses`, `onboarding`, and `settings/camera` (camera diagnostics; **created by step 10 — earlier steps must not create it**). Start destination: `onboarding` on first run (flag `onboarding_done`), else `home`. Deep link: `spherecam://viewer/{sessionId}` (declared in the manifest on `MainActivity` and in the `viewer` composable's `deepLinks`). Capture and viewer hide the system bars (immersive) and restore them on exit. Predictive back must work everywhere (`enableEdgeToEdge()` in `MainActivity`; targetSdk 36 enforces edge-to-edge).

**Settings (`SettingsRepository`, Jetpack DataStore Preferences; defaults in parentheses):**
`default_preset` (`HIGH`), `jpeg_quality` (`-1` = use the preset default), `keep_raw_frames` (`true`), `awb_lock` (`true`), `hdr_enabled` (`false`), `location_tagging` (`false`; strictly optional, never requested unless the user turns it on), `haptics` (`true`), `shutter_sound` (`false`), `grid_density` (`NORMAL` | `DENSE`), `stitch_only_charging` (`false`), `viewer_gyro_default` (`false`), `onboarding_done` (`false`), `last_seen_version` (`""`).

**UI rules:** dark-first Material 3 theme (also a light theme); every screen handles loading / empty / error states; all user-visible strings in `res/values/strings.xml` (no hard-coded literals in composables) so that a Bangla `values-bn` can be added in step 25; touch targets ≥ 48 dp; contentDescription on every icon button; no network access anywhere (the app declares NO `INTERNET` permission).

**Capture UI vocabulary (used by steps 8–12):** *reticle* = fixed crosshair at screen centre; *target* = a planned node projected on screen; *current target* = the next uncaptured node; *ring* = a latitude row of nodes (ring 0 = horizon, +1/+2 = up, −1/−2 = down, zenith/nadir = single-node rings); states: `IDLE → READY → HOLDING → CAPTURING → COOLDOWN → (next target | FINISHED)`.

## 4. REQUIREMENTS
1. **`:core` (pure Kotlin):** `session/SessionStatus.kt` — `enum class SessionStatus { CAPTURING, CAPTURED, QUEUED, STITCHING, DONE, FAILED, CANCELLED }` with `@Serializable` and helpers `isTerminal`, `isStitchable` (CAPTURED, FAILED, CANCELLED, DONE). `session/SessionSummary.kt` — `@Serializable data class SessionSummary(sessionId: String, createdAtEpochMs: Long, status: SessionStatus, frameCount: Int, plannedFrameCount: Int?, outputWidth: Int?, outputHeight: Int?, thumbPath: String?, viewerProxyPath: String?, progressTenths: Int = 0)` plus `val coverage: Float?` (frameCount / plannedFrameCount clamped 0..1). JUnit tests for the helpers and `coverage` edge cases (null, 0, > planned).
2. **Theme (`ui/theme/`):** `Color.kt` (dark-first palette: background ≈ #0B0D10, surface ≈ #14181D, primary an optical cyan ≈ #4DD8FF, secondary warm amber ≈ #FFB74D for "sun" accents, error red; matching light palette), `Type.kt` (system sans, 8 clear text styles; numerals tabular for percentages), `Dimens.kt` (spacing scale 4/8/12/16/24/32 dp, corner radii, min touch 48 dp), `Theme.kt` (`SphereCamTheme(darkTheme = isSystemInDarkTheme(), content)`; dynamic colour OFF so the brand is consistent; status/navigation bar icon contrast handled via `enableEdgeToEdge` style in `MainActivity`). Replace the throw-away `MaterialTheme` in `MainActivity`.
3. **Icons:** do NOT add `material-icons-extended`. Create small vector drawables in `res/drawable/` (24 dp, `?attr/colorControlNormal`-tintable via `Icon`): `ic_home`, `ic_gallery`, `ic_settings`, `ic_camera`, `ic_sphere`, `ic_delete`, `ic_check`, `ic_close`, `ic_queue`, `ic_warning`, `ic_chevron_right`. Simple geometric paths (Material Symbols path data, Apache-2.0, is acceptable).
4. **Components (`ui/components/`):** `SphereTopBar` (title + optional back/actions), `PrimaryButton`/`SecondaryButton` (48 dp min height), `StatusChip(status, progressTenths)` (DONE = green-ish container, STITCHING = shows `NN%`, QUEUED, RAW for CAPTURED, FAILED/CANCELLED = error container; colour is never the only signal — always a text label), `EmptyState(icon, title, body, action)`, `LoadingState`, `ErrorState(message, onRetry)`, `SectionHeader`, `ConfirmDialog`, `SphereGlyph` (a Compose-`Canvas` globe with latitude/longitude lines used as the thumbnail fallback and in empty states). Each has a light + dark `@Preview`.
5. **Navigation (`nav/Routes.kt`, `nav/AppNavHost.kt`):** every route in CONTRACT `nav_settings`. Bottom bar (Home · Gallery · Settings) is shown only on those three destinations; `capture` and `viewer/{sessionId}` are full-screen with no bottom bar. Screens that belong to later steps (`viewer`, `capture`, `queue`, `settings`, `settings/licenses`, `onboarding`) use one shared `ComingNextScreen(titleRes)` showing a title, the `SphereGlyph` and a neutral "Not available in this build yet" line plus a back button — replaced by the real screens in steps 3–14. Use `rememberSaveable` for tab state; short fade/slide transitions (≤ 250 ms); pass only the `sessionId` string between destinations.
6. **Library abstraction (`app/data/SessionLibrary.kt`):** `interface SessionLibrary { val sessions: StateFlow<List<SessionSummary>>; suspend fun refresh(); suspend fun delete(ids: Set<String>) }`. `DemoSessionLibrary` (used ONLY when `BuildConfig.DEBUG`): in-memory list; `addDemoSessions()` creates 8 varied sessions (all statuses, different dates and frame counts). Release builds use `EmptySessionLibrary` for now. Expose the chosen instance as `AppContainer.sessionLibrary`.
7. **Home (`ui/home/`):** hero card with the app name, one-line promise, and a large "Start capture" `PrimaryButton` (navigates to `capture`); "Recent spheres" horizontal `LazyRow` (latest 6, tap → `viewer/{id}`), "Stitching" banner (visible only if any session is `QUEUED`/`STITCHING`, shows aggregate progress, tap → `queue`), a "Capture tips" card with 3 tips (hold the phone at arm's length and rotate on the spot; avoid moving subjects; keep the phone upright and follow the dots). Empty state when there are no sessions. Debug builds show a small "Add demo sessions" text button (hidden in release).
8. **Gallery (`ui/gallery/`):** `LazyVerticalGrid(GridCells.Adaptive(160.dp))` of `SessionCard` (thumbnail or `SphereGlyph`, date, `StatusChip`, "NN frames", output size when DONE), filter chips (All · Done · Raw · Working · Failed) kept in the ViewModel, newest first, pull-to-refresh, long-press → multi-select with a contextual top bar (count, select-all, delete with `ConfirmDialog`), stable `key = sessionId`. Tap on DONE → `viewer/{id}`; tap on other states → `viewer/{id}` is NOT allowed, show a snackbar "This sphere is not stitched yet".
9. **ViewModels:** `HomeViewModel`, `GalleryViewModel` expose one immutable `UiState` data class via `StateFlow`; collect with `collectAsStateWithLifecycle()`; all work off the main thread; create them through `viewModel(factory = …)` using `AppContainer` (no DI framework).
10. **Strings:** every visible string in `strings.xml`; plurals for frame counts (`plurals/frames_count`); accessibility `contentDescription` on every icon and card (`"Sphere from 22 Nov, stitched, 8192 by 4096"`).

## 5. PITFALLS
- `collectAsState()` is wrong here; use `collectAsStateWithLifecycle()`.
- Do not load bitmaps in composition; thumbnails are only `SphereGlyph` for now (real thumbs arrive in step 14).
- `LazyVerticalGrid` items need stable keys; never create `ViewModel`s inside `remember`.
- `Scaffold` + edge-to-edge: consume `WindowInsets` once (don't double-pad the bottom bar).
- No colour-only status; no hard-coded strings; no `material-icons-extended`.
- Do not implement capture/viewer logic or any file/JSON persistence in this step.

## 6. FILES (create/modify)
`:core` — `session/SessionStatus.kt`, `session/SessionSummary.kt`, tests. `:app` — `MainActivity.kt` (modify), `AppContainer.kt` (modify), `ui/theme/{Color,Type,Theme,Dimens}.kt`, `ui/components/*.kt`, `nav/{Routes,AppNavHost}.kt`, `data/SessionLibrary.kt` (+ `DemoSessionLibrary`, `EmptySessionLibrary` in the same package), `ui/home/{HomeScreen,HomeViewModel}.kt`, `ui/gallery/{GalleryScreen,GalleryViewModel,SessionCard}.kt`, `ui/ComingNextScreen.kt`, `res/drawable/ic_*.xml`, `res/values/strings.xml` (+ plurals).

## 7. ACCEPTANCE (the human runs these)
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` → BUILD SUCCESSFUL.
2. Launch (debug): bottom bar switches Home/Gallery/Settings; Settings shows the "not available" screen with a working back button.
3. Home → "Add demo sessions" → Recent row + Gallery fill with 8 cards of every status; filter chips filter correctly; long-press selects, delete asks for confirmation and removes them.
4. Dark and light mode both look intentional (check contrast of chips and text); rotate the phone: layouts adapt, state survives.
5. TalkBack reads each card sensibly. Release build (`./gradlew :app:assembleRelease`) shows no demo button.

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
