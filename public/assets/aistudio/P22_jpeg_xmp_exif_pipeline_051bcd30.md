# PROMPT 22 / 27 — Native stages 7–8: streaming JPEG encoder, EXIF + GPano XMP, proxies, full CLI pipeline
> Part D · Native stitching engine · Prerequisite: prompts 16–21 · Output: ~12 files · Pure C++ + doctest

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
Stages PREFLIGHT (plan), FEATURES, MATCHING, ALIGNMENT, SEAMS and BLEND exist as separate modules driven by `stitch_cli --stage …`; BLEND leaves raw RGB tile files plus `work/tiles/grid.json`. There is no JPEG output, no metadata, no single entry point that runs everything.

## 2. YOUR TASK (this prompt only)
Implement **ENCODE** (stream the tiles into a baseline JPEG with a bounded buffer, EXIF + GPano XMP written first), the **viewer proxy and thumbnail**, **FINALIZE** (verification, report, cleanup flags), and the **pipeline driver** `runPipeline(request, listener)` that runs all stages in order with checkpoints, progress, cancellation and error mapping — plus the full CLI. JNI wiring is step 23.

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

## 4. REQUIREMENTS
1. **Streaming encoder (`jpeg_writer.hpp/.cpp`, libjpeg-turbo compress API):** `encodeFromTiles(gridJson, tilesDir, outPath, quality, app1Segments)` writes `outPath.tmp` → `fsync` → rename. Per tile row assemble ONE band (`coreH × Wc × 3`) by `pread`-ing the matching rows from each tile file, then `jpeg_write_scanlines` in chunks of 16–64 rows. Settings: baseline, **`optimize_coding = FALSE`** (it would buffer the whole image's coefficients — forbidden), `JDCT_ISLOW`, 4:4:4 when `quality ≥ 95`, else 4:2:0, `JFIF` off (EXIF instead) — document each choice. APP1 markers (EXIF first, XMP second) are written right after `jpeg_start_compress` and before the first scanline via `jpeg_write_marker`. Peak memory = one band + libjpeg state (test with a 12288×6144 synthetic tile set; assert RSS < 120 MB above baseline on the host and print it). Errors from libjpeg (`error_exit` → `longjmp`/exception wrapper, no `exit()`) map to `IO_ERROR`; out-of-space → `NO_SPACE`. Preflight free-space check with the CONTRACT rule.
2. **EXIF (`exif.hpp/.cpp`):** minimal TIFF writer (little-endian) producing an APP1 `Exif\0\0` segment with IFD0 (Make, Model, Software = request `software`, DateTime, Orientation = 1, XResolution/YResolution 72, ResolutionUnit 2), Exif IFD (DateTimeOriginal, ColorSpace = 1 sRGB, PixelXDimension, PixelYDimension) and, ONLY when `request.exif.gps != null`, a GPS IFD (lat/lon rationals with refs, altitude + ref). Total segment ≤ 64 KB. Tests: a tiny independent parser in the test reads back every tag; GPS absent ⇒ no GPS IFD; rationals correct for 23.8123, 90.4125, 12.0 m (round-trip within 1e-4°).
3. **GPano XMP (`xmp.hpp/.cpp`):** packet with `GPano:UsePanoramaViewer = True`, `ProjectionType = equirectangular`, `FullPanoWidthPixels = CroppedAreaImageWidthPixels = Wc`, `FullPanoHeightPixels = CroppedAreaImageHeightPixels = Hc`, `CroppedAreaLeftPixels = CroppedAreaTopPixels = 0`, `InitialViewPitchDegrees = 0`, `StitchingSoftware`, `SourcePhotosCount`, and `PoseHeadingDegrees` only when `request.poseHeadingDeg` is non-null. The panorama is centred on frame 0 (step 19), so the initial view is the canvas centre: write `InitialViewHeadingDegrees` using EXACTLY the convention the step-4 `GpanoParser`/viewer consumes (the viewer starts at the canvas centre for the value you write); check that convention against the published Google GPano specification and state the result in the REPORT — if you cannot verify it, say so and keep the viewer's convention. Standard XMP header `http://ns.adobe.com/xap/1.0/\0`, packet wrapper with padding, total ≤ 65 502 bytes. Add the shared golden file `tools/golden/gpano.xmp` (generated by this code for a fixed request) and make BOTH the C++ test and the Kotlin `GpanoXmpTest` (step 14, `:core`) compare against it (modify that test); any difference is a bug in one of them.
4. **Proxy + thumbnail (`proxy.hpp/.cpp`):** after the full JPEG is verified, decode it back with DCT scaling (`decodeRegion` of step 21, full region, the largest reduction whose width ≥ 4096 — or no reduction when `Wc ≤ 4096`), `cv::resize(INTER_AREA)` to exactly 4096×2048 (or the canvas size when smaller), encode `pano_view.jpg` q90 with a GPano packet for THAT size (same helper, `FullPano… = proxy size`), then `pano_thumb.jpg` 512×256 q85 (no XMP needed). Atomic writes. Tests on a 2048-wide tile set: sizes exact, XMP present and consistent, proxy of a 12288 canvas never allocates a full-resolution buffer.
5. **FINALIZE (`finalize.hpp/.cpp`):** verify `pano.jpg` (header size == canvas, `jpegSize`; SOI/EOI present; XMP found by scanning the first 64 KB; EXIF parsable), write `stitch_report.json` (timings, peak RSS, counts, warnings, `uncoveredFraction`, effective plan, `degradeLevel`, error), and return the final code. Never delete frames/work here (Kotlin decides according to `keepRawFrames`).
6. **Pipeline driver (`pipeline.hpp/.cpp`):** `StitchErrorCode runPipeline(const StitchRequest&, ProgressListener&, CancelFlag&)`: parse the session, run the memory plan (PREFLIGHT, `BUDGET_INFEASIBLE`/`NO_SPACE` early), then FEATURES → MATCHING → ALIGNMENT → SEAMS → BLEND → ENCODE → FINALIZE with checkpoints, the CONTRACT progress weights (`ProgressReporter`), cancellation → `CANCELLED (1)`, and a single catch-all mapping `std::bad_alloc`/`cv::Exception` with `CV_StsNoMem` → `OUT_OF_MEMORY (7)`, other exceptions → `INTERNAL_ERROR (8)` (message to the log and the report). The report is written on EVERY exit path. HDR (`hdrFusion = true`) is not implemented yet: reject with `INVALID_REQUEST` and the message "HDR fusion arrives in a later build" — do not ignore the flag silently.
7. **CLI (`stitch_cli`):** `--session <dir> --width 4096 --quality 92 [--feature SIFT|AKAZE] [--budget 600] [--degrade 0] [--out <dir>]` runs the whole pipeline on a PC (builds the request JSON itself) and prints stage timings; `--resume` is the default (re-running continues from checkpoints); `--clean` wipes `work/`.
8. **End-to-end tests (synthetic sessions via `SPHERECAM_SYNTH_DIR`):** `clean` 800×600 frames at canvas 2048: total alignment error from `cameras.json` < 0.3°, `compareToWorld` PSNR ≥ 25 dB, output is a valid JPEG that OpenCV decodes at the exact size with the XMP/EXIF present; `noisy`, `exposure`, `featureless-zenith`, `missing-frames` finish with code 0 (missing frames ⇒ warning + non-zero `uncoveredFraction`); cancellation at 3 points (during FEATURES, BLEND, ENCODE) returns 1 within 1 s and a re-run completes; killing the process during BLEND and re-running yields the same bytes for `pano.jpg` as an uninterrupted run (determinism: fixed thread count in the test); `NO_SPACE` simulated with an injected free-space function.
9. **Docs:** `cpp/README.md` gains a section "Running the pipeline on a PC" with the exact commands.

## 5. PITFALLS
- libjpeg errors must never terminate the process; always install a custom `error_mgr`.
- Marker order: EXIF APP1 before XMP APP1; both before image data; each ≤ 65 533 payload bytes.
- Do not decode the finished 100-MP JPEG at full size for the proxy.
- Progress must be monotonic across resume; ENCODE (12 %) must report per band.
- Do not change the Kotlin side here except the shared golden-file test.

## 6. FILES
`cpp/include/spherecam/{jpeg_writer,exif,xmp,proxy,finalize,pipeline}.hpp`, `cpp/src/*.cpp`, `cpp/tests/{test_jpeg_writer,test_exif,test_xmp,test_proxy,test_pipeline}.cpp`, `cpp/cli/stitch_cli.cpp` (replace the stub with the full runner), `tools/golden/gpano.xmp`, `core/src/test/.../GpanoXmpTest.kt` (modify), `cpp/README.md`, `cpp/CMakeLists.txt`.

## 7. ACCEPTANCE
1. `scripts/host_build.sh` passes; with `SPHERECAM_SYNTH_DIR` all end-to-end checks pass (REPORT prints PSNR, alignment error, timings, peak RSS).
2. `stitch_cli --session <noisy 4000×3000> --width 8192 --quality 98` produces `pano.jpg` (8192×4096) that opens in an image viewer and in any GPano-aware viewer as a sphere; `exiftool` (human) shows Make/Model/Software and the GPano tags.
3. The golden-file tests pass in C++ and Kotlin.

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
