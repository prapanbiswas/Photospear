# SphereCam Architecture

## 1. Overview

SphereCam is an offline-first Android 360° Photo Sphere camera featuring:
- Guided capture driven by device motion sensors and Camera2 manual/AE-locked bursts.
- Crash-resilient background stitching in an isolated `:stitcher` process backed by C++17, static OpenCV 4.14.0 (`cv::detail` pipeline), and libjpeg-turbo 3.2.0.
- 2:1 equirectangular JPEG output with Google GPano XMP metadata and EXIF preservation.
- Custom OpenGL ES 3.0 spherical viewer (`PanoGlView`, `PanoRenderer`, fragment shader) with Normal, Little Planet, and Fisheye projections.

There is **no** `INTERNET` permission, **no** cloud backend, **no** analytics/ad SDK, and **no** Room/Hilt/CameraX dependency.

## 2. Module Map

| Module | Type | Package / Path | Responsibility |
|---|---|---|---|
| `:core` | Pure Kotlin/JVM | `app.spherecam.core.*` (`core/`) | Math (`Vec3`, `Mat3`, `Quat`, `FrameMath`), capture grid & state machine, atomic JSON session/queue models & stores, memory/degrade policies, license index validator, GPano parser, viewer math, diagnostics sanitizer. Zero `android.*` imports. |
| `:app` | Android Application | `app.spherecam.*` (`app/`) | Single-activity Compose M3 UI (`MainActivity`, `AppNavHost`, `AppContainer` manual DI), Camera2 gateway, orientation sensor source, OpenGL ES 3.0 viewer, MediaStore exporter, DataStore settings, `StitchClient` IPC binding, bundled license assets (`app/src/main/assets/licenses/`). |
| `:stitcher` | Android Library | `app.spherecam.stitcher.*` (`stitcher/`) | Isolated-process foreground service (`StitchService`, `android:process=":stitcher"`, `foregroundServiceType="dataSync|mediaProcessing"`), `JobRunner`, thermal/battery/charging gates, `RollingStitchLogger`, `NativeStitchEngine`, JNI facade (`NativeStitcher`, `NativeProgressListener`), CMake/NDK bridge. |
| `cpp/` | Native C++17 | `spherecam::*` (`cpp/`) | Platform-independent stitching engine (`spherecam_core` static lib), JNI bridge (`libspherecam_stitcher.so`), host CLI (`stitch_cli`), doctest unit test suite (`spherecam_tests`). |

## 3. Process Model & IPC

- **Main process (`app.spherecam`)**: hosts Jetpack Compose UI, Camera2 preview/capture, OpenGL ES viewer, and user-facing MediaStore exports. Reads `sessions/*/session.json` and `queue/queue.json` snapshots; never runs native stitching or holds full-resolution stitch buffers.
- **Stitcher process (`app.spherecam:stitcher`)**: hosts `StitchService` (`android:exported="false"`). Owns single-writer transitions for `queue/queue.json` and stitching state updates in `session.json`. Runs native JNI calls on a dedicated single-thread daemon executor (`spherecam-native-stitch`). A native crash or OOM kills only `:stitcher`; the UI stays alive and the next service start recovers interrupted jobs from disk.
- **IPC protocol**: `Messenger` + `Handler` (`ServiceIpc`) with commands (`MSG_REGISTER_CLIENT`, `MSG_UNREGISTER_CLIENT`, `MSG_REQUEST_SNAPSHOT`) and broadcasts (`MSG_PROGRESS`, `MSG_JOB_STATE`, `MSG_QUEUE_SNAPSHOT`, `MSG_GATE_STATE`). Service entry triggers (`START`, cancel, override) use explicit non-exported intents.

## 4. Data Flow Diagram

```text
+-------------------------------------------------------------------+
| Main Process (app.spherecam)                                      |
|                                                                   |
|  Camera2 + OrientationSource --> CaptureRunner / CaptureSession   |
|         |                              |                          |
|         v                              v (atomic write+fsync)     |
|  sessions/<id>/frames/*.jpg     sessions/<id>/session.json        |
|         |                              |                          |
|         +-------------> StitchEnqueuer (explicit Intent) ---------+
|                                        |                          |
|  QueueScreen / HomeScreen <--- Messenger IPC (progress/state) ----+
|  ViewerScreen (GLES 3.0)  <--- pano_view.jpg / pano.jpg           |
|  MediaStoreExporter       <--- out/pano.jpg (with GPano XMP)      |
+-------------------------------------------------------------------+
                                         |
                                         v
+-------------------------------------------------------------------+
| Isolated Process (app.spherecam:stitcher)                         |
|                                                                   |
|  StitchService (FGS dataSync|mediaProcessing, onTimeout handler)  |
|    - StitchGate (charging / battery < 10% / thermal cooldown)     |
|    - JobQueueStore (atomic queue/queue.json)                      |
|    - JobRunner (memory budget & degrade tier ladder)              |
|    - RollingStitchLogger (logs/stitcher.log)                      |
|         |                                                         |
|         v (single-thread dispatcher + once-per-process self-test) |
|  NativeStitchEngine -> JNI -> libspherecam_stitcher.so            |
|    1. PREFLIGHT  (validate session, memory plan, disk space)      |
|    2. HDR_FUSE   (optional exposure bracket fusion)               |
|    3. FEATURES   (SIFT default or AKAZE)                          |
|    4. MATCHING   (cv::detail matcher + match graph)               |
|    5. ALIGNMENT  (bundle adjust / Kabsch gravity alignment)       |
|    6. SEAMS      (gain compensation + seam masks)                 |
|    7. BLEND      (tiled multiband blending, bounded RAM)          |
|    8. ENCODE     (libjpeg-turbo + GPano XMP + EXIF)               |
|    9. FINALIZE   (proxy/thumb + atomic stitch_report.json)        |
+-------------------------------------------------------------------+
```

## 5. Runtime File Formats & Persistence

All structured state files use atomic writes (`AtomicFile`: write temp file, `fsync`, rename) and tolerate recovery from interrupted writes:

- `files/sessions/<sessionId>/session.json`: schema-versioned metadata (`SessionRecord`), world frame, capture nodes, frame filenames, exposure metadata, optional location (only when user enables location tagging), and `SessionStatus` (`CAPTURING`, `RAW`, `QUEUED`, `STITCHING`, `DONE`, `FAILED`, `CANCELLED`).
- `files/sessions/<sessionId>/frames/`: captured JPEG frames (and bracketed exposures for Pro HDR).
- `files/sessions/<sessionId>/out/`:
  - `pano.jpg`: full-resolution 2:1 equirectangular JPEG with Google GPano XMP and EXIF.
  - `pano_view.jpg`: viewer-friendly proxy texture loaded by OpenGL ES 3.0.
  - `pano_thumb.jpg`: gallery card thumbnail.
- `files/sessions/<sessionId>/stitch_report.json`: structured metrics (`sessionId`, `status`, `errorCode`, `errorMessage`, `stageTimingsMs`, `totalElapsedMs`, `peakRssMb`, `frameCount`, `pairCount`, `matchCount`, `inlierCount`, `usedFrameCount`, `warnings`, `uncoveredFraction`, `degradeLevel`, `software`, `effectivePlan`).
- `files/queue/queue.json`: durable stitch job queue managed by `JobQueueStore` inside `:stitcher`.
- `files/queue/stitch_prefs.json` and `gate_state.json`: charging-only preference and persisted gate pause state.
- `files/logs/stitcher.log`: rolling local log (sanitized before diagnostics export).
- DataStore Preferences: user UI/capture/viewer settings (`AppSettings`).

## 6. Coordinate Frames Summary

- **Android world frame (`WorldFrame`)**: gravity-aligned world reference derived from motion sensors (`FrameMath`, `Quat`, `Mat3`).
- **Capture & camera frames**: device rotation vectors transformed into camera optical axis rays using `CameraGeometry` and `OverlayProjection` so the reticle and target dots stay locked to real-world directions.
- **Stitching sphere frame**: equirectangular longitude/latitude (`360° × 180°`, 2:1 aspect ratio) with gravity leveling (Kabsch/accelerometer prior) and GPano `PoseHeadingDegrees` when recorded.
- **Viewer frame**: yaw, pitch, FOV (and planet/fisheye projection parameters) computed in `ViewerMath` and rendered in the GLSL fragment shader (`ShaderSources.kt`).

## 7. Failure & Recovery Matrix

| Failure Mode | Detection | Recovery Behavior |
|---|---|---|
| Capture interrupted (process kill / exit) | Session remains `CAPTURING` with captured frames on disk | Home screen surfaces unfinished capture banner with Resume (re-aim horizon confirmation) or Discard. |
| `:stitcher` process crash / OOM | Job remains `RUNNING` in `queue/queue.json` on next start | Startup recovery requeues interrupted job; `JobRunner` advances degrade tier ladder on retry when memory-bound. |
| Android FGS 6-hour timeout | `StitchService.onTimeout(startId[, fgsType])` | Cancels active worker, requeues active job cleanly, updates `session.json` to `QUEUED`, releases WakeLock, posts paused notification, calls `stopSelf()`. |
| Thermal throttling / overheat | `ThermalMonitor` (`PowerManager` thermal status) | Pauses active stitch via `StitchGate`, persists checkpoint/requeue, posts cooling status, auto-resumes after 30 s cooldown. |
| Low battery (< 10%) or charger unplugged | Battery broadcast / `BatteryManager` snapshot | Pauses queued/active stitch if charging-only gate applies or battery < 10%; user can override charging gate via "Start now anyway". |
| Low disk space | `StorageGuard` pre-capture & native `PREFLIGHT` | Blocks capture below safe minimum, pauses mid-capture at < 60 MB free, fails stitch with `NO_SPACE` error code. |
| Missing/unlinked native `.so` or stripped JNI symbol | Once-per-process `nativeSelfTest()` + `UnsatisfiedLinkError` catch | Logs warning to `RollingStitchLogger`, returns `StitchErrorCode.INTERNAL_ERROR` without crashing the process. |
| Missing GPano XMP on export | Post-export check in `MediaStoreExporter` | Warns user via localized snackbar (`export_warning_gpano_missing`). |

## 8. Versioning

`APP_VERSION` in `gradle.properties` (currently `0.1.0`) is the single source of truth:
- `versionName = APP_VERSION`
- `versionCode = major * 10000 + minor * 100 + patch` (e.g., `0.1.0` → `100`, `1.2.3` → `10203`; `minor` and `patch` must be `0..99`).
- Displayed in **Settings → About** (`BuildConfig.VERSION_NAME` / `BuildConfig.VERSION_CODE`) and recorded in `StitchRequest.software` and `stitch_report.json` (`"software": "SphereCam <versionName>"`).

## 9. Toolchain & Versions Matrix

Current verified pins (see `gradle/libs.versions.toml`, `gradle/wrapper/gradle-wrapper.properties`, and `docs/TOOLCHAIN_UPGRADE.md` for optional future upgrades):

| Component | Current Pin |
|---|---|
| JDK | `17` |
| Gradle Wrapper | `9.3.1` |
| Android Gradle Plugin | `9.1.1` (built-in Kotlin enabled; no `kotlin-android` plugin) |
| Kotlin / Compose / Serialization | `2.4.21` |
| `compileSdk` / `targetSdk` / `minSdk` | `36` / `36` / `26` |
| NDK / CMake | `28.2.13676358` / `3.22.1` |
| Compose BOM | `2024.09.00` |
| AndroidX (`core-ktx` / `activity-compose` / `lifecycle` / `navigation-compose` / `datastore-preferences` / `exifinterface`) | `1.18.0` / `1.10.1` / `2.8.7` / `2.8.9` / `1.1.7` / `1.4.1` |
| `kotlinx-coroutines` / `kotlinx-serialization-json` | `1.10.2` / `1.8.1` |
| Native (`OpenCV` static / `libjpeg-turbo` / `nlohmann/json` / `doctest`) | `4.14.0` / `3.2.0` / `3.12.0` / `2.4.12` |

