# PROMPT 11 / 27 — Camera2 gateway: still capture, timestamps, real camera in the capture screen
> Part B · Guided capture engine · Prerequisite: prompts 09 and 10 verified on the phone · Output: ~12 files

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
`Camera2Controller` previews and reports live metadata; `CameraCapabilities.resolve` gives still size, intrinsics and FOVs; `CameraPermissionGate` and `CameraPreview` exist. The capture screen (step 9) still uses `FakeCameraGateway` and `SimulatedPreview`. `CameraGateway`/`ShutterPort`/`StillResult` are defined (step 9).

## 2. YOUR TASK (this prompt only)
Implement `Camera2Gateway : CameraGateway` — real JPEG stills with full metadata — and put it into the capture screen: real preview instead of `SimulatedPreview`, permission gate, error panels, AWB locking at capture start, and make the fake camera debug-only.

## 3. CONTRACTS (copy exactly)
### CONTRACT `session_json` — `session.json` schema v1 (Kotlin `kotlinx-serialization` ⇄ C++ `nlohmann/json`; camelCase; unknown fields must be ignored; missing optional fields = null)

```json
{
  "schemaVersion": 1,
  "sessionId": "20261122T101530Z_ab12cd",
  "createdAtEpochMs": 1795000000000,
  "appVersion": "1.0.0",
  "status": "CAPTURING",
  "device": { "manufacturer": "Xiaomi", "model": "23049PCD8G", "androidSdk": 34 },
  "camera": {
    "cameraId": "0", "sensorOrientation": 90,
    "imageWidth": 4000, "imageHeight": 3000,
    "fxPx": 3080.0, "fyPx": 3080.0, "cxPx": 2000.0, "cyPx": 1500.0,
    "intrinsicsSource": "LENS_INTRINSIC_CALIBRATION",
    "hfovDeg": 66.0, "vfovDeg": 51.9
  },
  "imu": { "sensorType": "GAME_ROTATION_VECTOR", "worldFrame": "GAME", "gyroTrustworthy": true },
  "capture": {
    "awbLocked": true, "hdr": false, "jpegQuality": 95, "keepRawFrames": true,
    "overlapTarget": 0.30, "gridVersion": 1,
    "portraitHFovDeg": 51.9, "portraitVFovDeg": 66.0,
    "startHeadingDeg": 123.4, "plannedFrameCount": 28
  },
  "frames": [
    {
      "id": 0, "nodeId": "r0c0", "ring": 0, "index": 0,
      "plannedYawDeg": 0.0, "plannedPitchDeg": 0.0,
      "file": "frames/f000.jpg",
      "exposureFiles": null,
      "quat": { "w": 1.0, "x": 0.0, "y": 0.0, "z": 0.0 },
      "capturedAtElapsedNs": 123456789,
      "exposureTimeNs": 8000000, "iso": 100, "focusDistanceDiopters": 0.0,
      "neighbors": [ { "id": 1, "overlap": 0.31 }, { "id": 9, "overlap": 0.12 } ]
    }
  ],
  "output": null
}
```
`output` once stitched: `{ "mediaUri": "content://media/...", "width": 8192, "height": 4096, "preset": "ULTRA", "jpegQuality": 98, "viewerProxy": "out/pano_view.jpg", "thumb": "out/pano_thumb.jpg", "stitchedAtEpochMs": 1795000999999, "heading": { "initialViewHeadingDeg": 12.5, "poseHeadingDeg": null } }`.

**Rules**
- `status` ∈ `CAPTURING | CAPTURED | QUEUED | STITCHING | DONE | FAILED | CANCELLED`. Only forward transitions, except `FAILED/CANCELLED → QUEUED` (retry) and `DONE → QUEUED` (re-stitch).
- `file` / `exposureFiles` / `viewerProxy` / `thumb` are paths relative to the session directory. No absolute paths in the JSON.
- `imageWidth/imageHeight` are the stored JPEG pixel dimensions (sensor layout, usually landscape). `fxPx…cyPx` refer to that resolution (OpenCV pinhole). `intrinsicsSource` ∈ `LENS_INTRINSIC_CALIBRATION | PHYSICAL_FOCAL_LENGTH | ASSUMED_FOV`.
- `capture.startHeadingDeg` = IMU-world compass-style heading (degrees clockwise from +Y) of the camera when capture started; planned node yaw `y` points at world heading `startHeadingDeg + y`. `portraitH/VFovDeg` are the upright-portrait FOVs given to the planner (see step 7).
- `imu.worldFrame` = `ENU` only for `ROTATION_VECTOR` (X east, Y north); `GAME` otherwise (arbitrary yaw). `gyroTrustworthy=false` when only the magnetometer-based sensor existed — the stitcher then trusts IMU orientations less.
- `quat` is `R_W_from_D` per CONTRACT `frames`. Written ONCE per frame at capture time (average of the samples inside the exposure window).
- `neighbors` is computed at finalize time from the ACTUAL captured quaternions by geometric overlap (see step 7): symmetric, ≤ 8 entries, each `overlap` ∈ [0.08, 1], sorted by overlap descending, includes 0°/360° wrap neighbours and pole frames automatically.
- Frame `id` equals the index in `frames[]` and is never reused (undo removes the last frame; the next capture reuses that id only if the removed file was deleted).
- Writes are atomic (temp file in the same directory → fsync → rename). The file is rewritten after every captured frame so a crash loses at most one frame.

**Interface additions (give them default no-op bodies so `FakeCameraGateway` keeps compiling, and keep the old members unchanged):**
```kotlin
interface CameraGateway : ShutterPort {            // existing members unchanged, plus:
    val previewSize: StateFlow<PixelSize?>         // null = no real preview (UI shows SimulatedPreview)
    fun setPreviewSurface(surface: Surface?)       // Fake: no-op
    suspend fun beginCapture()                     // locks AWB (if options.awbLock && available) after awaitAwbConverged; Fake: no-op
    fun endCapture()                               // unlocks
}
```

## 4. REQUIREMENTS
1. **`Camera2Gateway`:** `open(options)`: check the permission (else `CameraUnavailableException(NO_PERMISSION)`), `CameraCapabilities.pickMain`, `resolve`, create a JPEG `ImageReader(stillW, stillH, ImageFormat.JPEG, maxImages = 2)` on the camera `Handler`, start `Camera2Controller` with `extraSurfaces = { listOf(reader.surface) }`, return a `CameraInfo` filled from the resolution (`intrinsicsSource` as the enum name, portrait FOVs from `portraitFov`). `liveExposureTimeNs` mirrors `controller.live`. `close()` releases reader, controller, thread.
2. **`takeStill(request)`:** build `TEMPLATE_STILL_CAPTURE` with: `CONTROL_CAPTURE_INTENT_STILL_CAPTURE`, same AE/AF/AWB-lock/zoom/stabilization settings as the preview, `JPEG_ORIENTATION = 0` (frames are stored in sensor layout — CONTRACT `session_json`), `JPEG_QUALITY = options.jpegQuality`, `JPEG_THUMBNAIL_SIZE` (0,0) when supported, `DISTORTION_CORRECTION_MODE = HIGH_QUALITY` on API 28+ when listed (so the pinhole intrinsics apply). Use `session.capture(...)` with a callback: wait for BOTH the `TotalCaptureResult` and the `Image` (use two `CompletableDeferred`s), with a 4 s `withTimeout` → `CaptureFailedException("TIMEOUT")`. Write the JPEG bytes (`planes[0].buffer`) with the step-7 `AtomicFile` helper (temp → fsync → rename) to `request.destination`, ALWAYS `image.close()` in `finally`. Only one still in flight (mutex). `onCaptureFailed` → `CaptureFailedException("CAMERA_FAILED_" + reason)`. Drain stale images in the reader before each request.
3. **Metadata → `StillResult`:** `exposureTimeNs = SENSOR_EXPOSURE_TIME`, `iso = SENSOR_SENSITIVITY`, `focusDistanceDiopters = LENS_FOCUS_DISTANCE` (0.0 if null), `sensorTimestampNs = SENSOR_TIMESTAMP`, `timestampsComparable = (SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME)`; any null falls back to a documented default and is logged once. Pure helper in `:core` (`StillMetadataMapper`) with tests: null exposure → 0, unknown source → `timestampsComparable=false`.
4. **`beginCapture()/endCapture()`:** called by `CaptureViewModel` at Start and when capture ends (finish, discard, leave). AWB lock only when `awb_lock` is on and `CONTROL_AWB_LOCK_AVAILABLE`; `session.capture.awbLocked` must record what really happened (update the session factory to take it from the gateway: add `val awbLockedActual: Boolean` to the gateway).
5. **Capture screen integration:** `AppContainer.cameraGateway()` returns `Camera2Gateway` in all builds; `FakeCameraGateway` only when `BuildConfig.DEBUG && DebugFlags.useFakeCamera` (new flag, default = emulator). In `CaptureScreen`: wrap the content in `CameraPermissionGate` when the gateway is real; use `CameraPreview` when `previewSize != null`, else `SimulatedPreview`; `CameraUnavailableException` reasons map to ERROR stage texts (`capture_error_camera_in_use`, `…_disabled`, `…_no_camera`, `…_unknown`) with a Retry button; the debug exposure chips only act on the fake camera. `CaptureViewModel` calls `beginCapture()` at Start; READY stage opens the gateway so the preview is live before Start.
6. **Timestamp diagnostics (debug builds):** the HUD shows, after each shot, `Δt = sensorTimestamp − newest IMU sample timestamp` in ms when comparable (expect |Δt| < 150 ms); log to Logcat tag `SphereCamCapture`.
7. **Tests:** `StillMetadataMapperTest`; a `:core` test for the file-name/relative-path helper `frames/f%03d.jpg`; everything Android-only is listed under NOT VERIFIED in the REPORT.

## 5. PITFALLS
- `JPEG_ORIENTATION` must stay 0 and the EXIF orientation of the file must be 1 — never rotate frames.
- Never hold more than 2 `Image`s; never copy the JPEG into a `Bitmap`.
- A still request while the session is being reconfigured fails: serialise with the controller (a `Mutex` shared by `takeStill`, surface changes and `close`).
- Do not change the blur budget, the planner or the state machine here.
- Camera closed on `ON_STOP`: an in-flight shot must fail cleanly (`ShotFailed`), not crash.

## 6. FILES
`core/capture/StillMetadataMapper.kt` + tests, `app/camera/{Camera2Gateway,CameraGateway(modify),FakeCameraGateway(modify)}.kt`, `app/data/CaptureSessionFactory.kt` (modify), `app/ui/capture/{CaptureScreen,CaptureViewModel,CapturePanels}.kt` (modify), `AppContainer.kt`, `strings.xml`.

## 7. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` pass.
2. Phone: Capture shows the real preview with targets locked to the world; 28 real JPEGs land in `files/sessions/<id>/frames/` (4000×3000-class), `session.json` shows real `exposureTimeNs`, `iso`, `fxPx`, `intrinsicsSource`, and `capture.awbLocked`.
3. `adb exec-out run-as app.spherecam.debug cat files/sessions/<id>/frames/f000.jpg > f000.jpg` opens upright-in-sensor-layout (landscape) with EXIF orientation 1.
4. Debug HUD `Δt` stays within ±150 ms on a phone whose timestamp source is REALTIME.
5. Denying the permission shows the gate; pressing Home mid-capture pauses, returning resumes; no crash when the camera is taken by another app.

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
