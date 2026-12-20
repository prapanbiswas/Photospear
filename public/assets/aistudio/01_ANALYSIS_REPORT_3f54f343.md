# Analysis of the original master prompt — problems found and how the pack fixes them

The original prompt is a strong product vision (guided capture, background stitching, GPano output, offline viewer, permissive licences). It cannot work as written as ONE request, and several technical instructions would cause failures on real phones. This report lists what was changed and why.

## A. Process problems
| # | Problem in the original | Fix in the pack |
|---|---|---|
| A1 | One giant request: no AI answer can contain the whole app, and errors compound. | 27 sequential prompts, each 8–20 files, each with acceptance checks and a rollback tag. |
| A2 | Order started with capture and native code; you wanted UI/UX and the 360° viewer first. | Prompts 1–5 are shell, design system, viewer (gyro, 3 projections, GPano) and settings; capture and engine come later. |
| A3 | No definition of "done" per part, no way to test the stitcher without a phone. | Every prompt has ACCEPTANCE + REPORT (`DONE / HUMAN CHECKLIST / NOT VERIFIED / ASSUMPTIONS / NEXT`). Prompt 17 builds a synthetic sphere generator with ground truth so alignment and seams are measured in degrees on a PC. |
| A4 | Later parts depend on earlier interfaces that were only described in prose. | Shared **contracts** (frames, `session.json`, runtime files, JNI API, service IPC, presets, nav/settings, versions, repo layout) are pasted verbatim into every prompt that needs them. |

## B. Platform and release problems (verified by research in this session)
| # | Problem | Fix |
|---|---|---|
| B1 | Foreground service: no handling of the Android 15+ time limit for `mediaProcessing`/`dataSync` (6 h per 24 h, mandatory `onTimeout()`), start restrictions, or API-dependent type. | Service contract with API-aware `ServiceCompat.startForeground`, both `onTimeout` overloads, checkpoint-and-requeue, restart handling (prompt 13). |
| B2 | Nothing about Google Play's target-API rule (API 36 from 2026-08-31) or **16 KB page-size** support for native libraries. | Pinned toolchain (NDK 28.x, AGP ≥ 8.5.1, targetSdk 36), `verify_16kb.sh`, alignment checks in prompts 15 and 26. |
| B3 | "OpenCV 4.x / 5.x", "CameraX (or Camera2)", WorkManager: undefined versions and choices. | Pinned versions (OpenCV 4.14.0; 5.0.0 avoided), single choice per decision, no WorkManager (own persistent queue gives exact control of foreground-service rules). |
| B4 | MediaStore export ignores API 26–28 (no scoped storage). | Documented limit: automatic export from API 29; older devices export via the system file picker/share (prompt 14). |
| B5 | Licence screen without a rule on texts. | Texts must be downloaded byte-for-byte from upstream by a script; validator rejects GPL-family and unknown SPDX ids. |
| B6 | Viewer options (PanoramaGL / Photo Sphere Viewer in WebView) add dependencies and weaker offline/gyro control. | Custom GLES 3.0 viewer (prompts 3–4): fewer dependencies, exact control of gyro and projections. PanoramaGL and WebView viewers are **not used**. |

## C. Technical design problems
| # | Original instruction | Problem | Fix |
|---|---|---|---|
| C1 | `getRotationMatrixFromVector` + `remapCoordinateSystem`, "yaw/pitch/roll" | Frame conventions undefined; Euler angles break near the zenith/nadir. | One **frame contract** (IMU world, device, camera, CV world; quaternion = `R_W_from_D`), verified numerically; all code uses rotation matrices/quaternions, never Euler. |
| C2 | CameraX (or Camera2) | CameraX hides exposure/timestamp details needed to align IMU samples with the exposure and to read intrinsics. | Camera2 with `LENS_INTRINSIC_CALIBRATION` (with documented fallbacks), sensor timestamps compared with IMU time only when the timestamp source is REALTIME, JPEG stored in sensor layout. |
| C3 | "4-to-8 neighbour grid" adjacency | Breaks at the poles, with unequal ring counts and at 0°/360°. | Planner (tested reference port) + **overlap-based adjacency** computed from the *actual captured quaternions* at finalize time; symmetric, connected, wrap-aware. |
| C4 | Auto-fire "when steady" | No tuning, no blur model. | Capture brain with hysteresis, speed limit derived from exposure time and focal length (blur ≤ 1.5 px), roll limit, undo, sensor-stall handling; scenario-tested in pure Kotlin. |
| C5 | Fuse 3 HDR exposures immediately at capture and discard brackets | Heavy CPU/RAM while the user must hold still; loses re-stitch flexibility. | Brackets are stored; fusion happens in the stitcher with tile-wise, bounded-memory Mertens (prompt 24). |
| C6 | `HomographyBasedEstimator` "seeded with IMU" | That estimator takes no IMU seeds. | Cameras are seeded directly from IMU quaternions; per-component `BundleAdjusterRay`, shared-focal second pass, outlier pruning; BA confidence threshold lowered (default 1.0 would drop nearly every edge). |
| C7 | `waveCorrect()` | Meant for horizontal strips; wrong for a full sphere. | Gravity leveling by Kabsch alignment to the IMU world, centring on frame 0; featureless frames placed by interpolated IMU corrections. |
| C8 | `BlocksGainCompensator` on 32×32 blocks | Heavy and not deterministic across scales. | Own least-squares gain solver in linear light (Brown–Lowe formulation), global per-channel gains; block gains left as a possible later improvement. |
| C9 | 2–4 horizontal strips, 150 px overlap, 12K output | A full-width strip still needs very large pyramids; fixed padding not tied to band count. | 2-D **tile grid** sized by a memory planner (300/500/900 MB profiles), margin `3·2^bands`, raw tile files, then streaming JPEG; horizontal wrap handled by unwrapped coordinates and instance shifts. |
| C10 | libjpeg-turbo "stream scanlines" | `optimize_coding` buffers all coefficients in RAM; metadata order unspecified. | Baseline, no optimise, EXIF then XMP written before the first scanline; proxies by DCT-scaled decode. |
| C11 | Fixed stage percentages (0–25 %, …) | Blend dominates real time; the bar would stall. | Measured weights (blend 40 %, features 20 %, …) with monotonic, rate-limited progress and resume jumps. |
| C12 | No crash/kill story | Android kills background processes; a 5-minute job would restart from zero. | Stage and tile **checkpoints**, resumable ledger, queue file with a single writer, degradation ladder (levels 0–3) on OOM. |
| C13 | Disk usage unspecified | Stitching needs several times the canvas size in temporary files. | Free-space rule (3.6 B/px + frames + 200 MB) enforced before capture and before stitching. |

## D. Things deliberately NOT promised
- Nothing was compiled or run here (no Android SDK/NDK/OpenCV in the working environment). Android, Camera2 and OpenCV integration risks are mitigated by small steps, self-tests and fallback paths, not eliminated.
- Quality thresholds (blur limit, hold time, inlier counts, PSNR targets) are starting values; real-device tuning is expected.
- OpenCV's bundled third-party licence notices and the exact AAR contents must be read from the real artefacts (prompts 15 and 26 do this).
- Camera2 behaviour differs between manufacturers (intrinsics availability, timestamp source, distortion correction); the Camera diagnostics screen exists to expose this early.
- The Bangla translation needs a native-speaker review.
