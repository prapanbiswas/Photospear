# PROMPT 12 / 27 — Capture hardening: storage guard, resume, warnings, capture thumbnail, hand-off point
> Part B · Guided capture engine · Prerequisite: prompt 11 verified with real frames · Output: ~12 files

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
Real capture works end to end (steps 9–11). A finished capture is saved with status `CAPTURED` and shows as RAW in the Gallery. Missing: free-space checks, recovery of interrupted captures, battery/thermal warnings, the capture thumbnail, and the clean hand-off point where stitching will be started (step 13/14).

## 2. YOUR TASK (this prompt only)
Make capture robust and leave exactly one well-defined hand-off seam. No stitching code.

## 3. CONTRACTS (copy exactly)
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

## 4. REQUIREMENTS
1. **`StorageGuard` (`app/data/`, pure math in `:core/storage/StoragePlan.kt` + tests):** `requiredForCapture(plannedFrames, imageW, imageH) = plannedFrames × (imageW × imageH × 0.5 bytes) × 1.25 + 150 MB` (0.5 B/px = conservative JPEG q95 size); `StatFs` on `filesDir` off the main thread. Start is blocked below the requirement with a panel (free vs needed, "Open storage settings" via `Settings.ACTION_INTERNAL_STORAGE_SETTINGS`, degrade gracefully if missing). During capture, before each shot require ≥ 60 MB free, else pause with the hint "Storage almost full" and offer Finish. Tests: 28 frames of 4000×3000 → exact bytes; boundary cases.
2. **Resume of interrupted captures:** `SessionLibrary` exposes sessions whose status is `CAPTURING` that are not the active one; Home shows a banner "Unfinished capture — N of M photos" with Resume / Discard. Resume re-opens the capture screen with `CaptureSession(existingFrames)` and `CaptureStateMachine(alreadyCaptured = ids)`; because the route `capture` takes no argument, pass the id through a one-shot `ResumeRequest` holder in `AppContainer` consumed by `CaptureViewModel` (document it). Resumed sessions keep the original `startHeadingDeg`: show a one-line "Aim at your original start direction" hint and let the user tap "I'm facing the start direction" which captures the current heading offset: store `capture.headingOffsetDeg` (add this optional field to `CaptureSection`, schema stays v1) and add it to `startHeadingDeg` in the state machine construction. Orphan cleanup: a `CAPTURING` session older than 7 days with < 3 frames is deleted on app start (off the main thread).
3. **Warnings (never block, shown once per capture as a dismissible banner):** battery < 15 % and not charging (`BatteryManager`), thermal status ≥ `THERMAL_STATUS_MODERATE` via `PowerManager.currentThermalStatus` (API 29+; skip below), low light (live exposure > 1/15 s → "Dim scene: move slowly"). Pure decision function in `:core` (`CaptureWarnings.evaluate(...)`) + tests.
4. **Capture thumbnail:** when a capture finishes write `thumb_capture.jpg` (≤ 512 px long side) = frame 0 downscaled with `BitmapFactory` `inSampleSize` (no full decode), orientation corrected for display (sensorOrientation from `session.camera`), atomic write; Gallery uses it for RAW cards (replace the `SphereGlyph` fallback only when the file exists). Done off the main thread inside the finish flow; a failure must not fail the capture.
5. **Hand-off seam:** define `interface StitchEnqueuer { suspend fun enqueue(sessionId: String): EnqueueResult }` in `app/stitch/` and `FeatureFlags.STITCHING = false`. `SavedPanel` shows a "Stitch now" button only when the flag is true (it calls the enqueuer, which step 13 implements). With the flag off, nothing user-visible mentions stitching. No fake implementation that pretends to stitch.
6. **Capture-screen polish:** shutter flash and hint pill respect "reduce motion" (`Settings.Global.ANIMATOR_DURATION_SCALE == 0`); a first-run coach overlay (shown once, flag in DataStore key `capture_coach_seen`, added to `AppSettings` defaults false) explaining dots, hold-still and the horizon start; TalkBack: the hint pill is a polite live region and the Done/Undo buttons have state descriptions.
7. **Tests (`:core`):** `StoragePlanTest`, `CaptureWarningsTest`, a resume test (`CaptureRunner` constructed from a session with 10 frames continues at frame id 10 and finishes with all 28), and a `SessionJson` test for the new optional field.

## 5. PITFALLS
- Resume must reuse frame ids correctly: next id = `frames.size`; never overwrite an existing JPEG.
- Do not call `StatFs` or decode bitmaps on the main thread.
- Do not request notification or location permissions here.
- Do not start any stitching or change the session status beyond `CAPTURED`.

## 6. FILES
`core/storage/StoragePlan.kt`, `core/capture/CaptureWarnings.kt`, `core/session/SessionModels.kt` (field), tests; `app/data/{StorageGuard,CaptureThumbnailWriter,ResumeRequest}.kt`, `app/stitch/StitchEnqueuer.kt`, `app/FeatureFlags.kt`, `app/ui/home/HomeScreen.kt` (+ViewModel), `app/ui/capture/*` (banners, coach, saved panel, storage panel), `app/ui/gallery/SessionCard.kt`, `AppContainer.kt`, `strings.xml`, settings defaults.

## 7. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` pass.
2. Fill the phone storage (or lower the guard constant temporarily) → Start is blocked with the panel.
3. Kill the app after 10 shots → Home shows the banner; Resume continues with 18 remaining targets and finishes; the final `session.json` has 28 frames and a valid `headingOffsetDeg`.
4. `thumb_capture.jpg` exists (≤ 512 px) and the RAW card in the Gallery shows it.
5. With `FeatureFlags.STITCHING=false` there is no stitching UI anywhere.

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
