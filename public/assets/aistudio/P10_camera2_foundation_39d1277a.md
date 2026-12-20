# PROMPT 10 / 27 — Camera2 foundation: camera choice, intrinsics, live preview, permission gate, Camera diagnostics screen
> Part B · Guided capture engine · Prerequisite: prompt 09 complete (both milestones) · Output: ~18 files · No still capture yet (step 11)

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
The capture screen works end-to-end with `FakeCameraGateway` and `SimulatedPreview` (step 9). `CameraGateway`, `CameraInfo`, `CaptureOptions` exist. `PermissionHelpers` exist (step 5). There is NO Camera2 code and the manifest has no CAMERA permission.

## 2. YOUR TASK (this prompt only)
Build everything about the real camera EXCEPT taking stills: (a) pure-Kotlin camera geometry in `:core` (intrinsics, FOV, size choice, camera choice, cover-fit) with exact tests; (b) `CameraCapabilities` (reads `CameraCharacteristics` into plain data); (c) `Camera2Controller` (open/close, session with a preview surface plus room for extra output surfaces, repeating preview request, live metadata, AWB lock); (d) `CameraPreview` composable; (e) `CameraPermissionGate`; (f) a **Camera diagnostics** screen (route `settings/camera`) so the human can verify all of it on the phone.

## 3. CONTRACTS (copy exactly)
### CONTRACT `nav_settings` — navigation routes, deep link, settings keys, UI rules

**Routes (`Routes.kt`, Navigation Compose, string routes):** `home`, `gallery`, `viewer/{sessionId}`, `capture`, `queue`, `settings`, `settings/licenses`, `onboarding`, and `settings/camera` (camera diagnostics; **created by step 10 — earlier steps must not create it**). Start destination: `onboarding` on first run (flag `onboarding_done`), else `home`. Deep link: `spherecam://viewer/{sessionId}` (declared in the manifest on `MainActivity` and in the `viewer` composable's `deepLinks`). Capture and viewer hide the system bars (immersive) and restore them on exit. Predictive back must work everywhere (`enableEdgeToEdge()` in `MainActivity`; targetSdk 36 enforces edge-to-edge).

**Settings (`SettingsRepository`, Jetpack DataStore Preferences; defaults in parentheses):**
`default_preset` (`HIGH`), `jpeg_quality` (`-1` = use the preset default), `keep_raw_frames` (`true`), `awb_lock` (`true`), `hdr_enabled` (`false`), `location_tagging` (`false`; strictly optional, never requested unless the user turns it on), `haptics` (`true`), `shutter_sound` (`false`), `grid_density` (`NORMAL` | `DENSE`), `stitch_only_charging` (`false`), `viewer_gyro_default` (`false`), `onboarding_done` (`false`), `last_seen_version` (`""`).

**UI rules:** dark-first Material 3 theme (also a light theme); every screen handles loading / empty / error states; all user-visible strings in `res/values/strings.xml` (no hard-coded literals in composables) so that a Bangla `values-bn` can be added in step 25; touch targets ≥ 48 dp; contentDescription on every icon button; no network access anywhere (the app declares NO `INTERNET` permission).

**Capture UI vocabulary (used by steps 8–12):** *reticle* = fixed crosshair at screen centre; *target* = a planned node projected on screen; *current target* = the next uncaptured node; *ring* = a latitude row of nodes (ring 0 = horizon, +1/+2 = up, −1/−2 = down, zenith/nadir = single-node rings); states: `IDLE → READY → HOLDING → CAPTURING → COOLDOWN → (next target | FINISHED)`.

**Verified Camera2 facts (from the platform documentation) you must respect:**
- `LENS_INTRINSIC_CALIBRATION` = `[f_x, f_y, c_x, c_y, s]` in pixels, in the coordinate system of `SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE` (origin = its top-left). It describes the ideal pinhole BEFORE `LENS_DISTORTION` is applied; processed outputs are expressed in `SENSOR_INFO_ACTIVE_ARRAY_SIZE` coordinates. Devices without distortion-correction control must have active array = pre-correction array.
- `SENSOR_INFO_PHYSICAL_SIZE` is the physical size of the full pixel array (`SENSOR_INFO_PIXEL_ARRAY_SIZE`), in mm.
- `SENSOR_INFO_TIMESTAMP_SOURCE` is `REALTIME` (comparable to `SystemClock.elapsedRealtimeNanos()` and to `SensorEvent.timestamp`) or `UNKNOWN` (NOT comparable).
- `CONTROL_AWB_LOCK_AVAILABLE` exists since API 23; `DISTORTION_CORRECTION_AVAILABLE_MODES` lists OFF only on unsupported devices, otherwise OFF/FAST/HIGH_QUALITY; `LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION` lists only OFF when OIS is unsupported.
- API gates (minSdk 26): `SessionConfiguration`/`OutputConfiguration`/`openCamera(…, Executor, …)` need API 28 (else use the deprecated Handler overloads with `@Suppress("DEPRECATION")`); `CONTROL_ZOOM_RATIO` API 30 (else set `SCALER_CROP_REGION` to the active array); distortion-correction keys API 28. Guard every call with `Build.VERSION.SDK_INT`.

## 4. REQUIREMENTS — core (`core/camera/`, JVM tests with the exact numbers shown)
Constants (each commented): `MAIN_CAMERA_TARGET_EQ35_MM = 26.0`, `MIN_SENSOR_PIXELS = 5_000_000`, `MAX_STILL_PIXELS = 13_000_000`, `ASPECT_TOLERANCE = 0.01`, `PREVIEW_MAX_LONG_SIDE = 1920`, `FALLBACK_HFOV_DEG = 66.0`, `FULL_FRAME_DIAGONAL_MM = 43.2666`.
1. `PixelRect(left, top, width, height)`, `PixelSize(width, height)`, `enum IntrinsicsSource { LENS_INTRINSIC_CALIBRATION, PHYSICAL_FOCAL_LENGTH, ASSUMED_FOV }`, `Intrinsics(fx, fy, cx, cy, source)`.
2. `intrinsicsFromCalibration(calib, preCorrection, active, jpegW, jpegH): Intrinsics?` — null when `calib.size < 4`, any value non-finite or fx/fy ≤ 0, `active` size ≠ `preCorrection` size, or the JPEG aspect differs from the array aspect by more than `ASPECT_TOLERANCE`. Otherwise translate `c` by `−(active.left − pre.left, active.top − pre.top)` and scale everything by `jpegW / pre.width`. Tests: `[3125,3125,2000,1500,0]`, arrays 4000×3000, JPEG 4000×3000 → unchanged; JPEG 2000×1500 → `[1562.5,1562.5,1000,750]`; active 3840×2880 vs pre 4000×3000 → null.
3. `intrinsicsFromPhysical(focalMm, physW, physH, pixelArray, active, jpegW, jpegH): Intrinsics?`: `fx = focalMm / (physW/pixelW) · jpegW/active.width`, same for `fy`, `c` = image centre. Test: 5.0 mm, 6.4×4.8 mm, array 4000×3000, JPEG 4000×3000 → fx = fy = 3125; JPEG 2000×1500 → 1562.5.
4. `intrinsicsFromAssumedHFov(hfovDeg, jpegW, jpegH)`; `resolveIntrinsics(...)` tries calibration → physical → assumed, in that order.
5. `fovDeg(focalPx, sizePx) = 2·atan(size/2/f)`: fx 3125 on 4000 → 65.24°, on 3000 (fy) → 51.28° (±0.01). `portraitFov(hfovStored, vfovStored, sensorOrientation): Pair`: 90/270 swap, 0/180 keep (65.24/51.28 with 90 → portraitH 51.28, portraitV 65.24); other values → `IllegalArgumentException`.
6. `equivalentFocal35mm(focalMm, physW, physH)` = `focalMm·43.2666/hypot(physW,physH)` → 27.04 for 5.0 mm on 6.4×4.8.
7. `chooseStillSize(sizes, targetAspect): PixelSize` — keep sizes whose aspect is within tolerance, pick the largest area ≤ `MAX_STILL_PIXELS`; if none, the smallest above the cap; empty → `IllegalArgumentException`. Test: `[4000×3000, 4032×3024, 8000×6000, 4000×2250, 1920×1080, 4608×3456]`, aspect 4/3 → 4032×3024.
8. `choosePreviewSize(sizes, targetAspect)` — same aspect, largest with long side ≤ `PREVIEW_MAX_LONG_SIDE`; fallback = closest aspect. Test: `[1920×1440, 1440×1080, 1280×960, 640×480, 1920×1080]`, 4/3 → 1920×1440. `previewContentSizePortrait(previewW, previewH, sensorOrientation)`: swap for 90/270 (1440×1080, 90 → 1080×1440).
9. `coverFit(viewW, viewH, contentW, contentH): CoverFit(width, height, offsetX, offsetY)` (scale = max of the two ratios, centred). Tests: view 1080×2400, content 1080×1440 → 1800×2400, offsetX −360; view 1080×1800 → 1350×1800, offsetX −135.
10. `CameraCandidate(id, facingBack, backwardCompatible, focalLengthsMm, physW, physH, pixelW, pixelH)` and `selectMainBackCamera(list)`: only back-facing, backward-compatible, ≥ `MIN_SENSOR_PIXELS`; score = |eq35(first focal length) − 26|, ties → more pixels → lower id string. Test: ids "0" (5.0 mm, 6.4×4.8 → 27.04), "2" (2.2 mm, 4.8×3.6 → 15.86), "3" (9.0 mm, 5.6×4.2 → 55.63) → "0"; a front camera and a depth camera (not backward-compatible) never win; empty → null.

## 5. REQUIREMENTS — app
1. **Manifest:** `<uses-permission android:name="android.permission.CAMERA"/>`; `<uses-feature android.hardware.camera required="true"/>`, `…camera.autofocus required="false"`, `…sensor.accelerometer required="true"`, `…sensor.gyroscope required="false"`. Still NO `INTERNET`.
2. **`CameraCapabilities.kt`:** `data class CameraDescription(candidate, sensorOrientation, activeArray, preCorrectionArray, pixelArray, physicalSize, hardwareLevel, capabilities, awbLockAvailable, oisModes, distortionModes, afModes, fpsRanges, timestampSource, calibration: DoubleArray?, jpegSizes, previewSizes)`; `CameraCapabilities.describeAll(manager)`, `.pickMain(manager): CameraDescription?` using `selectMainBackCamera`, and `.resolve(description): ResolvedCamera(stillSize, previewSize, intrinsics, hfovDeg, vfovDeg, portraitHFovDeg, portraitVFovDeg)` using the core functions (aspect = active array aspect).
3. **`Camera2Controller.kt`:** one `HandlerThread("SphereCam-Camera")`; `suspend fun open(description)` (wraps `openCamera` with `suspendCancellableCoroutine`; close the device if cancelled); `fun setPreviewSurface(surface: Surface?)`; constructor parameter `extraSurfaces: () -> List<Surface>` (empty now; step 11 passes the JPEG `ImageReader` surface); session (re)creation whenever the preview surface or extras change; repeating `TEMPLATE_PREVIEW` request: `CONTROL_MODE_AUTO`, AF `CONTINUOUS_PICTURE` when listed, AE on, AWB auto + `CONTROL_AWB_LOCK` from `setAwbLock(Boolean)`, video stabilization OFF, optical stabilization OFF when listed (decision: geometry predictability for stitching; record it in the REPORT), zoom ratio 1 (API 30+) or full-array crop, AE target FPS range = the range with the highest upper bound ≤ 30 and, among those, the lowest lower bound. `state: StateFlow<ControllerState>` (`Closed, Opening, Previewing, Error(reason: CameraUnavailableReason)`), `live: StateFlow<LiveInfo(exposureTimeNs, iso, aeState, afState, awbState, focusDistanceDiopters)>` published at most every 200 ms from `onCaptureCompleted`, `suspend fun awaitAwbConverged(timeoutMs = 1500): Boolean`, `fun close()` (idempotent: session, device, thread, surfaces). Map `CameraAccessException`, `SecurityException` and `StateCallback.onError` codes to `CameraUnavailableReason`.
4. **`CameraPreview.kt`:** Compose `AndroidView` with a `TextureView`; on `onSurfaceTextureAvailable` set the default buffer size to the chosen preview size and call `controller.setPreviewSurface(Surface(texture))`; on destroy call it with `null` and release the `Surface`. Size the view with `coverFit` using `previewContentSizePortrait`, centre it and clip the container, so the visible FOV matches the cover-fit maths of step 8 (still and preview share the same aspect — never mix aspects). The screen is portrait-locked; do not add rotation matrices.
5. **`CameraPermissionGate.kt`:** wraps content; granted → content; first time → rationale panel + "Allow camera"; denied → explanation + retry; permanently denied → "Open settings" (step-5 helpers); re-checks on `ON_RESUME`.
6. **Camera diagnostics (`ui/settings/camera/CameraCheckScreen.kt` + ViewModel):** new route `settings/camera`, row "Camera diagnostics" in Settings (About section). Inside the permission gate: a 3:4 live preview and a monospace report: camera id, 35 mm equivalent, hardware level, still size, preview size, intrinsics + source, h/v FOV (stored and portrait), number of planned frames for that FOV (`GridPlanner`, NORMAL density), timestamp source, AWB-lock availability, OIS and distortion modes, live exposure (as `1/N s`), ISO, AE/AF/AWB states; "Copy report" button (clipboard); lifecycle: open on `ON_START`, `close()` on `ON_STOP`. Add `AppContainer.cameraManager`.
7. Strings in `strings.xml`; contentDescriptions; nothing blocks the main thread (characteristics reads on `Dispatchers.Default`).

## 6. PITFALLS
- Never leave a `CameraDevice`/`CameraCaptureSession`/`Surface` open after `ON_STOP`; test by pressing Home during the preview and returning.
- All `CameraCharacteristics` keys can be null: handle every one, never `!!`.
- Do not request JPEG sizes with a different aspect than the preview.
- `onSurfaceTextureAvailable` can fire before the camera is open and after it closed; the controller must tolerate both orders.
- No still capture, no ImageReader, no EXIF work in this step.

## 7. FILES
`core/camera/{CameraGeometry,CameraSelection,CoverFit}.kt` + tests, `app/camera/{CameraCapabilities,Camera2Controller,LiveInfo}.kt`, `app/ui/capture/{CameraPreview,CameraPermissionGate}.kt`, `app/ui/settings/camera/{CameraCheckScreen,CameraCheckViewModel}.kt`, `nav/{Routes,AppNavHost}.kt`, `ui/settings/SettingsScreen.kt` (row), `AppContainer.kt`, `AndroidManifest.xml`, `strings.xml`.

## 8. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` pass; every number in section 4 is asserted.
2. Phone: Settings → Camera diagnostics → permission flow works (deny, deny-forever, grant); the preview is upright and fills the 3:4 box; the report shows plausible intrinsics (fx ≈ 0.7–1.0 × image width), FOV 60–80° horizontal for the main camera, planned frames 25–40.
3. Press Home and return: preview resumes; `adb shell dumpsys media.camera` shows no client while the app is in the background.
4. Revoking the permission in system settings and returning shows the gate again.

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
