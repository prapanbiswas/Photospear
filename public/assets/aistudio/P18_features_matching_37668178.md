# PROMPT 18 / 27 — Native stages 2–3: feature extraction and neighbour matching
> Part D · Native stitching engine · Prerequisite: prompts 16–17 · Output: ~12 files · Pure C++ + doctest on synthetic sessions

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
`cpp/` has the session reader, frame/image I/O, memory planner, checkpoints, progress reporter, evaluation helpers, and the Python synthetic-session generator with ground truth (step 17). No OpenCV algorithm has been used yet.

## 2. YOUR TASK (this prompt only)
Implement pipeline stages **FEATURES** and **MATCHING** as C++ modules that read a session, write checkpointed results to `work/`, and report progress/cancellation — and prove them against synthetic ground truth. Do not build alignment, seams or blending.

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

Stage ids, weights and error codes are those of the `jni_api` contract (FEATURES = stage 2, MATCHING = stage 3).

## 4. REQUIREMENTS
1. **`features.hpp/.cpp`:** `extractFeatures(session, plan, listener, ledger) -> FeatureSet`. Per frame, strictly one at a time: `loadForWork(path, plan.featureMp)` (≈ 0.75 MP), grayscale, optional CLAHE off (do not alter colours), detector from the request: **SIFT** (`cv::SIFT::create` — nfeatures 0, contrast threshold 0.04, edge threshold 10, sigma 1.6; descriptors `CV_32F`) or **AKAZE** (`cv::AKAZE::create`, descriptors binary). Never SURF, never contrib. Keep at most `MAX_FEATURES_PER_FRAME = 2500` using response-sorted **grid bucketing** (e.g. 8×6 cells, equal quota first, remainder by response) so features spread over the frame. Store keypoints in WORK coordinates plus the `scale` to full resolution. Write each frame's result to `work/features/fNNN.feat` (binary: magic, version, count, descriptor type/cols, keypoints `x y size angle response octave`, descriptor bytes) atomically; `loadFeatures(path)` round-trips exactly (test). Frames with `< MIN_FEATURES_FOR_MATCHING = 40` keypoints are flagged `featureless` (kept, but never matched). Memory: after saving, free the image and descriptors of that frame; only keypoint counts stay in RAM during this stage. Cancellation checked per frame and inside long loops; progress `current/total = frame/N`. Ledger key per CONTRACT (frames + featureType).
2. **`matching.hpp/.cpp`:** `matchNeighbours(session, features, plan, listener, ledger) -> PairwiseMatches` producing `std::vector<cv::detail::MatchesInfo>` (n×n, row-major like OpenCV: entry `i*n+j`, `src_img_idx/dst_img_idx`, `matches` as `cv::DMatch`, `inliers_mask`, `num_inliers`, `H`, `confidence`) **only for pairs listed as neighbours in the session** (symmetrised, both directions filled; the reverse entry has flipped matches and `H.inv()`). Your own pair loop (not `BestOf2NearestMatcher`, because you need cancellation, progress and IMU gating): for each pair load the two descriptor sets, `knnMatch` k = 2 (FLANN KD-tree for float descriptors with 4 trees / 32 checks, brute-force Hamming for binary), Lowe ratio `0.75`, then **mutual consistency** (keep a match only if the reverse direction picks the same partner), then `cv::findHomography(..., cv::RANSAC, 3.0 px at work scale, maxIters 2000, confidence 0.995)`. Confidence = `num_inliers / (8 + 0.3 · matches.size())` (the OpenCV formula; state it in a comment). Accept a pair when `num_inliers ≥ MIN_INLIERS = 12` and `inliers/matches ≥ 0.25`.
3. **IMU plausibility gate (protects against repetitive textures):** predict where image *j*'s centre lands in image *i* from the session quaternions and intrinsics (`H_pred = K_i · R_iᵀ-based relative rotation · K_j⁻¹`, scaled to work coordinates; use the CONTRACT `frames` conventions); reject a pair when the RANSAC homography maps that centre farther than `PLAUSIBILITY_FRACTION = 0.35` of the image width from the prediction. Constant, commented. If `gyroTrustworthy=false` widen the fraction to 0.6.
4. **Retry ladder for weak pairs:** if a neighbour pair with IMU overlap ≥ 0.25 yields too few inliers, retry once with matches restricted to those whose positions agree with `H_pred` within 12 % of the image width, then give up (pair stays empty). Record in the report: pairs attempted/accepted, per-pair inliers.
5. **Output:** `work/matches.bin` (versioned binary: all accepted pairs with their `DMatch` lists, inlier masks, `H`, confidence; round-trip tested) and a `MatchGraph` summary (adjacency of accepted pairs, connected components, per-frame degree) used by step 19. Progress `current/total = pairs done / pairs`.
6. **Tests (doctest, using synthetic sessions generated by step 17 at 800×600; the test fixture generator command is documented and the generated folders are read from an environment variable `SPHERECAM_SYNTH_DIR`; tests are skipped with a clear message when it is unset):** (a) `clean` — every neighbour pair with IMU overlap ≥ 0.15 is accepted with ≥ 12 inliers; (b) mean reprojection error of inliers under the GROUND-TRUTH rotations (`eval.hpp`) < 3 px at work scale; (c) `featureless-zenith` — the zenith frame is flagged featureless and has no matched pair; (d) repetitive-texture patch pairs are either rejected or consistent with the truth (never accepted with a wrong H: assert by the same reprojection test); (e) checkpoint resume: a second run does zero detector calls (count with a hook); (f) cancellation requested after 3 frames stops within 200 ms and leaves a resumable ledger; (g) the match graph of `clean` is connected, of `missing-frames` still connected, of a session with two disjoint halves reports 2 components. Pure unit tests that need no images: `.feat`/`matches.bin` round trips, grid bucketing quota logic, plausibility gate arithmetic, confidence formula.
7. **CLI:** `stitch_cli --session <dir> --stage features|matching` runs a stage and prints a summary table (frames, features, pairs, inliers, seconds).

## 5. PITFALLS
- SIFT keypoint counts depend on the image: never assume a number, always use the quotas.
- `DMatch` indices refer to the keypoint arrays of the SAME work scale; if a later stage needs full-resolution coordinates multiply by `scale`.
- Descriptor matrices must be `CV_32F` for FLANN; convert nothing else.
- Do not mutate the session's neighbour lists; the matcher only reads them.
- Keep peak memory within the planner's estimate; report measured RSS in the REPORT.

## 6. FILES
`cpp/include/spherecam/{features,matching,match_graph,feature_io}.hpp`, `cpp/src/*.cpp`, `cpp/tests/{test_features,test_matching,test_feature_io,test_match_graph}.cpp`, `cpp/cli/stitch_cli.cpp` (modify), `cpp/CMakeLists.txt` (modify), `tools/synth_session/README.md` (the exact commands for the fixtures).

## 7. ACCEPTANCE
1. `scripts/host_build.sh` passes the unit tests; with `SPHERECAM_SYNTH_DIR` set (generated by `tools/synth_session/make_all.sh`) all scenario tests pass.
2. `stitch_cli --session <clean> --stage matching` prints ≥ 90 % of neighbour pairs accepted and the connected-component count 1.
3. REPORT includes timing and RSS for the 800×600 clean set and a note on expected cost at 4000×3000.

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
