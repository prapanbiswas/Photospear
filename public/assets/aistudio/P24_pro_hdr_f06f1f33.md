# PROMPT 24 / 27 — Pro HDR: exposure brackets at capture, bounded-memory fusion before stitching
> Part E · Pro features and release · Prerequisite: prompts 11, 22, 23 verified on a real phone · Output: ~16 files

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
Capture and stitching work end to end with one frame per node. `FeatureFlags.PRO_HDR = false`; the Settings row "Pro HDR" is shown disabled; `capture.hdr` is always false; the request flag `hdrFusion` is rejected by the native pipeline; `FrameRecord.exposureFiles` and the `HDR_FUSE` stage (weight 20) exist only in the contracts.

## 2. YOUR TASK (this prompt only)
Implement Pro HDR for real: a **3-shot bracket per node** (−2 EV, 0 EV, +2 EV) captured while the phone is held still, and a native **HDR_FUSE** stage (exposure fusion, Mertens) that produces one fused frame per node with bounded memory before the normal pipeline runs on the fused frames.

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

## 4. REQUIREMENTS — capture side
1. **`HdrBracketPlanner` (`:core/capture/`, pure + tests):** input = live AE result (`exposureTimeNs`, `iso`), device limits (exposure range, ISO range, `maxFrameDurationNs`), blur budget exposure limit (`MAX_BLUR_PX`/speed logic of step 6), mode (`MANUAL_SENSOR` or `AE_COMPENSATION`); output = exactly three requests `(evStops, exposureNs, iso | aeCompIndex)`. Manual mode: EV scaling is applied to exposure time first until the blur limit for the NEGATIVE/zero frames and the maximum exposure for the positive frame, remaining stops via ISO (clamped to the range); the +2 EV frame may be longer than the blur budget only when the hold lasts that long (state it; the capture phase waits). AE-compensation mode: indices = `round(ev / compensationStep)` clamped to the range (e.g. step 1/3 ⇒ ±6). Tests: bright scene 1/1000 s ISO 50; indoor 1/30 s ISO 400; dark 1/10 s ISO 1600 hitting the ISO ceiling (the planner reports achieved EVs); AE-comp step 1/2 and 1/3; clamp behaviours.
2. **Camera (`Camera2Gateway`):** capability check `MANUAL_SENSOR` + `CONTROL_AE_COMPENSATION_RANGE/STEP`; a bracket is ONE `captureBurst` of three `TEMPLATE_STILL_CAPTURE` requests with AWB locked and the same everything else (`DISTORTION_CORRECTION_MODE`, stabilisation OFF, zoom); results arrive in order; images are written as `frames/fNNN.jpg` (0 EV, used for features fallback) and `frames/fNNN_m2.jpg`, `frames/fNNN_p2.jpg`. `StillResult` gains `exposureFiles: List<String>?` (`[m2, p2]` relative paths) and the per-shot metadata of the 0 EV frame; `FrameRecord.exposureFiles` is filled; the quaternion average spans the WHOLE burst window (start of the first exposure − pad … end of the last + pad). A partial burst (any shot failing) counts as a failed shot: delete all three files, state machine returns to READY with `CAPTURE_FAILED`.
3. **State machine / UI:** the CAPTURING phase lasts for the whole burst; add `CaptureTuning.HDR_EXTRA_COOLDOWN_MS = 300` (commented); the hint during the burst is "Hold still — HDR"; the HUD shows an "HDR" chip; the storage guard multiplies the requirement by 3; the Settings row becomes a real switch (`hdr_enabled`) and `FeatureFlags.PRO_HDR = true`; the switch is disabled with an explanation when the camera lacks both modes. A session records `capture.hdr = true` only if brackets were actually captured.
4. **Tests:** `HdrBracketPlannerTest`, runner test with a fake bracket-capable `ShutterPort` (hold, burst failure rollback deletes all three files, undo removes all three), session JSON round trip with `exposureFiles`.

## 5. REQUIREMENTS — native side
1. **`hdr_fusion.hpp/.cpp` (stage 1, weight 20 of the HDR job):** for each frame with `exposureFiles`, fuse the three JPEGs into `work/fused/fNNN.jpg` (q95, 4:4:4) using `cv::createAlignMTB()` (max shift 4 px at the working level, handles small hand shake) and `cv::createMergeMertens()` (contrast 1, saturation 1, exposure 1 weights, 8-bit output scaled ×255 and clamped). **Bounded memory:** process the frame in tiles of 1024×1024 with a margin of `3 · 2^6 = 192` px (the Mertens pyramid depth) — decode regions with the step-21 `decodeRegion` (all three exposures, same region), align using a global shift computed ONCE per frame on a 1-MP downscale, fuse, crop the core, and stream the result into the step-22 streaming JPEG encoder (`encodeFromTiles` style, one band at a time). Peak memory must stay under the HDR share of the planner (add an `hdr` entry to `MemoryPlan`: `3 × (tile+2·margin)² × 3 × 4 B + decode buffers`; tests assert the plan and the measured RSS).
2. **Pipeline:** with `hdrFusion = true` the driver runs HDR_FUSE first (weights from CONTRACT `jni_api`: HDR 20, others × 0.8), then FEATURES … on `work/fused/*.jpg` instead of `frames/*.jpg` (the frame path substitution happens in ONE place); frames without brackets (e.g. a mixed session) use their normal file and a warning is recorded. Remove the "HDR not implemented" rejection added in step 22. Checkpoint per frame (a fused file counts as done when it exists with a valid JPEG header and the ledger key matches: frame list, exposure files, tiles/levels constants); cancellation per tile.
3. **Synthetic HDR test data:** extend `tools/synth_session` with `--hdr`: every frame is rendered at gains 0.25 / 1 / 4 with 8-bit clipping (so single exposures lose highlight/shadow detail), saved as `_m2`, `_p2` files plus the 0 EV frame, and a `bright-sun` scenario (a very bright region 6 EV above the rest).
4. **Native tests (doctest, synthetic):** fused frame has strictly fewer clipped pixels (≤ 1 % vs ≥ 8 % for the 0 EV frame) on `bright-sun`; MTB alignment recovers a ±3 px shift between brackets; tile-wise fusion equals whole-image fusion within mean 1/255 / max 6/255 (exact equality is not expected); memory bound; resume after a kill mid-stage; mixed session warning; full pipeline on a `--hdr` session yields alignment error equal to the non-HDR run within 0.1°.

## 6. PITFALLS
- Mertens output is float in [0,1] (not 0–255): scale/clamp exactly once; do not tone-map twice.
- Exposure fusion is not true HDR radiance merging; do not claim HDR metadata (no gain map, no 10-bit) — the output is a normal 8-bit JPEG.
- AWB must stay locked across the three shots or the fusion shows colour banding.
- The bracket doubles/triples storage and capture time: re-check the storage guard and the hold-still hint, do not change `HOLD_MS` of normal captures.
- Never run fusion on the UI/Camera threads; native HDR runs inside the `:stitcher` process only.

## 7. FILES
`core/capture/HdrBracketPlanner.kt` + tests, `core/capture/CaptureTuning.kt`, `core/session/SessionModels.kt` (if needed), `app/camera/{Camera2Gateway,CameraCapabilities,CameraGateway}.kt`, `app/ui/capture/*` (chip, hint), `app/ui/settings/SettingsScreen.kt`, `app/FeatureFlags.kt`, `cpp/include/spherecam/{hdr_fusion,memory_plan,pipeline}.hpp`, `cpp/src/*`, `cpp/tests/test_hdr_fusion.cpp`, `tools/synth_session/*` (HDR), `strings.xml`.

## 8. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` and `scripts/host_build.sh` (+ synthetic HDR tests) pass.
2. Phone: enable Pro HDR, capture a high-contrast scene (window + room); each node yields three files; the stitched result shows recovered highlights and shadows compared with a non-HDR run of the same scene (the human compares).
3. Peak RSS during HDR_FUSE stays below the profile budget (from `stitch_report.json`); killing `:stitcher` during fusion resumes with the remaining frames.
4. Turning HDR off restores the single-frame behaviour exactly.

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
