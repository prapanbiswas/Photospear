# PROMPT 19 / 27 — Native stage 4: IMU-seeded bundle adjustment, shared focal, leveling, featureless frames
> Part D · Native stitching engine · Prerequisite: prompts 16–18 · Output: ~10 files · Pure C++ + doctest on synthetic sessions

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
Features and pairwise matches (with `cv::detail::MatchesInfo`) are produced and checkpointed; a `MatchGraph` (components, degrees) exists; the evaluation helpers (`alignmentErrorDeg`, `reprojectionErrorPx`) exist; synthetic sessions with ground truth exist.

## 2. YOUR TASK (this prompt only)
Implement stage **ALIGNMENT**: turn the IMU quaternions + accepted matches into one consistent, **gravity-levelled** set of camera rotations and one shared focal length, including frames that have no usable features. Output `work/cameras.json`. No warping, seams or blending.

## 3. CONTRACTS (copy exactly)
### CONTRACT `frames` — coordinate frames, quaternions, equirect canvas (binding; derived and cross-checked)

**Frames (all right-handed):**
- **IMU world `W`** — from `TYPE_GAME_ROTATION_VECTOR` (X,Y horizontal and arbitrary, **Z up**) or `TYPE_ROTATION_VECTOR` (X east, Y north, Z up).
- **Device `D`** — Android sensor axes in natural portrait: x → right, y → top of screen, z → out of the screen toward the user. The back camera looks along **−z_D**. The capture screen is locked to portrait.
- **Camera `C`** — OpenCV convention for the *stored* JPEG pixels: x → right along image width, y → down along image height, z → forward (into the scene).
- **CV world `V`** — the stitcher's world (OpenCV spherical warper): x → right, **y → DOWN**, z → forward. Canvas centre column looks along +z_V; the canvas top row is −y_V (up).

**Device→camera (back camera only).** `SENSOR_ORIENTATION = θ` ∈ {0,90,180,270} is the clockwise rotation that makes the stored image upright in natural portrait. Frames are stored with `JPEG_ORIENTATION = 0` (EXIF Orientation = 1, pixels in sensor layout), and MUST be read with `cv::IMREAD_IGNORE_ORIENTATION` (OpenCV auto-rotates by EXIF otherwise).
```
R_D_from_C(θ) = [[ cosθ, -sinθ,  0],
                 [-sinθ, -cosθ,  0],
                 [  0,     0,   -1]]            (= diag(1,-1,-1) · Rz(θ);  columns = camera axes in D)
θ=90 → [[0,-1,0],[-1,0,0],[0,0,-1]]
```

**Quaternions.** Stored as unit `(w,x,y,z)`, Hamilton convention, meaning `R_W_from_D` (rotates a device vector into the IMU world) — the same matrix `SensorManager.getRotationMatrixFromVector` returns. `Q → R`:
```
R = [[1-2(y²+z²), 2(xy-zw),   2(xz+yw)  ],
     [2(xy+zw),   1-2(x²+z²), 2(yz-xw)  ],
     [2(xz-yw),   2(yz+xw),   1-2(x²+y²)]]
```
Camera orientation in IMU world: `R_W_from_C = R_W_from_D · R_D_from_C(θ)`. A camera pixel ray `K⁻¹[u,v,1]ᵀ` is rotated by `R_W_from_C` into the world.

**IMU world → CV world** (constant): `M = [[1,0,0],[0,0,-1],[0,1,0]]` (x_V = X_W, y_V = −Z_W, z_V = Y_W; det = +1).
OpenCV `CameraParams.R` for frame i = `M · R_W_from_C,i` (OpenCV's R maps camera rays to the common world). `CameraParams.K` is built from `fxPx, fyPx, cxPx, cyPx` scaled to the working resolution.

**Fixture (use it in tests):** phone upright, back camera facing north, θ=90: `R_W_from_D = [[1,0,0],[0,0,-1],[0,1,0]]`; camera optical axis in `W` = (0,1,0); in `V` = (0,0,1) (canvas centre, on the horizon). Yaw +90° (turn right/east) → optical axis in `V` = (1,0,0).

**Equirect canvas.** Width `Wc`, height `Hc = Wc/2` (always exactly 2:1). Scale `s = Wc/(2π)`. For a unit direction `d=(x,y,z)` in `V`:
`px = Wc/2 + s·atan2(x, z)`, `py = s·(π − acos(y/|d|))`. So `py=0` is straight up (−y_V), `py=Hc` straight down, `px` increases to the right. This equals OpenCV `SphericalWarper` with `scale = s` and corner offset `(Wc/2, 0)`. The full canvas is ALWAYS the whole sphere — never derive it from `resultRoi` of the frames.

**Yaw/pitch/roll for UI only:** yaw = heading of the camera axis about world up, pitch = elevation of the camera axis above horizon (+ up), roll = rotation about the camera axis. Never store Euler angles in `session.json`; store quaternions.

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
1. **Seeds.** For each frame build `cv::detail::CameraParams` in **work-scale pixels**: `focal = fxPx · workScale`, `aspect = fy/fx`, `ppx/ppy` = work-scale principal point, `R = M · R_W_from_C` (CONTRACT `frames`, `CV_32F` 3×3; in OpenCV's stitching `R` maps camera rays to world rays, i.e. camera→world, which is exactly this chain). Keep the unmodified seeds `R_seed[i]`.
2. **Components.** Use the `MatchGraph`; run the adjustment **per connected component with ≥ 2 frames** on a re-indexed sub-problem (copy the `ImageFeatures` headers with keypoints only, remap `MatchesInfo` indices; never pass featureless/unmatched frames to OpenCV's adjuster).
3. **Pass 1 (focal + rotations).** `cv::detail::BundleAdjusterRay`, `setConfThresh(0.1)` — IMPORTANT: our pair confidences are `inliers/(8+0.3·matches)` and typically < 1, the OpenCV default of 1.0 would drop almost every edge — refinement mask: only `(0,0)` (focal) = 1, skew/ppx/aspect/ppy = 0; termination criteria 200 iterations / `DBL_EPSILON`. Compute `fShared` = median of the per-camera refined focals over all components (weight by the number of inlier matches of the camera; document the formula). If the median differs from the seed focal by more than 25 %, keep the seed and warn (guards against a bad solution).
4. **Pass 2 (rotations only).** Reset every camera's focal to `fShared`, refinement mask all zeros, run the adjuster again per component. Then **outlier pruning**: for each pair compute the median angular ray error of its inliers under the solution; pairs above `max(2°, 4 × global median)` get `confidence = 0`; if any were removed, re-run pass 2 once. Record removed pairs.
5. **Leveling (gauge fixing).** Per component solve the global rotation `G_c` that best maps the seeds onto the refined rotations (Kabsch/SVD on `Σ R_BA[i]·R_seed[i]ᵀ`, project to SO(3) with `det = +1`); final `R[i] = G_cᵀ · R_BA[i]`. This keeps the sphere consistent from BA while aligning tilt/roll with gravity (the IMU world's z axis). Do NOT use `waveCorrect`. Components of 1 frame are handled in item 6.
6. **Frames without features or without accepted pairs.** Per solved frame the correction `C_j = R[j] · R_seed[j]ᵀ`; for an unsolved frame take its 3 nearest solved frames by angle between forward vectors (use the seed quaternions), average their corrections with inverse-angle weights (quaternion average, sign-aligned), `R[u] = C̄ · R_seed[u]`. If NO frame is solved (all featureless), `R = R_seed` and add the warning `IMU_ONLY_ALIGNMENT`. Fewer than 3 usable frames in the session → error `ALIGNMENT_FAILED (6)`.
7. **Centre the panorama.** Rotate the whole solution about the CV vertical axis (y) so that frame 0's forward direction lands at canvas centre (azimuth `atan2(x,z)` = 0). Store the applied yaw offset.
8. **Sanity gates (warnings, not failures):** mean/max rotation change vs seeds, mean inlier reprojection error after BA (work px), number of components, removed pairs, `fShared` vs seed focal, per-frame source (`BA`, `INTERP`, `IMU`). If the mean reprojection error exceeds 6 px or any `R` is non-finite/non-orthonormal (re-orthonormalise via SVD, assert `det ≈ 1`), fall back to the IMU seeds for the affected component and warn.
9. **Output `work/cameras.json`** (atomic, checkpointed with the CONTRACT ledger key): `{ "workScale", "focalWork", "focalFull", "yawOffsetDeg", "cameras": [ {"id", "R": [9 floats row-major, camera→CV-world], "source", "residualPx"} ], "warnings": [...] }`, with documented conventions (so steps 20–21 read exactly this). Provide `loadCameras()` and a conversion `cameraParamsAt(scale)` returning `cv::detail::CameraParams` for any warp scale.
10. **Progress/cancellation:** stage 4 weight is small; report `current/total` per pass/component and check cancellation between iterations (run BA with the iteration cap in slices if needed).
11. **Tests (doctest; synthetic sessions through `SPHERECAM_SYNTH_DIR`, skipped with a message if unset):** `noisy` (σ 1.5°, drift 3°): `alignmentErrorDeg` mean < 0.3°, max < 0.8°; **leveling error** (new eval helper `levelingErrorDeg` = tilt part of the global rotation between estimate and truth after removing yaw) < 1°; `bad-focal` (8 % wrong seed): final `fShared` within 2 % of the true focal; `featureless-zenith`: zenith frame error < 3°; `drift`: mean < 0.5°; `missing-frames`: no crash and the removed frames' neighbours still aligned; all-featureless artificial session (strip keypoints) → `IMU_ONLY_ALIGNMENT`; 2-component graph → both solved and each levelled; pure unit tests for Kabsch (random rotations, noise-free ⇒ error < 1e-9), quaternion average with sign flips, orthonormalisation, yaw-offset centring (frame 0 azimuth 0 after centring), JSON round trip.
12. **CLI:** `stitch_cli --session <dir> --stage alignment` prints per-frame source/residual, `fShared`, errors vs ground truth when `ground_truth.json` exists.

## 5. PITFALLS
- Work-scale versus full-scale focal: never mix them; `cameras.json` stores both and says which is which.
- Rotation matrices passed to OpenCV must be `CV_32F`; `Mat` type mistakes fail silently.
- `BundleAdjusterBase` uses `confidence > confThresh` (strict) to build edges.
- Do not "fix" the Frame contract: if the synthetic ground truth disagrees with this stage by a constant rotation, the bug is in the chain M·R_W_from_C — find it, and say so in the REPORT.
- Seeds' yaw is arbitrary (GAME rotation vector); never compare headings with the compass here.

## 6. FILES
`cpp/include/spherecam/{alignment,camera_io,kabsch}.hpp`, `cpp/src/*.cpp`, `cpp/include/spherecam/eval.hpp` (+`levelingErrorDeg`), `cpp/tests/{test_alignment,test_kabsch,test_camera_io}.cpp`, `cpp/cli/stitch_cli.cpp` (modify), `cpp/CMakeLists.txt` (modify).

## 7. ACCEPTANCE
1. `scripts/host_build.sh` passes; with `SPHERECAM_SYNTH_DIR` set, every scenario threshold in item 11 holds (the REPORT prints the measured numbers).
2. `stitch_cli --stage alignment` on the 4000×3000 `noisy` fixture finishes and prints errors (give the runtime).
3. `cameras.json` for `clean` shows frame 0 at azimuth 0 and focal within 1 % of the truth.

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
