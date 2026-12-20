# PROMPT 21 / 27 — Native stage 6: tiled multiband blending into raw tile files
> Part D · Native stitching engine · Prerequisite: prompts 16–20 · Output: ~10 files · Pure C++ + doctest on synthetic sessions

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
Per frame we have the camera (`work/cameras.json`), the gains (`work/gains.bin`), seam-scale ownership masks (`work/seams/*.png`, wrap-aware, exclusive) and the wrap-aware `warp` module (footprints, inverse-map warping with masks). The memory planner chooses tile cores, margin and band count. Nothing at full resolution has been produced yet.

## 2. YOUR TASK (this prompt only)
Produce the final canvas as a grid of **raw RGB tile files** (`work/tiles/t_rRR_cCC.rgb`) using tile-by-tile **multiband blending** with bounded memory, a source-region JPEG decoder, per-tile resume, and the horizontal wrap. JPEG encoding of the result is step 22.

## 3. CONTRACTS (copy exactly)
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

Canvas mapping, footprints and warping: exactly as defined and implemented in step 20 (`warp.hpp`).

## 4. REQUIREMENTS
1. **Tile grid (`tiles.hpp/.cpp`):** from `MemoryPlan`: cores `coreW × coreH` (multiples of 16) that exactly partition `Wc × Hc` (last row/column smaller — keep multiples of 2), margin `m = TILE_MARGIN_PX`. `TileRect{core, work}` where `work = core ± m` (horizontal range is UNWRAPPED and may be negative or exceed `Wc`; vertical range clamped to `[0,Hc)`). Write `work/tiles/grid.json`. Tests: partition exactness for 4096/6144/8192/12288 with every candidate core; margins for 3/4/5 bands; wrap tiles get negative/oversized `work.x`.
2. **Source decoder (`jpeg_region.hpp/.cpp`, libjpeg-turbo API directly):** `decodeRegion(path, rectFullRes, scaleDenom ∈ {1,2,4,8}) -> cv::Mat bgr8` using DCT scaling (`scale_num/scale_denom`) and, where the pinned 3.2.0 API allows it, `jpeg_crop_scanline` + `jpeg_skip_scanlines` for the region (follow `libjpeg.txt` of the pinned version; if cropping is refused for a configuration, decode full-width rows and discard — never decode the whole image when a region suffices unless forced). `chooseScaleDenom(canvasWidth, frameWidthPx, frameHFovDeg)`: the largest reduction that keeps source resolution ≥ `1.2 ×` the canvas resolution (degrees per pixel). Tests: region equals the crop of a full decode (max diff ≤ 1 for scale 1; ≤ 2 for reduced) on generated JPEGs; scale choice for 4096/6144/8192/12288 canvases with a 4000×3000, 66° frame (expect 1/4, 1/2, 1/2, 1/1 or the values your formula yields — print them); error handling for corrupt files (→ `IO_ERROR`).
3. **Per-tile blend (`compose.hpp/.cpp`):** for a tile: select frames whose unwrapped ROI (all three shifts) intersects `work`; for each such frame (stable order): compute the source bounding box of the tile region in the frame (project a dense sample of the region boundary, clamp, pad by 4 px), `decodeRegion` at the chosen denominator, `warpToRect` (a generalisation of `warpToRoi` that targets an arbitrary canvas rectangle; geometry modulo `Wc`), apply the gamma-space gain multipliers, build the **blend mask** = ownership mask upsampled to the tile (take the seam-scale mask, dilate 3×3 as OpenCV's sample pipeline does, `cv::resize` to canvas scale with `INTER_LINEAR`, threshold at 128, honour the wrap and the frame's instance shifts) AND the warped valid mask; convert the image to `CV_16S` and `feed` a `cv::detail::MultiBandBlender(false, numBands, CV_16S)` prepared for `work` (OpenCV may enlarge the ROI to multiples of `2^bands`; crop afterwards). `blend` → crop the core → write RGB8 raw file via temp + rename; free everything before the next tile (exactly ONE tile's pyramids alive). Band count comes from the plan (CONTRACT `presets` ladder: 5 / 4 / 3 / 3 for degrade levels 0–3); `numBands = 1` falls back to feather blending (`cv::detail::FeatherBlender`). Uncovered pixels stay black (no inpainting in v1) and are counted into `uncoveredFraction`.
4. **Resume at tile granularity:** `work/tiles/` is the source of truth: a tile counts as done only when its file exists with the exact byte size `coreW·coreH·3`; the ledger stores the BLEND key (frames, canvasWidth, seam finder, bands, gains hash); changing the key wipes tiles. After a kill the next run continues at the first missing tile. Tests with an injected failure after tile k.
5. **Progress:** `current/total` = tiles done; within a tile report fractional progress per fed frame so the percentage moves smoothly (BLEND is 40 % of the whole job). Cancellation between frames; a cancelled tile leaves no partial file.
6. **Equivalence and wrap tests (synthetic `clean` at canvas 2048 using the 800×600 frames, via `SPHERECAM_SYNTH_DIR`):** (a) tiled result with 512-px cores equals the result with ONE tile covering the canvas: mean abs difference ≤ 1/255 and max ≤ 4/255 over the core area; (b) the wrap: the difference between column 0 and column `Wc−1` is no larger than 1.5× the median adjacent-column difference elsewhere; (c) `compareToWorld` PSNR ≥ 25 dB on covered pixels (print it; tune the threshold only with a written explanation); (d) `exposure` scenario: mean colour step across former seam lines ≤ 4/255; (e) RSS stays ≤ the planner's blend estimate (print both); (f) resume after a simulated kill; (g) a frame that is corrupt → the stage fails with `IO_ERROR` and leaves earlier tiles intact.
7. **CLI:** `stitch_cli --session <dir> --stage blend [--width 4096]` and `--stage preview` which assembles the tiles into a quick downscaled PNG (`work/blend_preview.png`, ≤ 2048 wide, reading tile files row by row) so the human can look at the result before the JPEG encoder exists.

## 5. PITFALLS
- OpenCV's `MultiBandBlender` modifies its ROI; never assume `dst_roi` equals the request.
- Mask thresholds after upsampling must not create holes between neighbouring owners: owners are exclusive at seam scale; after upsampling use a ≥ 1 px overlap (dilate by 1 at canvas scale before ANDing) — test that no covered pixel ends up unowned.
- Keep warped images `CV_16S` as the blender requires; convert exactly once.
- No `UMat`/OpenCL: results must be identical on all devices.
- Memory: per tile `BLEND_BYTES_PER_PX = 30` is the contract bound; if you measure more, report it and propose a new constant, do not silently exceed the plan.

## 6. FILES
`cpp/include/spherecam/{tiles,jpeg_region,compose}.hpp`, `cpp/src/*.cpp`, `cpp/tests/{test_tiles,test_jpeg_region,test_compose}.cpp`, `cpp/include/spherecam/warp.hpp` (+`warpToRect`), `cpp/cli/stitch_cli.cpp` (modify), `cpp/CMakeLists.txt` (modify).

## 7. ACCEPTANCE
1. `scripts/host_build.sh` passes; with `SPHERECAM_SYNTH_DIR` all item-6 checks pass and the REPORT prints the measured numbers.
2. `stitch_cli --stage blend --width 4096` on the 4000×3000 `noisy` fixture runs with RSS under the stated budget (give peak RSS and time); `blend_preview.png` looks like a seamless sphere (the human compares it with the world image).
3. Killing the process mid-stage and restarting continues at the missing tiles.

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
