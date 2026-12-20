# PROMPT 20 / 27 — Native stage 5: equirectangular warper (wrap-aware), gain compensation, seam masks
> Part D · Native stitching engine · Prerequisite: prompts 16–19 · Output: ~12 files · Pure C++ + doctest on synthetic sessions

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
`work/cameras.json` gives, per frame, `R` (camera→CV-world, panorama already centred on frame 0), the shared focal (work and full scale) and principal point. Synthetic sessions with ground truth and the evaluation helpers exist. Nothing has been warped yet.

## 2. YOUR TASK (this prompt only)
Implement (a) the **custom equirectangular warper** used by this stage AND by the blend stage (step 21): ROI computation, wrap-around handling, pole frames, inverse-map warping with masks; (b) **gain compensation** (own least-squares solver); (c) **seam finding** at low resolution with wrap-aware context. Output `work/gains.bin`, `work/seams/` and `work/seams.json`. No full-resolution tiles, no blending, no JPEG.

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

**Canvas mapping (binding; equals `cv::detail::SphericalWarper`):** for a canvas of width `Wc` (height `Wc/2`), `s = Wc/(2π)`. Direction `d` in the CV world (y down, z forward): `px = Wc/2 + s·atan2(x, z)`, `py = s·(π − acos(y/|d|))`. Inverse: `θ = (px − Wc/2)/s`, `y = −cos(py/s)`, `r = sin(py/s)`, `x = r·sinθ`, `z = r·cosθ`. Camera pixel for world direction `d`: `c = Rᵀ·d`, visible iff `c.z > 0`, `u = f·c.x/c.z + ppx`, `v = aspect·f·c.y/c.z + ppy`.

## 4. REQUIREMENTS
1. **`warp.hpp/.cpp`:** `FrameFootprint computeFootprint(camera, imageSizeWork, Wc)` → unwrapped ROI `{x0, y0, w, h}` (x0 may be < 0 or ≥ Wc when the frame crosses the 0/360° seam): sample the image border densely (≥ 200 points per edge) + corners, project to canvas, unwrap azimuths continuously around the frame centre; **pole frames** (the world ±y axis falls inside the image) get a full-width ROI (`w = Wc`) from the canvas edge to the farthest border row (+ 2 px margin). `warpToRoi(img, camera, Wc, roi, interp) -> {cv::Mat bgr8, cv::Mat mask8}` via per-pixel inverse mapping (`cv::remap` with float maps built from the formulas above, bilinear; build maps in row blocks to bound memory; azimuth columns outside `[0,Wc)` are taken modulo `Wc` for the geometry only). Mask = visible AND inside the image minus a 2-px border (avoids edge colour bleeding). Also `warpMaskOnly` for stages that need masks only. Tests: footprint of a frame at the centre is symmetric and matches the analytic FOV extent (±0.3°); a frame at azimuth 180° (after centring on frame 0) has `x0 < 0` or `x0 + w > Wc` consistently; the zenith frame has `w == Wc`; warping a synthetic frame (`clean`, from `SPHERECAM_SYNTH_DIR`) and comparing with the ground-truth world resized to the canvas gives mean absolute difference < 6/255 on valid pixels (print it); a rotation-only check: warping with `R` and with `R` yaw-shifted by exactly `Wc` px worth of azimuth gives the same pixels.
2. **Seam-scale preparation:** `seamCanvasW = plan.seamCanvasW` (= `min(2048, canvasWidth/2)`); decode each frame ONCE at the size needed (`loadForWork` target so that the warped footprint resolution matches), warp to its ROI and keep image+mask in RAM (the planner budget covers `nFrames × seamPixels × 8 B`). Cancellation per frame.
3. **Gain compensation (`gain.hpp/.cpp`, own solver, no OpenCV class):** work in linear light: convert with `pow(v/255, 2.2)` before averaging. For every overlapping pair `(i,j)` (ROIs intersect, in wrap-aware coordinates) compute per channel `I_ij` = mean linear intensity of image `i` over the pixels where BOTH masks are set (eroded by 4 px) and `N_ij` = that pixel count (skip pairs with `N_ij < 500`). Solve per channel `A·g = b` with `A(i,i) = Σ_j N_ij (2 I_ij²/σ_n² + 1/σ_g²)`, `A(i,j) = −2 N_ij I_ij I_ji/σ_n²`, `b(i) = Σ_j N_ij/σ_g²`, `σ_n = 10`, `σ_g = 0.1` (the Brown–Lowe formulation used by OpenCV; constants named and commented, intensities scaled to 0–255 like OpenCV). Normalise gains so their geometric mean is 1, clamp to `[0.5, 2.0]`, and convert to gamma-space multipliers `g^(1/2.2)` for application (`v·g^(1/2.2)` in gamma space equals `g` in linear light). Disconnected components are solved separately. Store `work/gains.bin` (versioned, per-frame RGB multipliers). Tests: two flat images with known ratio 0.8 → recovered within 1 %; three-frame chain; a frame with no overlaps keeps gain 1; clamp works; component isolation; synthetic `exposure` scenario (±30 % jitter) → corrected overlap-mean ratios within 3 %.
4. **Seams (`seams.hpp/.cpp`):** apply the gains, then find seams with `cv::detail::GraphCutSeamFinder(GraphCutSeamFinderBase::COST_COLOR_GRAD)` for degrade levels 0–1 and `cv::detail::VoronoiSeamFinder` for levels 2–3 (CONTRACT `presets`), on `CV_32F` images as OpenCV requires. **Wrap-aware context:** build *instances* of every frame at shifts `{−Wc, 0, +Wc}` whenever the shifted ROI intersects the extended canvas `[−E, Wc+E)` with `E = max ROI width`; run the finder on all instances together (corners = unwrapped ROI origins); then fold the results back: a canvas column `c ∈ [0,Wc)` takes its mask value from the instance in which that column lies in the MAIN zone (`[0,Wc)` after shifting back); extension-zone masks are discarded (they only supply context). Result per frame: mask at its ROI in canvas coordinates (wrap-split if needed), ownership exclusive (each covered canvas pixel owned by exactly ONE frame). Ensure every covered pixel stays owned (post-pass: assign unowned covered pixels to the frame with the greatest distance-to-border). Save masks as 8-bit PNG `work/seams/sNNN.png` plus `work/seams.json` (ROIs, scale, finder used) atomically; checkpoint key per CONTRACT ledger (frames, canvasWidth, seam finder).
5. **Quality measures (stored in the report):** covered fraction of the canvas, number of unowned pixels (must be 0), mean seam length, `seamEnergy` (helper from step 17) sampled on seam pixels, number of frames that own less than 1 % of their footprint (warning `FRAME_MOSTLY_HIDDEN`).
6. **Progress:** SEAMS stage `current/total` = steps (warp frames, gains, finder, fold). Cancellation between frames and between finder calls.
7. **Tests (synthetic sessions):** exclusive ownership and full coverage on `clean`; **no seam artefacts across the 0/360° wrap**: the ownership of columns `[0,5)` and `[Wc−5,Wc)` differs only where different frames genuinely own them, and a synthetic 2-frame wrap case (hand-made cameras) produces a seam inside the overlap, not at the border; `exposure` scenario: mean abs colour step across seams after gains < 4/255; Voronoi path produces exclusive ownership too; memory: measured RSS stays below the plan estimate (print both).
8. **CLI:** `stitch_cli --session <dir> --stage seams` (runs the earlier stages from checkpoints if missing) writes a debug preview `work/seams_preview.png` (each frame's mask in a distinct colour over the canvas) — the human opens it to judge seams.

## 5. PITFALLS
- Use exactly the CONTRACT mapping; `acos` argument clamped to [−1, 1]; `atan2` handles the seam.
- `GraphCutSeamFinder` and `VoronoiSeamFinder` treat the canvas as planar: the instance/shift trick is the only wrap handling — do not rely on OpenCV for it.
- Pole frames have huge ROIs: stream/limit memory (ROI × 4 bytes × instances) and count them in the plan.
- Masks passed to OpenCV finders are modified in place; keep your own copy of the warped masks.
- Never blend or convert gains to 8-bit before the seam finder (float images).

## 6. FILES
`cpp/include/spherecam/{warp,gain,seams,canvas}.hpp`, `cpp/src/*.cpp`, `cpp/tests/{test_warp,test_gain,test_seams}.cpp`, `cpp/cli/stitch_cli.cpp` (modify), `cpp/CMakeLists.txt` (modify).

## 7. ACCEPTANCE
1. `scripts/host_build.sh` passes; with `SPHERECAM_SYNTH_DIR`, all item-7 tests pass and the REPORT prints the measured numbers (warp error, gain error, step across seams, RSS vs estimate).
2. `seams_preview.png` for the `clean` 4000×3000 fixture shows coherent, non-fragmented regions with no vertical line at the canvas border.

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
