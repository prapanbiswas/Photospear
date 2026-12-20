# PROMPT 03 / 27 — 360° viewer core (OpenGL ES 3.0, touch navigation)
> Part A · App shell, UI/UX and the 360° viewer · Prerequisite: prompt 02 builds · Output: ~14 files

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
Prompts 01–02 gave you the themed shell, navigation (the `viewer/{sessionId}` route currently shows `ComingNextScreen`), Home/Gallery, `SessionLibrary` with debug demo sessions (DONE sessions have no image yet), and the pure-Kotlin `:core` module.

## 2. YOUR TASK (this prompt only)
Build the offline 360° viewer engine and screen: a full-screen-triangle OpenGL ES 3.0 renderer that samples an equirectangular texture, smooth touch navigation (drag with inertia, pinch zoom, double-tap zoom), a procedural **test panorama** so the viewer can be judged without any camera/stitcher, and the `ViewerScreen` wired to the `viewer/{sessionId}` route. Gyro mode, projections, share and metadata come in step 4.

## 3. CONTRACTS (copy exactly)
**Viewer world:** y up, x right, z forward (left-handed on purpose; u grows to the right). Direction `d` → equirect UV: `u = atan2(d.x, d.z)/(2π) + 0.5`, `v = 0.5 − asin(d.y)/π` (v = 0 is the top row). Camera orientation `(yawDeg, pitchDeg, rollDeg)`: `forward = (sin yaw·cos pitch, sin pitch, cos yaw·cos pitch)`; `right = (cos yaw, 0, −sin yaw)`; `up = (−sin yaw·sin pitch, cos pitch, −cos yaw·sin pitch)`; roll rotates `right/up` about `forward`. Yaw + = turn right; pitch + = look up. `uView` (GLSL `mat3(right, up, forward)`, column-major) maps camera-space rays to the viewer world. Drag: `yaw −= dx·degPerPx`, `pitch += dy·degPerPx`, `degPerPx = fovYDeg / viewHeightPx` (the world follows the finger). Pinch: `fov /= scaleFactor`. Limits: pitch ±89.9°, fovY 30°–110°, default 80°, double-tap toggles 80° ⇄ 45° (animated 250 ms). Initial view: yaw 0, pitch 0.
### CONTRACT `nav_settings` — navigation routes, deep link, settings keys, UI rules

**Routes (`Routes.kt`, Navigation Compose, string routes):** `home`, `gallery`, `viewer/{sessionId}`, `capture`, `queue`, `settings`, `settings/licenses`, `onboarding`, and `settings/camera` (camera diagnostics; **created by step 10 — earlier steps must not create it**). Start destination: `onboarding` on first run (flag `onboarding_done`), else `home`. Deep link: `spherecam://viewer/{sessionId}` (declared in the manifest on `MainActivity` and in the `viewer` composable's `deepLinks`). Capture and viewer hide the system bars (immersive) and restore them on exit. Predictive back must work everywhere (`enableEdgeToEdge()` in `MainActivity`; targetSdk 36 enforces edge-to-edge).

**Settings (`SettingsRepository`, Jetpack DataStore Preferences; defaults in parentheses):**
`default_preset` (`HIGH`), `jpeg_quality` (`-1` = use the preset default), `keep_raw_frames` (`true`), `awb_lock` (`true`), `hdr_enabled` (`false`), `location_tagging` (`false`; strictly optional, never requested unless the user turns it on), `haptics` (`true`), `shutter_sound` (`false`), `grid_density` (`NORMAL` | `DENSE`), `stitch_only_charging` (`false`), `viewer_gyro_default` (`false`), `onboarding_done` (`false`), `last_seen_version` (`""`).

**UI rules:** dark-first Material 3 theme (also a light theme); every screen handles loading / empty / error states; all user-visible strings in `res/values/strings.xml` (no hard-coded literals in composables) so that a Bangla `values-bn` can be added in step 25; touch targets ≥ 48 dp; contentDescription on every icon button; no network access anywhere (the app declares NO `INTERNET` permission).

**Capture UI vocabulary (used by steps 8–12):** *reticle* = fixed crosshair at screen centre; *target* = a planned node projected on screen; *current target* = the next uncaptured node; *ring* = a latitude row of nodes (ring 0 = horizon, +1/+2 = up, −1/−2 = down, zenith/nadir = single-node rings); states: `IDLE → READY → HOLDING → CAPTURING → COOLDOWN → (next target | FINISHED)`.

## 4. REQUIREMENTS
1. **`:core/viewer/ViewerMath.kt` (pure Kotlin, no Android):** `data class ViewState(yawDeg, pitchDeg, rollDeg, fovYDeg)`; functions `degPerPixel`, `applyDrag`, `applyPinch`, `clampPitch/Fov`, `normalizeYaw` to [−180,180), `viewMatrix(state): FloatArray(9)` (column-major `right,up,forward`), `directionToUv(x,y,z): Pair<Float,Float>`, `uvToDirection`. JUnit tests with concrete values: identity at (0,0,0); yaw 90 ⇒ forward (1,0,0), right (0,0,−1); pitch 90 ⇒ forward (0,1,0); `directionToUv(0,0,1)=(0.5,0.5)`, `(1,0,0)→(0.75,0.5)`, `(0,1,0)→v=0`; drag/pinch/clamp edge cases; `uvToDirection(directionToUv(d)) ≈ d` for 200 random unit vectors.
2. **`viewer/gl/ShaderSources.kt`:** vertex shader (`#version 300 es`) emitting a full-screen triangle from `gl_VertexID` (no VBO), `out vec2 vNdc`. Fragment shader (`#version 300 es`, `precision highp float`): `dirCam = normalize(vec3(vNdc.x·uAspect·uTanHalfFovY, vNdc.y·uTanHalfFovY, 1.0))`, `d = uView·dirCam`, `u,v` as in the contract, then **seam-free sampling**: compute screen-space derivatives of `(u,v)` and of `(fract(u+0.5), v)`, pick whichever has the smaller `|dFdx.x|+|dFdy.x|`, and call `textureGrad(uTex, vec2(u,v), dx, dy)` (this removes the one-pixel mip seam at longitude ±180°). Uniforms: `uTex`, `uView`, `uTanHalfFovY`, `uAspect`, `uBackground` (vec3, shown when no texture is bound yet). Texture: RGBA8, `glTexStorage2D` with full mip chain, `glGenerateMipmap`, MIN `LINEAR_MIPMAP_LINEAR`, MAG `LINEAR`, wrap S `REPEAT`, T `CLAMP_TO_EDGE`, anisotropic filtering when `GL_EXT_texture_filter_anisotropic` exists (max 4×).
3. **`GlUtil.kt`:** compile/link helpers with `glGetShaderInfoLog`/`glGetProgramInfoLog` surfaced as exceptions with the log text; `checkGlError(tag)` used in debug builds only.
4. **`TextureLoader.kt`:** `suspend fun decode(source: PanoSource, maxTextureSize: Int, maxWidthCap: Int = 4096): Bitmap` on `Dispatchers.IO`: bounds pass, `inSampleSize` = smallest power of two so that width ≤ `min(maxTextureSize, maxWidthCap)`, `ARGB_8888`, never decode full 12 K images; `PanoSource` = sealed (`FileSource(path)`, `GeneratedTestPattern`). Clear errors for missing/corrupt files. The renderer uploads the bitmap on the GL thread and calls `bitmap.recycle()` immediately; after an EGL context loss the loader is invoked again (no CPU copy is kept).
5. **`TestPanoramaGenerator.kt`:** draws a 4096×2048 equirect test image with `Canvas`: hue gradient by longitude; thin lines every 15° and thick every 45° with degree labels; horizon line; compass letters placed as **N at the centre column (yaw 0, u = 0.5), E at +90° (u = 0.75), S at ±180° (the seam: draw it at both u = 0 and u = 1), W at −90° (u = 0.25)**; polar caps with a checker pattern and the words UP / DOWN; "SphereCam test" text repeated at four longitudes. Saved once to `cacheDir/test_pano_4096.jpg` (reuse if present).
6. **`PanoRenderer.kt` + `PanoGlView.kt`:** `GLSurfaceView` subclass with `setEGLContextClientVersion(3)`, `setEGLConfigChooser(8,8,8,8,0,0)`, `RENDERMODE_WHEN_DIRTY`, `preserveEGLContextOnPause=false`. The renderer holds an immutable `ViewParams` snapshot (`@Volatile`) written from the main thread; `onDrawFrame` allocates nothing. Report `GL_MAX_TEXTURE_SIZE` and ES version back; if ES 3.0 is missing show `ErrorState`. Handle `onSurfaceCreated` → (re)build program + request texture reload.
7. **`ViewerController.kt`:** owns `ViewState`; `GestureDetector` (drag, fling, double-tap) + `ScaleGestureDetector`; fling inertia integrated per `Choreographer` frame with exponential decay (friction ≈ 3.5 /s, stop below 1°/s); requests a render only while the state changes; `reset()` animates back to the initial view.
8. **`ViewerViewModel` + `ViewerScreen`:** resolve `sessionId` → `PanoSource`: DONE session with `viewerProxyPath` → `FileSource`; DONE session without a path (demo data) or id `"demo-test"` → `GeneratedTestPattern` in debug builds; otherwise an `ErrorState("Nothing to show")`. UI: GL view full-screen, immersive (hide system bars, restore on dispose), overlay top bar (back, title), a "Reset view" icon button, debug-only HUD (yaw/pitch/fov/fps). Forward `ON_PAUSE/ON_RESUME` to the `GLSurfaceView`. Replace the `viewer/{sessionId}` `ComingNextScreen` destination. Add a debug-only Home action "Open test panorama" → `viewer/demo-test`.

## 5. PITFALLS
- Never call GL from the main thread; use `queueEvent`. Never allocate per frame. Do not use a sphere mesh (seams and pole pinching) — the fullscreen shader is mandatory.
- `ScaleGestureDetector` + `GestureDetector` fight over events: feed both from `onTouchEvent`, ignore scrolls while `isInProgress`.
- A decoded 4096×2048 bitmap is 32 MB: decode on IO, upload, recycle, never keep in a ViewModel.
- Mip seam: without the derivative trick a bright vertical line appears at yaw ±180°.
- Compose `AndroidView` must forward lifecycle events or the GL thread leaks.

## 6. FILES
`core/viewer/ViewerMath.kt` (+ test), `app/viewer/gl/{ShaderSources,GlUtil,PanoRenderer,PanoGlView,TextureLoader,TestPanoramaGenerator,PanoSource}.kt`, `app/viewer/ViewerController.kt`, `app/ui/viewer/{ViewerScreen,ViewerViewModel}.kt`, modify `nav/AppNavHost.kt`, `ui/home/HomeScreen.kt` (debug action), `strings.xml`.

## 7. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` succeed; all `ViewerMath` tests pass.
2. Home → "Open test panorama": you see **N at the centre** with correct (non-mirrored) text; dragging left reveals E; a full 360° pan returns to N; **no vertical line at S (yaw ±180°)**; looking straight up/down shows the UP/DOWN caps without pinching glitches beyond normal equirect stretch.
3. Pinch zooms between 30° and 110°; double-tap toggles; fling decays smoothly; the HUD shows ≥ 55 fps on a mid-range phone.
4. Rotate the phone and press Home→return (context loss): the view comes back without a crash and without keeping a CPU copy of the bitmap (Android Studio Memory profiler: no 32 MB bitmap retained).
5. Gallery → tap a DONE demo card → the viewer opens the test pattern (debug); in a release build it shows "Nothing to show".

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
