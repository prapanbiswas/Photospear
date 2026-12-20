# PROMPT 23 / 27 — JNI integration: the real engine replaces the fake one, degradation ladder, on-device test import
> Part D · Native stitching engine · Prerequisite: prompts 13–22 (the CLI pipeline passes on a PC) · Output: ~14 files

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
`cpp/` contains a complete, PC-verified pipeline (`runPipeline`). The Android app still stitches with `FakeStitchEngine`; `nativeStitch` returns `INTERNAL_ERROR`; `NativeStitchEngine` exists but is not selected. GPS is never written because nothing records a location.

## 2. YOUR TASK (this prompt only)
Connect the real engine: JNI `nativeStitch` → `runPipeline`, progress/cancel bridging, engine selection, the automatic **degradation ladder** on memory failures, optional GPS recording at capture start, cleanup rules, readable error/warning messages, and a debug **test-session importer** so the engine can be exercised on the phone without capturing.

## 3. CONTRACTS (copy exactly)
### CONTRACT `jni_api` — Kotlin ⇄ C++ boundary (binding)

**Kotlin (`:stitcher`, package `app.spherecam.stitcher`):**
```kotlin
interface NativeProgressListener {
    /** Called from the native worker thread. Rate-limited natively to ≤ 10 calls/s. */
    fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int)
    fun onLog(level: Int, message: String)          // 0=DEBUG 1=INFO 2=WARN 3=ERROR
}
object NativeStitcher {
    init { System.loadLibrary("spherecam_stitcher") }
    external fun nativeVersion(): String                       // e.g. "spherecam-native 1.0.0 (opencv 4.14.0, libjpeg-turbo 3.2.0)"
    external fun nativeSelfTest(): String                      // JSON, see below
    external fun nativeStitch(requestJson: String, listener: NativeProgressListener): Int   // returns StitchErrorCode.code
    external fun nativeCancel()                                // thread-safe; sets an atomic flag polled ≥ every 100 ms
}
```
**C++:** methods are bound with `RegisterNatives` in `JNI_OnLoad` (explicit signatures, no name-mangling reliance): `nativeVersion()Ljava/lang/String;`, `nativeSelfTest()Ljava/lang/String;`, `nativeStitch(Ljava/lang/String;Lapp/spherecam/stitcher/NativeProgressListener;)I`, `nativeCancel()V`. Cache `JavaVM*`; attach worker threads with `AttachCurrentThread`; hold the listener as a `NewGlobalRef`; delete it on every exit path (RAII). No C++ exception may cross the JNI boundary — catch `std::exception`, `cv::Exception` and `...` and map to an error code. Never throw Java exceptions for normal failures.

**`nativeSelfTest()` JSON:** `{"abi":"arm64-v8a","opencv":"4.14.0","nonfree":false,"hasSift":true,"hasAkaze":true,"hasMertens":true,"hasDetailStitching":true,"jpegTurbo":"3.2.0","pageSize":16384 or 4096}` — each `has*` is proven by actually constructing the object (e.g. `cv::SIFT::create()`, `cv::createMergeMertens()`, `cv::detail::BestOf2NearestMatcher`).

**Request JSON (Kotlin → C++), `schemaVersion` 1:**
```json
{ "schemaVersion": 1,
  "sessionDir": "<abs>/sessions/<id>",
  "outputJpegPath": "<abs>/sessions/<id>/out/pano.jpg",
  "viewerProxyPath": "<abs>/sessions/<id>/out/pano_view.jpg",
  "thumbPath": "<abs>/sessions/<id>/out/pano_thumb.jpg",
  "reportPath": "<abs>/sessions/<id>/stitch_report.json",
  "canvasWidth": 8192, "jpegQuality": 98,
  "featureType": "SIFT", "memoryBudgetMb": 600, "maxThreads": 4, "degradeLevel": 0,
  "hdrFusion": false,
  "software": "SphereCam 1.0.0",
  "exif": { "make": "Xiaomi", "model": "23049PCD8G", "dateTimeOriginal": "2026:11:22 10:15:30",
            "gps": null },
  "poseHeadingDeg": null }
```
`canvasWidth` must be even and `canvasHeight = canvasWidth/2`. `gps` is `null` or `{ "lat": 23.8, "lon": 90.4, "altM": 12.0 }` (only when the user enabled location tagging).

**Stage ids (`stageId`) and labels:** `0 PREFLIGHT "Preparing"`, `1 HDR_FUSE "Merging exposures"`, `2 FEATURES "Extracting features"`, `3 MATCHING "Matching neighbours"`, `4 ALIGNMENT "Aligning 360° sphere"`, `5 SEAMS "Balancing sun & shade"`, `6 BLEND "Blending"`, `7 ENCODE "Exporting JPEG"`, `8 FINALIZE "Finishing"`. `current/total` = item counters inside a stage (e.g. 14/32 frames, strip 2/6); `0/0` when not applicable.

**Error codes (`StitchErrorCode`, shared by Kotlin enum and C++ enum):** `0 OK`, `1 CANCELLED`, `2 INVALID_REQUEST`, `3 IO_ERROR`, `4 NO_SPACE`, `5 BUDGET_INFEASIBLE`, `6 ALIGNMENT_FAILED`, `7 OUT_OF_MEMORY`, `8 INTERNAL_ERROR`. A native crash (SIGSEGV/SIGABRT) kills only the `:stitcher` process; the Kotlin side detects process death (see `service_ipc`).

**Progress weights (percent of total; used by C++ and by `FakeStitchEngine`; if `hdrFusion=false` HDR_FUSE=0 and the others are re-normalised to sum 100):**
`PREFLIGHT 1, HDR_FUSE 20, FEATURES 20, MATCHING 10, ALIGNMENT 5, SEAMS 10, BLEND 40, ENCODE 12, FINALIZE 2` (the last 8 stages sum to 100; with HDR enabled multiply them by 0.8). Percent is monotonic non-decreasing; stages resumed from a checkpoint jump straight to their end percent.

### CONTRACT `service_ipc` — background stitching service, queue, notifications (binding)

**Service.** `app.spherecam.stitcher.StitchService`, declared in the `:stitcher` module manifest with `android:process=":stitcher"`, `android:exported="false"`, `android:foregroundServiceType="dataSync|mediaProcessing"`. Manifest permissions (in `:app`): `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_MEDIA_PROCESSING`, `POST_NOTIFICATIONS`, `WAKE_LOCK`.
- Start with `ServiceCompat.startForeground(service, NOTIF_PROGRESS_ID, notification, type)` where `type = FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` on API ≥ 35, `FOREGROUND_SERVICE_TYPE_DATA_SYNC` on API 29–34, `0` below 29. Call it within 5 s of `onStartCommand`.
- Catch `ForegroundServiceStartNotAllowedException` (API 31+): persist state, post the "Tap to resume stitching" notification, `stopSelf()`.
- **API 35 timeout (verified):** `dataSync` and `mediaProcessing` FGS get 6 h per 24 h. Override `onTimeout(startId: Int, fgsType: Int)` (and the 1-arg variant): checkpoint, mark the running job `QUEUED` (resumable), post "Stitching paused — tap to resume", and call `stopSelf()` within ~2 s. Opening the app resets the budget.
- Hold a `PARTIAL_WAKE_LOCK` (tag `spherecam:stitch`, timeout 60 min, re-acquired per job) only while a job is RUNNING. `START_REDELIVER_INTENT`.

**Intent actions (explicit intents to the service; `app.spherecam.action.*`):**
`ENQUEUE` (extras: `extra.JOB_ID`, `extra.SESSION_ID`, `extra.PRESET`, `extra.JPEG_QUALITY`, `extra.CANVAS_WIDTH`), `CANCEL` (extra `extra.JOB_ID`, optional = current job), `RETRY` (`extra.JOB_ID`), `RESUME_QUEUE` (no extras), `REMOVE` (`extra.JOB_ID`, only non-running jobs).

**Messenger (bound clients, in the main process).** `onBind` returns `Messenger.binder`. `what` codes: `MSG_REGISTER_CLIENT=1` (replyTo = client), `MSG_UNREGISTER_CLIENT=2`, `MSG_PROGRESS=3` (Bundle: `jobId:String`, `stageId:Int`, `tenthsOfPercent:Int`, `current:Int`, `total:Int`), `MSG_JOB_STATE=4` (Bundle: `jobId`, `state`, `errorCode:Int`, `errorMessage:String?`, `mediaUri:String?`), `MSG_QUEUE_SNAPSHOT=5` (Bundle: `json:String` = full queue.json), `MSG_REQUEST_SNAPSHOT=6` (client → service). On register the service immediately sends a snapshot. Clients re-register after `onServiceDisconnected` (process death) and re-bind with `BIND_AUTO_CREATE`.

**Queue file `queue/queue.json` (written ONLY by the `:stitcher` process, atomic):**
```json
{ "schemaVersion": 1, "jobs": [ {
  "jobId": "j_20261122T101700Z_x9", "sessionId": "20261122T101530Z_ab12cd",
  "preset": "ULTRA", "canvasWidth": 8192, "jpegQuality": 98,
  "state": "QUEUED", "attempt": 0, "degradeLevel": 0,
  "enqueuedAtEpochMs": 1795000100000, "startedAtEpochMs": null, "finishedAtEpochMs": null,
  "lastStageId": null, "tenthsOfPercent": 0,
  "errorCode": null, "errorMessage": null } ] }
```
`state` ∈ `QUEUED | RUNNING | DONE | FAILED | CANCELLED`. FIFO by `enqueuedAtEpochMs`; exactly one RUNNING job. On service start, any job found `RUNNING` was interrupted (process killed): set it back to `QUEUED`, `attempt+1`, and if `attempt ≥ 2` raise `degradeLevel` by 1 (max 3) before re-running. Keep at most the last 30 finished jobs.

**Notifications.** Channels: `stitch_progress` (IMPORTANCE_LOW, no sound/vibration), `stitch_done` (IMPORTANCE_DEFAULT), `stitch_error` (IMPORTANCE_DEFAULT). Ids: `NOTIF_PROGRESS_ID = 1001` (foreground, ongoing, `setOnlyAlertOnce(true)`, `setProgress(1000, tenths, false)`, text = stage label + `current/total`, action "Cancel" → `CANCEL` intent, content intent opens the Queue screen); completion `2000 + (jobId.hashCode() and 0xFFF)` with content intent deep link `spherecam://viewer/<sessionId>`; failure on `stitch_error` with "Retry" action. Throttle progress notification updates to ≤ 2/s and only when the visible text or percent changed.

**Death handling (main process):** `StitchClient` also holds an `IBinder.DeathRecipient`; on death, refresh the snapshot from `queue.json` and show "Stitching was interrupted — resuming" (the service restarts via `START_REDELIVER_INTENT`/`RESUME_QUEUE` when the app is visible).

### CONTRACT `presets` — export presets, memory profiles, degradation ladder, tile constants

**Presets (`enum class QualityPreset` in `:core`):**
| name | canvasWidth × Height | default JPEG quality | allowed quality range |
|---|---|---|---|
| `STANDARD` | 4096 × 2048 | 92 | 85–100 |
| `HIGH` | 6144 × 3072 | 96 | 90–100 |
| `ULTRA` | 8192 × 4096 | 98 | 92–100 |
| `STUDIO` | 12288 × 6144 | 98 | 95–100 |
Default preset = `HIGH`. The viewer proxy is always ≤ 4096 × 2048 (JPEG q90) and the thumbnail 512 × 256.

**Memory profiles (chosen by `MemoryProbe` in `:stitcher` from `ActivityManager.MemoryInfo.availMem`; passed as `memoryBudgetMb`):** `availMem < 1200 MB → 300`, `< 2500 MB → 500`, `else 900`. Never more than `0.45 × availMem`. The native planner must prove `estimatedPeak ≤ budget` BEFORE allocating, else error `BUDGET_INFEASIBLE`.

**Degradation ladder (`degradeLevel`, raised automatically after crashes/OOM; every level re-uses finished checkpoints):**
| level | blend budget factor | multiband bands | seam finder | threads | canvas cap |
|---|---|---|---|---|---|
| 0 | 1.0 | 5 | GraphCut (COST_COLOR_GRAD) | maxThreads | requested |
| 1 | 0.6 | 4 | GraphCut | maxThreads−1 | requested |
| 2 | 0.4 | 3 | Voronoi | 2 | requested |
| 3 | 0.3 | 3 | Voronoi | 1 | ≤ 6144 wide |

**Tile constants (C++ `tiles.hpp`):** blend bytes per pixel `BLEND_BYTES_PER_PX = 30` (CV_16SC3 laplacian + CV_32F weights + dst + mask + pyramid overhead, conservative); margin `TILE_MARGIN_PX = 3 × 2^numBands` rounded up to a multiple of 16 (≥ 96 at 5 bands); tile *core* sizes are multiples of 16; the tile grid is `rows × cols` of cores that exactly partition the canvas; horizontal margins wrap modulo `canvasWidth` (the 0°/360° seam), vertical margins clamp at the canvas top/bottom.

**Seam / work scales:** feature working size ≈ 0.75 MP (`IMREAD_REDUCED_COLOR_n` + resize), seam/compensation canvas width = `min(2048, canvasWidth/2)` (≈ 0.1–0.2 MP per ordinary frame; pole frames are wider and that is fine).

## 4. REQUIREMENTS
1. **JNI (`cpp/src/jni/jni_bridge.cpp`):** `nativeStitch(requestJson, listener)` parses the request (step 15 validator), builds a `ProgressListener` that calls `listener.onProgress(...)`/`onLog(...)` through cached method IDs on the worker thread (attach/detach correctly; global ref released on every path via RAII), calls `runPipeline`, returns the code. `nativeCancel()` sets the atomic flag; the flag is reset at the START of each `nativeStitch`. No exception crosses the boundary; a `Throwable` thrown by the Kotlin listener is cleared (`ExceptionClear`) and ignored. Only one `nativeStitch` at a time (return `INVALID_REQUEST` with the message "busy" otherwise).
2. **`NativeStitchEngine` (Kotlin):** `run` executes `nativeStitch` on a dedicated single thread (not the service main thread), maps codes through `StitchErrorCode.fromCode`, forwards progress, calls `nativeCancel()` when the `CancelSignal` fires, and guarantees the call returns after cancel (log if it takes > 3 s). `StitchEngineFactory`: native by default in all builds; `FakeStitchEngine` only when `BuildConfig.DEBUG` and the debug setting "Use fake engine" is on.
3. **Request building (`StitchRequestFactory`, step 13):** `featureType = "SIFT"`, `memoryBudgetMb` from `MemoryProbe` evaluated at job start, `maxThreads = clamp(cores − 1, 1, 4)` and `−1` more when `PowerManager.currentThermalStatus ≥ THERMAL_STATUS_MODERATE` (API 29+), `degradeLevel` from the queue entry, `software = "SphereCam " + versionName`, `exif` from the session device block and capture time, `gps` from `session.capture.gps`, `hdrFusion = session.capture.hdr`.
4. **Degradation ladder (`core/stitch/DegradePolicy.kt` + `JobRunner`):** pure function `nextAfter(code, attempt, level)`: `OUT_OF_MEMORY` or `BUDGET_INFEASIBLE` → same job again at `level+1` (progress restarts only for invalidated stages, the native ledger handles that) up to level 3, then FAIL; `IO_ERROR`/`INTERNAL_ERROR` → one automatic retry at the same level, then FAIL; `ALIGNMENT_FAILED`, `NO_SPACE`, `INVALID_REQUEST`, `CANCELLED` → never auto-retry. Process death keeps the contract behaviour (requeue, `attempt+1`, level+1 after attempt ≥ 2). The queue entry's `degradeLevel` is persisted at every change. Table-driven JVM tests for every code × attempt × level.
5. **Cleanup rules:** after a job reaches DONE delete `work/` (keep `stitch_report.json`, `out/*`); `frames/` handled by the step-14 `keep_raw_frames` logic; a FAILED job keeps `work/` (so retry resumes) until the user deletes the session or 7 days pass (cleanup on app start, off the main thread).
6. **Readable messages (`core/stitch/StitchMessages.kt` + strings):** map each `StitchErrorCode` to a user-facing explanation with a suggested action ("Not enough free storage — free about N GB and retry", "Not enough memory — retry at lower quality", "Could not align the photos — retake with more overlap", …) and map report warnings (`IMU_ONLY_ALIGNMENT`, `FRAME_MOSTLY_HIDDEN`, uncovered percentage) to short notes shown in the Queue card and the viewer's info sheet; read `stitch_report.json` through a tolerant parser in `:core`. Tests for every mapping.
7. **GPS at capture start (optional feature):** when `location_tagging` is ON and a location permission is granted, `CaptureViewModel.onStart` reads `LocationManager.getLastKnownLocation` (best of GPS/network/passive providers, accuracy ≤ 500 m, age ≤ 10 min, no active updates, no new permission) on `Dispatchers.IO` and stores `capture.gps {lat, lon, altM?}` in the session (optional field, schema stays v1). Capture never waits for it and never fails because of it.
8. **Debug importer (`app/debug/DebugSessionImporter.kt`, `BuildConfig.DEBUG` only):** Settings → About → "Import test sessions": copies every folder under `getExternalFilesDir(null)/import/` (pushed by the human with `adb push`) into `filesDir/sessions/`, rewriting nothing except giving a new id when it already exists, status `CAPTURED`; result dialog with counts. Document the `adb push tools/synth_session/out/<scenario> /sdcard/Android/data/app.spherecam.debug/files/import/` commands.
9. **Diagnostics:** the service writes one line per stage to `logs/stitcher.log` (rolling, ≤ 1 MB × 2) through `onLog`; the Queue card for a finished job shows total time, peak RSS and level from `stitch_report.json`.
10. **Tests:** `DegradePolicyTest`, `StitchMessagesTest`, report-parser test, request-building test (thermal/cores branches injectable), GPS selection logic (pure: provider candidates → best) in `:core`; native cancellation test on the PC CLI side (already in step 22). Everything Android-only goes to NOT VERIFIED.

## 5. PITFALLS
- The `:stitcher` process loads the library itself; never call native code from the main process during a job.
- `onProgress` arrives on a native thread: marshal to the service handler before touching Android APIs or Messenger.
- Never leave `nativeCancel` set from a previous job (reset on entry).
- The ladder must not loop forever: persist the level, cap at 3.
- Do not bump `schemaVersion`; only add optional fields.

## 6. FILES
`cpp/src/jni/jni_bridge.cpp`, `core/stitch/{DegradePolicy,StitchMessages,StitchReport,GpsPicker}.kt` + tests, `stitcher/{NativeStitchEngine,StitchEngineFactory,JobRunner,StitchService}.kt` (modify), `core/stitch/StitchJobModels.kt` / `StitchRequestFactory.kt` (modify), `core/session/SessionModels.kt` (`capture.gps`), `app/ui/capture/CaptureViewModel.kt` (modify), `app/debug/DebugSessionImporter.kt`, Queue/viewer info UI, `strings.xml`, `.gitignore`.

## 7. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` and `scripts/host_build.sh` pass.
2. Phone: push the `clean` 800×600 synthetic session, import it, "Stitch now" with STANDARD → a real equirectangular result opens in the viewer, progress follows the 9 stages with real labels, the report shows timings and RSS.
3. Capture a real 28-frame sphere and stitch at STANDARD, HIGH and ULTRA: record time and peak RSS for each in the REPORT table (the human fills the numbers from `stitch_report.json`).
4. Force low memory (budget override in debug) → the job restarts at level 1/2 automatically and finishes; killing `:stitcher` mid-BLEND resumes from tiles.
5. With location tagging ON and permission granted, the exported JPEG has GPS EXIF; OFF → none.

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
