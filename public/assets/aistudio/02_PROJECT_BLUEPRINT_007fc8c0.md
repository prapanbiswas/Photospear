# Project blueprint — SphereCam 360° Photo Sphere camera

## 1. Product in one paragraph
An offline Android app (minSdk 26, targetSdk 36) that guides the user through a ~28-frame spherical capture with gyro-driven on-screen targets, saves every frame to disk with its IMU orientation, stitches in a background foreground service (separate process, checkpointed, memory-planned) into a 2:1 equirectangular JPEG with GPano XMP/EXIF, exports to the gallery, and shows the result in a built-in 360° viewer (touch, gyro, three projections). No internet permission, no accounts.

## 2. Roadmap (27 prompts)
| Part | # | Prompt | What exists afterwards (how you verify) |
|---|---|---|---|
| A App shell + viewer | 01 | Project scaffold & toolchain | Empty app builds, tests run, manifest rules set. |
| | 02 | Design system, navigation, Home & Gallery | Themed shell, demo sessions, filters, multi-select. |
| | 03 | 360° viewer core (GLES 3.0, touch) | Test panorama spins smoothly, no seam artefacts. |
| | 04 | Viewer pro: gyro, projections, partial GPano, share | Gyro look-around, little-planet/fisheye, share. |
| | 05 | Settings, licences screen, onboarding, permissions | All settings persist; licence texts shown offline. |
| B Capture | 06 | Orientation math, steady detector, blur budget | JVM-tested maths and sensor providers (real + simulated). |
| | 07 | Grid planner, overlap graph, session store | 28-node plan matches reference table; crash-safe `session.json`. |
| | 08 | Capture brain (projection, state machine, averaging) | Scripted scenario captures 28/28 with no double fire. |
| | 09 | Capture screen with fake camera (2 milestones) | Full capture UX on phone/emulator without a camera. |
| | 10 | Camera2 foundation + Camera diagnostics | Correct preview, intrinsics, FOV, permission flow. |
| | 11 | Camera2 stills + integration | 28 real JPEGs with metadata and IMU quaternions. |
| | 12 | Hardening, resume, storage guard, thumbnail | Interrupted captures recoverable; hand-off seam defined. |
| C Background | 13 | `:stitcher` service, queue, IPC (fake engine) | Enqueue → progress → done → viewer, survives process kill. |
| | 14 | Export, Queue screen, re-stitch, thumbnails | Photo in system gallery; queue controls; delete rules. |
| D Native engine | 15 | Native scaffold, CMake, JNI self-test, 16 KB proof | Library builds on PC + Android; alignment PASS. |
| | 16 | Core utilities (session, planner, checkpoints, I/O) | Memory planner table; resume ledger. |
| | 17 | Synthetic sphere generator + ground truth | Error measured in degrees on a PC. |
| | 18 | Features + neighbour matching | ≥ 90 % neighbour pairs accepted on synthetic data. |
| | 19 | Bundle adjustment, focal, leveling | Mean error < 0.3°, tilt < 1° on noisy scenarios. |
| | 20 | Wrap-aware warper, gains, seams | Exclusive ownership, no seam at 0/360°. |
| | 21 | Tiled multiband blend | Tiled equals single-tile; bounded RSS. |
| | 22 | JPEG + EXIF + GPano + proxies + pipeline | `stitch_cli` makes a valid 8K sphere on a PC. |
| | 23 | JNI integration, degradation ladder | Real stitching on the phone; auto-retry at lower levels. |
| E Pro + release | 24 | Pro HDR (bracket + fusion) | Recovered highlights/shadows; bounded memory. |
| | 25 | Thermal/charging, diagnostics, Bangla, accessibility, large screens | Dependable behaviour, `bn` locale, TalkBack pass. |
| | 26 | Release engineering | Signed AAB, 16 KB proof, licence audit, Play texts. |
| | 27 | Optional toolchain upgrade | Controlled AGP/Gradle upgrade with rollback. |

## 3. Architecture
```
 :app (main process)                                   :stitcher (own process)
 ┌───────────────────────────────┐   Messenger IPC   ┌───────────────────────────────┐
 │ Compose UI (single activity)  │◄─────────────────►│ StitchService (foreground)    │
 │  Home/Gallery/Viewer/Queue/   │   intents         │  JobRunner → StitchEngine     │
 │  Settings/Capture             │                   │   ├ NativeStitchEngine → JNI  │
 │ Capture: Camera2Gateway +     │                   │   └ FakeStitchEngine (debug)  │
 │  CaptureRunner (core)         │   files only      │ queue.json (single writer)    │
 │ GLES viewer, MediaStore export│◄─────────────────►│ session.json while QUEUED/    │
 └───────────────┬───────────────┘                   │ STITCHING (single writer)     │
                 │ uses                              └───────────────┬───────────────┘
        :core (pure Kotlin/JVM: maths, planner, state machine,                     │ JNI
        session/queue models, presets, XMP, policies — unit-tested)                ▼
                                                      cpp/ spherecam_core (C++17): features → matching →
                                                      alignment → seams → tiled blend → JPEG/EXIF/XMP
```
Key decisions: Camera2 (not CameraX); manual DI (`AppContainer`); JSON files with atomic writes; custom GLES viewer; SIFT (default) or AKAZE, no non-free modules; tile-based multiband blending; streaming JPEG; process isolation + checkpoints.

## 4. Data on disk (`filesDir`)
`sessions/<id>/session.json`, `frames/fNNN.jpg` (+ `_m2/_p2` for HDR), `work/` (checkpoints, features, tiles; deleted after DONE), `out/pano.jpg`, `pano_view.jpg` (≤ 4096×2048), `pano_thumb.jpg`, `thumb_capture.jpg`, `stitch_report.json`; `queue/queue.json`; `logs/stitcher.log`. Exact schemas are the embedded contracts `session_json`, `runtime_files`, `service_ipc`, `jni_api`.

## 5. Engineering rules baked into every prompt
Permissive licences only; no `INTERNET`; never invent APIs; no stubs that pretend to work; every number commented; one step = one reviewable change; every REPORT lists NOT VERIFIED items.

## 6. Quality gates
Unit tests (`:core`, doctest), synthetic-sphere accuracy tests (prompts 17–22), on-device checklists per prompt, 16 KB alignment proof (15, 26), licence audit (26), release smoke test (26).
