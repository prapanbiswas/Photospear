# PROMPT 09 / 27 — Capture screen in simulation mode: runner, fake camera, overlay UI
> Part B · Guided capture engine · Prerequisite: prompts 06–08 pass their tests · Output: ~22 files (core runner + Compose UI; NO real camera yet)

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
`:core` has the math, planner, adjacency, session store, `CaptureStateMachine`, `CaptureSession`, `QuatAverager`, `OverlayProjection`, `NodeMath`, and the test helper `ScriptedSweep`. `:app` has Home/Gallery on real session files, the viewer, settings (`SettingsRepository`/`AppSettings`), `OrientationProvider` (real + simulated), `AppContainer`. The route `capture` still shows `ComingNextScreen`. There is no camera code.

## 2. YOUR TASK (this prompt only)
Make the whole capture experience work **without a camera**: (a) a pure-Kotlin coroutine **`CaptureRunner`** in `:core` that glues sensor samples → state machine → shutter → session files (JVM-tested with virtual time); (b) a **`CameraGateway`** interface plus a **`FakeCameraGateway`** that writes placeholder JPEGs; (c) the complete **capture UI**: overlay, HUD, mini-map, ready / leave / review / saved flows. On a real phone the human moves the phone and sees targets fire (real sensors + fake camera); on an emulator simulated sensors + an auto-demo do the same. Steps 10–11 will replace only the fake gateway and the preview layer.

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

### CONTRACT `runtime_files` — on-device directories and files (all under `context.filesDir`, i.e. private; nothing here needs a storage permission)

```
sessions/<sessionId>/
  session.json                      (CONTRACT session_json; single source of truth for a session)
  frames/f000.jpg f001.jpg …        (JPEG, sensor layout, EXIF orientation 1)
  frames/f000_m2.jpg f000_p2.jpg    (HDR bracket frames −2EV/+2EV; only when capture.hdr=true; step 24)
  thumb_capture.jpg                 (≤ 512 px coverage thumbnail written when capture finishes)
  work/                             (stitcher scratch; safe to delete at any time)
    stage.json                      checkpoint ledger: {"requestHash":"…","stages":{"FEATURES":"DONE",…}}
    fused/f000.jpg                  HDR-fused frames (step 24)
    features/f000.feat  matches.bin  cameras.json  gains.bin  seams/s000.png  tiles/t_r00_c00.rgb
  out/
    pano.jpg                        full-resolution result (before/after copy to MediaStore)
    pano_view.jpg                   viewer proxy, ≤ 4096×2048, JPEG q90
    pano_thumb.jpg                  512×256 gallery thumbnail
  stitch_report.json                timings, peak RSS, counts, warnings, error (written by the engine)
queue/queue.json                    job queue (CONTRACT service_ipc) — written ONLY by the :stitcher process
queue/queue.json.tmp                temp for atomic write
logs/stitcher.log                   rolling debug log (≤ 1 MB, 2 files), for "Share diagnostics"
```
- Gallery = scan `sessions/*/session.json` (cache by `lastModified`). There is NO separate index file.
- Final export copy: MediaStore `Pictures/SphereCam/SphereCam_<yyyyMMdd_HHmmss>.jpg`, written with `IS_PENDING=1` then `0`. `session.output.mediaUri` stores the content Uri.
- `keepRawFrames=false` ⇒ after a successful export delete `frames/` and `work/`, keep `session.json`, `out/pano_view.jpg`, `out/pano_thumb.jpg`.
- Free-space rule (preflight): need ≥ `frames size + 3.6 × canvasWidth × canvasHeight bytes (3.0 raw tiles + 0.6 output JPEG) + 200 MB`; otherwise fail early with error `NO_SPACE`.

### CONTRACT `nav_settings` — navigation routes, deep link, settings keys, UI rules

**Routes (`Routes.kt`, Navigation Compose, string routes):** `home`, `gallery`, `viewer/{sessionId}`, `capture`, `queue`, `settings`, `settings/licenses`, `onboarding`, and `settings/camera` (camera diagnostics; **created by step 10 — earlier steps must not create it**). Start destination: `onboarding` on first run (flag `onboarding_done`), else `home`. Deep link: `spherecam://viewer/{sessionId}` (declared in the manifest on `MainActivity` and in the `viewer` composable's `deepLinks`). Capture and viewer hide the system bars (immersive) and restore them on exit. Predictive back must work everywhere (`enableEdgeToEdge()` in `MainActivity`; targetSdk 36 enforces edge-to-edge).

**Settings (`SettingsRepository`, Jetpack DataStore Preferences; defaults in parentheses):**
`default_preset` (`HIGH`), `jpeg_quality` (`-1` = use the preset default), `keep_raw_frames` (`true`), `awb_lock` (`true`), `hdr_enabled` (`false`), `location_tagging` (`false`; strictly optional, never requested unless the user turns it on), `haptics` (`true`), `shutter_sound` (`false`), `grid_density` (`NORMAL` | `DENSE`), `stitch_only_charging` (`false`), `viewer_gyro_default` (`false`), `onboarding_done` (`false`), `last_seen_version` (`""`).

**UI rules:** dark-first Material 3 theme (also a light theme); every screen handles loading / empty / error states; all user-visible strings in `res/values/strings.xml` (no hard-coded literals in composables) so that a Bangla `values-bn` can be added in step 25; touch targets ≥ 48 dp; contentDescription on every icon button; no network access anywhere (the app declares NO `INTERNET` permission).

**Capture UI vocabulary (used by steps 8–12):** *reticle* = fixed crosshair at screen centre; *target* = a planned node projected on screen; *current target* = the next uncaptured node; *ring* = a latitude row of nodes (ring 0 = horizon, +1/+2 = up, −1/−2 = down, zenith/nadir = single-node rings); states: `IDLE → READY → HOLDING → CAPTURING → COOLDOWN → (next target | FINISHED)`.

**Interfaces defined in this step (exact names and shapes):**
```kotlin
// core/capture/ShutterPort.kt
interface ShutterPort {
    /** Writes the JPEG to request.destination (temp file in the same dir, then rename) and returns its metadata.
     *  Throws CaptureFailedException on failure. Must be cancellable. */
    suspend fun takeStill(request: StillRequest): StillResult
}
data class StillRequest(val frameId: Int, val nodeId: Int, val destination: java.io.File, val relativeFile: String)
class CaptureFailedException(val reason: String, cause: Throwable? = null) : Exception(reason, cause)

// app/camera/CameraGateway.kt
data class CaptureOptions(val awbLock: Boolean, val hdr: Boolean, val jpegQuality: Int)
data class CameraInfo(
    val cameraId: String, val sensorOrientation: Int,
    val imageWidth: Int, val imageHeight: Int,                 // stored JPEG size (sensor layout)
    val fxPx: Double, val fyPx: Double, val cxPx: Double, val cyPx: Double,
    val intrinsicsSource: String,                              // LENS_INTRINSIC_CALIBRATION | PHYSICAL_FOCAL_LENGTH | ASSUMED_FOV
    val hfovDeg: Double, val vfovDeg: Double,                  // along stored width / height
    val portraitHFovDeg: Double, val portraitVFovDeg: Double,  // upright phone: planner input (step 7 rule)
)
enum class CameraUnavailableReason { NO_PERMISSION, NO_CAMERA, IN_USE, DISABLED, UNKNOWN }
class CameraUnavailableException(val reason: CameraUnavailableReason, cause: Throwable? = null) : Exception(reason.name, cause)
interface CameraGateway : ShutterPort {
    suspend fun open(options: CaptureOptions): CameraInfo
    val liveExposureTimeNs: StateFlow<Long>                    // newest preview exposure; 0 = unknown
    fun close()
}
```
`FakeCameraGateway` reports: id `"sim"`, sensorOrientation 90, 4000×3000, fx = fy = 3080, c = (2000, 1500), `ASSUMED_FOV`, hFOV 66.0 / vFOV 51.9, **portrait 51.9 × 66.0** (consistent with fx = 3080; this gives the same 28-node plan as the step-7 table), exposure default 1/100 s (`10_000_000` ns). It writes an **800×600** placeholder JPEG (gradient + big frame number, `Bitmap` + `Canvas`, quality 80, on the IO dispatcher, temp file → rename) after a 120 ms delay, returns `sensorTimestampNs = null`, `timestampsComparable = false`, `iso = 100`, `focusDistanceDiopters = 0.0`. Debug hooks: `failNextShot()` and `setExposureNs(Long)`. Sessions it creates carry `camera.cameraId = "sim"`, `device.manufacturer = "SimulatedCamera"` so nobody mistakes them for real data. (Step 11 makes it debug-only.)

**Runner API (exact):**
```kotlin
class CaptureRunner(
    scope: CoroutineScope, plan: GridPlan, startHeadingDeg: Double,
    initialSession: SessionFile, store: SessionStore, shutter: ShutterPort,
    exposureNs: () -> Long, fxPx: Double, nowMs: () -> Long, ioDispatcher: CoroutineDispatcher,
) {
    val snapshot: StateFlow<CaptureSnapshot>
    val events: SharedFlow<CaptureEvent>                 // replay 0, extraBufferCapacity 64, never suspends the producer
    fun start(orientation: Flow<OrientationInput>)       // call once; later use pause()/resume()
    fun pause()                                          // cancels the sensor collection (unregisters sensors); machine state is kept
    fun resume()                                         // re-collects the same flow
    fun manualShutter()
    suspend fun undo(): Boolean
    suspend fun finish(force: Boolean): FinishOutcome
    suspend fun discard()                                // stop + delete the session directory
    fun stop()                                           // cancel all children, keep files
}
data class CaptureSnapshot(val q: Quat?, val timestampNs: Long, val ui: CaptureUiState, val footprints: List<Footprint>)
data class Footprint(val frameId: Int, val nodeId: Int, val corners: List<Vec3>)  // 4 world directions: TL, TR, BR, BL
sealed interface CaptureEvent { data class HoldStarted(val nodeId: Int); data class ShutterFired(val nodeId: Int);
    data class ShotSaved(val frameId: Int, val capturedCount: Int); data class ShotFailed(val reason: String);
    data object AllNodesCaptured; data class SensorStalled(val stalled: Boolean) }          // each `: CaptureEvent`
sealed interface FinishOutcome { data object Busy; data class TooFewFrames(val count: Int);
    data class NeedsReview(val report: FinishReport); data class Finished(val report: FinishReport, val session: SessionFile) }  // each `: FinishOutcome`
```
Footprint corners = `forward ± tanH·right ± tanV·up` from the captured frame's quaternion basis (`CameraBasis`, step 7) with `tanH/tanV` from the plan's portrait FOVs; the list is rebuilt only when a frame is added or removed.

## 4. REQUIREMENTS — core
1. **Runner behaviour.** ONE processing coroutine consumes an unlimited `Channel<Msg>` (samples, stall flag, shutter result, manual, undo, finish); all `CaptureStateMachine`/`CaptureSession` access happens there (thread confinement). Per sample: `maxSpeed = BlurBudget.maxAngularSpeedRadPerSec(exposureNs(), fxPx)`, `session.onSample`, `machine.onOrientation`; publish a new `snapshot` when the UI state changed, a command was emitted, or ≥ 16 ms of sample time passed since the last publish. `FireShutter(nodeId)` → launch the shutter in `scope` with `frameId = session.frames.size`, `destination = store.frameFile(sessionId, frameId)`, `relativeFile = "frames/f%03d.jpg"`; a result or failure returns to the loop as a message. Time given to the machine is ALWAYS the newest sample timestamp, never a separate clock.
2. **After a shot:** `session.addFrame(...)` → persist `session.toSessionFile(base)` with `store.write` on `ioDispatcher` (awaited inside the loop) → only then `machine.onShutterCompleted`. If persisting throws, remove the record, delete the JPEG, call `machine.onShutterFailed(nodeId, "STORAGE", t)` and emit `ShotFailed("STORAGE")`. A `CaptureFailedException` (or any non-cancellation exception) from the shutter → `machine.onShutterFailed` + `ShotFailed(reason)`.
3. **`undo()`:** refuse (`false`) while the phase is `CAPTURING`; otherwise `machine.undoLast()` + `session.removeLast()` (assert both name the same node; if not, rebuild the machine's captured set from `session.capturedNodeIds()`), delete the JPEG on `ioDispatcher` BEFORE the next sample is processed (the frame id will be reused), persist, publish, return `true`.
4. **`finish(force)`:** `Busy` while `CAPTURING`; `TooFewFrames` below `MIN_FRAMES_TO_FINISH`; `NeedsReview(report)` when `!report.complete && !force`; otherwise `SessionFinalizer.finalizeCapture(session.toSessionFile(base), plan.portraitHFovDeg, plan.portraitVFovDeg)`, write it, `stop()`, return `Finished`. `AllNodesCaptured` is emitted once when the machine reaches `FINISHED`.
5. **Sensor watchdog:** a coroutine checks every 100 ms; if `nowMs() − lastSampleMs > SENSOR_STALL_MS` it posts `onSensorStall(true)` (once), and `false` when samples return. `pause()` disables the watchdog and cancels the sensor collection; `resume()` re-collects (the machine tolerates the timestamp jump).
6. **Haptic/sound hooks:** emit `HoldStarted` on `READY→HOLDING`, `ShutterFired` when `FireShutter` is produced, `ShotSaved` after the frame is persisted.
7. **`CaptureRunnerTest` (`runTest`, virtual time, `FileSessionStore` on a temp directory, a fake `ShutterPort` with a configurable delay):** (1) the full 28-node `ScriptedSweep` ends with 28 files + 28 records + `session.json` status `CAPTURING` on disk after every shot; (2) the runner scope cancelled after shot 5 → re-reading the store yields exactly 5 frames; (3) a shutter that throws → `ShotFailed`, no record, node still pending, next hold captures it with the same frame id; (4) `undo` deletes the JPEG and reuses the id; `undo` during `CAPTURING` returns `false`; (5) 600 ms without samples → `SensorStalled(true)` and phase `PAUSED_SENSOR`, resuming → `false`; (6) `finish(false)` with the zenith missing → `NeedsReview` whose `holes` contains pitch ≥ 75°, `finish(true)` → `Finished` with status `CAPTURED` and non-empty `neighbors`; `finish` with 3 frames → `TooFewFrames`; (7) `pause()` stops sensor collection (a counter in the test flow) and `resume()` restarts it; (8) a persist failure (injected failing `SessionStore`) yields `ShotFailed("STORAGE")` and leaves no orphan record. Plus `MiniMapMathTest` for `core/capture/MiniMapMath.kt`: `miniMapPoint(yawRelDeg, pitchDeg, w, h)` → x = `((yawRel mod 360)/360)·w`, y = `((90 − pitch)/180)·h` (zenith at the top edge, yaw 0 at the left edge), including negative and > 360 yaw.

## 5. REQUIREMENTS — app
1. **Wiring:** `AppContainer` gains `cameraGateway(): CameraGateway` (Fake for now, in all build types — step 11 restricts it), `orientationProvider(simulated)` (step 6), `captureSessionFactory`, and `object DebugFlags { var useSimulatedSensors = isEmulator() }` (in-memory only; `isEmulator()` checks `Build.FINGERPRINT/HARDWARE` for `generic|ranchu|goldfish`). In release builds simulated sensors are NEVER selected (`BuildConfig.DEBUG && DebugFlags.useSimulatedSensors`).
2. **`CaptureSessionFactory`:** builds the initial `SessionFile` (status `CAPTURING`, new id from `SessionIds`, device from `Build`, camera from `CameraInfo` via `toSection()`, imu from `SensorKind`: `GAME → ("GAME_ROTATION_VECTOR","GAME",true)`, `MAGNETIC → ("ROTATION_VECTOR","ENU",false)`, `SIMULATED → ("SIMULATED","GAME",true)`; `capture` from settings: `awbLocked = awb_lock`, `hdr = hdr_enabled && FeatureFlags.PRO_HDR`, `jpegQuality = 95`, `keepRawFrames`, `overlapTarget` (`GridDensity` → 0.30 / 0.40), `gridVersion = 1`, portrait FOVs, `startHeadingDeg`, `plannedFrameCount`). Unit-test the pure mapping parts in `:app` local tests only if they need no Android classes; otherwise keep the mapping in `:core` (`SessionBootstrap.kt`) and test it there.
3. **`CaptureViewModel`** (`viewModel(factory)` through `AppContainer`): state classes `CaptureStage { PREPARING, READY, ACTIVE, FINISH_REVIEW, SAVING, SAVED, ERROR }`, `CaptureScreenState` (rarely changes: stage, error string-res, sensorKind, simulated, `canStart`, plan, finish report, `showLeaveDialog`, `paused`, savedFrameCount) and a **hot** `StateFlow<HotFrame(q: Quat?, capture: CaptureSnapshot?)>`; one-shot `UiEvent`s through a `Channel` (haptic, shutter sound, snackbar string-res, navigate). Flow: PREPARING (open the gateway, check `sensorKind != NONE`, else ERROR `capture_error_no_sensor`) → READY (collect orientation only to show the live preview/level; `canStart` ⇔ `|pitch| ≤ START_MAX_ABS_PITCH_DEG` (add this constant = 60.0 to `CaptureTuning`, commented)) → `onStart()`: heading from `Angles`, plan via `GridPlanner` on `Dispatchers.Default`, create the session on disk, build machine + session + runner with `viewModelScope`, start it → ACTIVE. `onDone()`: `finish(false)`; `NeedsReview` → FINISH_REVIEW; `Finished` → SAVING → SAVED. `AllNodesCaptured` → after 800 ms call `finish(false)` automatically. `onLeave()`: 0 frames → `discard()`; ≥ 1 frame → `showLeaveDialog`. Lifecycle: `ON_STOP` while ACTIVE → `runner.pause()` and show the "Capture paused — Resume" overlay; `onCleared` → `runner.stop()`, `gateway.close()`. Never use `GlobalScope`.
4. **`CaptureScreen`** stage switch + `BackHandler` (ACTIVE/REVIEW → leave flow). Layers bottom → top: **preview layer** (`SimulatedPreview` now; step 10 swaps it), **`CaptureOverlay`** (Canvas), **HUD**, dialogs/sheets. `CaptureEffects.kt`: `PortraitLockEffect` (`requestedOrientation = SCREEN_ORIENTATION_PORTRAIT`, restored to `UNSPECIFIED` on dispose), `KeepScreenOnEffect`, immersive mode (reuse the step-3 helper; extract it to `ui/components/ImmersiveEffect.kt` if it is private), feedback collector (haptics through `LocalHapticFeedback` with `HapticFeedbackType.TextHandleMove` on `HoldStarted` and `LongPress` on `ShotSaved`, both only if `haptics`; `MediaActionSound` shutter click only if `shutter_sound`; no `VIBRATE` permission). **Portrait guard:** if the window is wider than tall (large screens may ignore the orientation lock on Android 16) show a full-screen message "Rotate to portrait to capture" and pause the runner.
5. **`SimulatedPreview`:** dark background plus a latitude/longitude grid (every 15°; the horizon line brighter; labels `0°/90°/180°/270°` on the horizon relative to the start heading) projected with `OverlayProjection` from the live `q`, so the world visibly moves when the phone moves. Uses the cover-fit tangents with the planned portrait FOV.
6. **`CaptureOverlay` (one `Canvas`, no per-frame allocation: reuse `Path`s/`FloatArray`s; read the hot state ONLY inside the draw lambda):** (1) captured **footprints** as translucent polygons (primary @ 18% fill, 60% stroke; draw a polygon only if all 4 corners are in front); (2) **dots** for every node: pending = white ring 2 dp radius 9 dp, alpha 0.8; captured = filled primary dot 6 dp; **guided target** = amber ring radius 18 dp pulsing 1.0↔1.15 (900 ms) with an inner amber dot; the aligned **candidate** turns primary; (3) **reticle** at the view centre: ring 28 dp + centre dot, white; primary when aligned; error colour when the hint is `MOVE_SLOWER`; a **hold arc** (sweep = 360°·holdProgress, 4 dp, primary) around it; (4) **edge arrow** when the guided target is off-screen: arrow on an inset rectangle (margin 48 dp) rotated by `edgeGuidance`, with the angular distance as text ("38°"); (5) **level line**: a 160 dp horizontal line through the reticle rotated by −roll, turning amber beyond `MAX_ROLL_DEG`; (6) **shot flash**: 120 ms white @ 18% on `ShotSaved`.
7. **HUD:** top-left Close (X, 48 dp), top-centre pill "12 / 28", top-right `CoverageMiniMap` (120×60 dp; pending = hollow dot, captured = filled, guided = amber, view marker = small cross at the live heading/pitch; during FINISH_REVIEW also the report's `holes` as red rings); hint pill under the counter (one string per hint, see keys below; `liveRegion = Polite` for TalkBack); bottom bar: **Undo** (48 dp, disabled when `!canUndo`), **Capture now** (72 dp round, calls `manualShutter()`; label "Capture now"), **Done** (enabled when `canFinish`). Colours only from the theme; every icon button has a content description.
8. **Panels:** `ReadyPanel` (bottom card over the live preview: title "Ready to capture", three short instructions — hold the phone upright at arm's length; turn on the spot, don't walk; follow the dots and hold still — a big `PrimaryButton` "Start" disabled with the hint "Aim near the horizon" when `!canStart`; debug builds also show a "Simulated sensors" switch bound to `DebugFlags`), `LeaveDialog` (Continue / Discard / Finish), `ReviewSheet` (text "N areas still missing", buttons "Capture missing" (→ ACTIVE, `resume`) and "Finish anyway" (`finish(true)`)), `SavedPanel` ("Capture saved — 28 photos", buttons "Open gallery" and "Capture again"), `PausedOverlay`.
9. **Debug tools (`SimControls.kt`, compiled in all builds but shown only when `BuildConfig.DEBUG`):** with the fake camera: exposure chips (1/1000, 1/100, 1/30, 1/10 s) and a "Fail next shot" button; with simulated sensors also: drag-to-look on the whole preview (drag right → yaw +, drag up → pitch +, 0.15°/px), a roll slider ±45°, a "Shake" switch (adds `shakeAmplitudeDeg` to the provider: 0.24° at 2 Hz ≈ 3°/s — add this property to `SimulatedOrientationProvider`), and an **"Auto-demo"** switch: a coroutine steering the simulated pose toward the guided target (`startHeadingDeg + node yaw`, `node pitch`) at ≤ 25°/s by the shortest yaw path with ease-out, roll 0, so a complete capture runs hands-free. If the provider's yaw/pitch/roll convention is not `Angles` (heading clockwise from +Y, pitch + up, roll + right), fix the provider and its test and say so in the REPORT.
10. **Navigation:** replace `ComingNextScreen` for `capture` with `CaptureRoute`; "Open gallery" → `gallery` (pop capture); "Capture again" → recreate the route. Home's "Start capture" already points here.
11. **Strings (all in `strings.xml`):** keys `capture_hint_move_to_target` ("Move to the highlighted dot"), `capture_hint_hold_still` ("Hold still…"), `capture_hint_move_slower` ("Move slower"), `capture_hint_keep_upright` ("Keep the phone upright"), `capture_hint_shot_taken` ("Got it"), `capture_hint_all_done` ("All photos captured"), `capture_hint_sensor_lost` ("Motion sensor paused"), `capture_hint_capture_failed` ("Photo failed — try again"), `capture_error_no_sensor`, plus every label above.

## 5b. STAGING (mandatory — this prompt is big, so you deliver it in two milestones)
- **Milestone A (logic, no new screen):** all of section 4 (core runner, tests, `MiniMapMath`), `CameraGateway` + `FakeCameraGateway`, `CaptureSessionFactory`/`SessionBootstrap`, `DebugFlags`, `AppContainer` wiring, `CaptureViewModel` (+ state classes), the `CaptureTuning` constant, the `SimulatedOrientationProvider` shake property. The route `capture` still shows `ComingNextScreen`. Finish with a SHORT report (DONE / commands: `./gradlew :core:test :app:assembleDebug` / NOT VERIFIED) and the line `MILESTONE A COMPLETE — reply "continue" for milestone B`, then STOP and wait.
- **Milestone B (UI):** everything in section 5 items 4–11 (`CaptureScreen`, effects, `SimulatedPreview`, `CaptureOverlay`, HUD, mini-map, panels, `SimControls`, navigation, strings, drawables) and the full REPORT of this step.

## 6. PITFALLS
- Never read the 60 Hz hot state in composition (pass the `State` object down and read `.value` in the draw lambda; use `derivedStateOf` for texts), or the whole screen recomposes every frame.
- Exactly one coroutine touches the machine/session; do not call them from `viewModelScope` callbacks or UI threads.
- The fake camera must not leak into the release flow silently — keep it behind the `AppContainer` factory so step 11 can switch it.
- `pause()` must really unregister the sensors; test it with the counter in the fake flow.
- Do not request any permission in this step. Do not add camera code. Do not start stitching.
- Delete the JPEG before reusing its frame id on undo; write `session.json` after EVERY shot.

## 7. FILES
`core/capture/{ShutterPort,CaptureRunner,CaptureEvents,MiniMapMath}.kt` (+ `CaptureTuning` modified), `core/session/SessionBootstrap.kt` (if used), tests `CaptureRunnerTest`, `MiniMapMathTest` (+ bootstrap test); `app/camera/{CameraGateway,FakeCameraGateway}.kt`, `app/data/CaptureSessionFactory.kt`, `app/ui/capture/{CaptureViewModel,CaptureScreen,CaptureOverlay,CaptureHud,CoverageMiniMap,SimulatedPreview,ReadyPanel,CapturePanels,SimControls,CaptureEffects}.kt`, `app/ui/components/ImmersiveEffect.kt` (if needed), `app/sensors/SimulatedOrientationProvider.kt` (shake), `AppContainer.kt`, `nav/AppNavHost.kt`, `res/values/strings.xml`, drawables `ic_undo`, `ic_shutter`.

## 8. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` pass; the REPORT maps each runner test to rule 7.
2. **Phone (real sensors, fake camera):** Home → Start capture → READY with a moving grid; aim near the horizon → Start → 28 dots appear; moving the reticle onto the amber target fills the arc and fires (haptic if enabled) and the target turns into a footprint; the next target is highlighted; the screen stays upright and awake.
3. `adb shell run-as app.spherecam.debug ls files/sessions/*/frames` shows `f000.jpg…` growing; killing the app mid-capture leaves a valid `session.json` with N frames.
4. Undo removes the last frame (file + record) and the target re-arms; Done with all 28 → SAVED → Gallery shows a RAW card with "28 frames"; Done with fewer shows the review sheet and the mini-map holes.
5. **Emulator (simulated sensors):** "Auto-demo" completes a full capture without touching the screen; "Shake" blocks shots; exposure chip 1/10 s makes "Move slower" appear sooner; "Fail next shot" shows "Photo failed — try again" and the target stays pending.
6. Release build: no debug controls, no simulated sensors.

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
