# PROMPT 08 / 27 — Capture brain: overlay projection, capture state machine, quaternion averaging
> Part B · Guided capture engine · Prerequisite: prompts 06–07 pass their tests · Output: ~14 files (pure Kotlin + tests; no UI, no camera)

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
`:core` has: `Vec3/Mat3/Quat`, `FrameMath`, `Angles`, `AngularVelocityEstimator`, `BlurBudget`, `SteadyDetector`, `CaptureTuning`, `GridPlanner/GridPlan/GridNode`, `Adjacency`, `CoverageChecker`, `SessionModels/SessionJson/FileSessionStore/SessionFinalizer`. `:app` has the sensor providers (real + simulated) and real session files. There is NO capture UI and NO camera code yet.

## 2. YOUR TASK (this prompt only)
Build, as pure testable Kotlin, everything the capture screen needs to *decide*: projecting planned nodes onto the screen, the capture state machine (which target is armed, when to fire, undo, finish report), averaging the IMU quaternion over an exposure window, and the pure orchestration that turns a finished shot into a `FrameRecord`. The UI (step 9) and the camera (steps 10–11) will only call these.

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

**Extra `CaptureTuning` constants** (add to the step-6 object, each commented): `MAX_ROLL_DEG = 20.0` (do not arm when the phone is rolled more; ignored when |pitch| > 80°), `MIN_FRAMES_TO_FINISH = 8`, `SENSOR_STALL_MS = 500`, `MANUAL_FIRE_MAX_ERR_DEG = 10.0`, `QUAT_WINDOW_PAD_MS = 30`, `QUAT_FALLBACK_WINDOW_MS = 150`.

**World direction of a planned node (IMU world: x east/arbitrary, y north/arbitrary, z up):** with `h = startHeadingDeg + yawDeg`, `p = pitchDeg`: `dir = (sin h·cos p, cos h·cos p, sin p)`. Camera forward in the IMU world = `R·(0,0,−1)` (step 6). Angular error = `angleTo`.

**Screen projection (portrait preview; device axes: right = +x, up = +y, forward = −z):** `d_dev = Rᵀ·d_world`; in front iff `d_dev.z < 0`; `xs = d_dev.x/(−d_dev.z)`, `ys = d_dev.y/(−d_dev.z)`; `px = W/2 + xs/tanH·(W/2)`, `py = H/2 − ys/tanV·(H/2)`. The preview is shown with "cover" fit; visible tangents: let `tH = tan(portraitH/2)`, `tV = tan(portraitV/2)`, `aS = tH/tV`, `aV = W/H`; if `aV < aS` then `tanV = tV`, `tanH = tV·aV` (sides cropped) else `tanH = tH`, `tanV = tH/aV` (top/bottom cropped).

## 4. REQUIREMENTS
1. **`core/capture/OverlayProjection.kt`:** `visibleTangents(...)`, `project(dDev, viewW, viewH, tanH, tanV): ScreenPoint(x, y, inFront, onScreen)`, `edgeGuidance(dDev, viewW, viewH, marginPx): EdgeArrow(x, y, angleDeg)` (position on an inset rectangle and rotation of an arrow pointing toward the target; for targets behind the camera use `atan2(d.y, d.x)` of the device-plane components; when `d.x = d.y = 0` point down). Tests: forward → centre; `xs = tanH` → right edge; behind → `inFront=false`; both cover-fit cases (e.g. 1080×2400 with 51.5×66 → sides cropped); arrow angles for the four screen directions.
2. **`core/capture/NodeMath.kt`:** `nodeDirectionWorld`, `cameraForwardWorld(q)`, `angularErrorDeg`, `nearestUncaptured(plan, captured, forward, startHeading): Pair<Int, Double>?`, and `plannedBasis(node, startHeadingDeg): CameraBasis` (step 7 type) with `h = startHeadingDeg + yawDeg`, `f = nodeDirectionWorld`, `right = (cos h, −sin h, 0)`, `up = right × f` (identical to `basis()` in the step-7 reference planner; at the poles `h` is the node's own yaw, which is 0). Tests with the CONTRACT fixture (phone upright facing +Y_IMU, `startHeading = 0` ⇒ node 0 error 0°); `plannedBasis` for yaw 0/pitch 0 gives right (1,0,0), up (0,0,1), forward (0,1,0); for the zenith node with `startHeading = 0`: forward (0,0,1), right (1,0,0), up (0,−1,0) (in general up = (−sin h, −cos h, 0)).
3. **`QuatAverager.kt`:** ring buffer of the last 2 s of `(timestampNs, Quat)`; `averageOver(startNs, endNs)` = sign-aligned weighted sum (flip any quaternion with negative dot against the first), normalised; falls back to the sample nearest the window centre; `latest()`; thread-confined (document it). Tests: `q` and `−q` average to the same rotation; a 20° sweep inside the window averages to ≈ the midpoint; empty window fallback.
4. **`CaptureStateMachine.kt`** (no coroutines, no clocks — time only from sample timestamps):
   - Construction: `(plan: GridPlan, startHeadingDeg: Double, alreadyCaptured: Set<Int> = emptySet())`.
   - Inputs: `onOrientation(sample, maxSpeedRadPerSec): CaptureStep` (`sample` = the step-6 `OrientationInput(timestampNs, q)`), `onSensorStall(stalled: Boolean)`, `onShutterCompleted(nodeId, tNs)`, `onShutterFailed(nodeId, reason, tNs)`, `onManualShutter(): CaptureStep` (uses the last sample it saw), `undoLast(): Int?`, `finishReport(): FinishReport`, and the getter `currentUi(): CaptureUiState` (cached; rebuilt only when something changed).
   - `CaptureStep(ui: CaptureUiState, command: CaptureCommand?)`, `CaptureCommand.FireShutter(nodeId)` emitted EXACTLY once per shot.
   - Phases: `READY` (armed or searching), `HOLDING`, `CAPTURING`, `COOLDOWN`, `FINISHED`, `PAUSED_SENSOR`. Candidate = the uncaptured node with the smallest angular error (hysteresis: keep the current candidate while its error < `LEAVE_ALIGN_DEG`); a `SteadyDetector` per candidate is reset when the candidate changes. Arming is blocked while `|roll| > MAX_ROLL_DEG` (hint `KEEP_UPRIGHT`) and while the speed exceeds `maxSpeedRadPerSec` (hint `MOVE_SLOWER` if aligned).
   - `CaptureUiState`: `phase`, per-node `NodeUi(id, state = CAPTURED | CURRENT | PENDING, errorDeg)`, `guidedTargetId` (first uncaptured in `plan.order`), `candidateId`, `holdProgress`, `angularErrorDeg`, `speedDegPerSec`, `hint` (`MOVE_TO_TARGET, HOLD_STILL, MOVE_SLOWER, KEEP_UPRIGHT, SHOT_TAKEN, ALL_DONE, SENSOR_LOST, CAPTURE_FAILED`), `capturedCount`, `plannedCount`, `canUndo` (≥ 1 shot, not CAPTURING), `canFinish` (`capturedCount ≥ MIN_FRAMES_TO_FINISH`), `headingDeg/pitchDeg/rollDeg`.
   - A failed shot returns to `READY` with `CAPTURE_FAILED` and a 1 s cool-down; `onManualShutter` fires at the nearest uncaptured node if its error ≤ `MANUAL_FIRE_MAX_ERR_DEG`, else `MOVE_TO_TARGET`.
   - `finishReport()`: `FinishReport(complete, uncoveredFraction, holes, missingNodeIds)` using `CoverageChecker` on the captured nodes' PLANNED bases (real quaternions are applied later by the finalizer). Cache by captured-set so UI updates never recompute it.
5. **`CaptureSession.kt` (pure orchestrator, MUTABLE and thread-confined — document it):** `CaptureSession(plan: GridPlan, startHeadingDeg: Double, existingFrames: List<FrameRecord> = emptyList())` owns a `QuatAverager` and the list of `FrameRecord`s (CONTRACT `session_json`; class names from step 7). API: `onSample(timestampNs: Long, q: Quat)`; `addFrame(nodeId: Int, still: StillResult, nowNs: Long): FrameRecord` where `StillResult(relativeFile: String, exposureTimeNs: Long, iso: Int, focusDistanceDiopters: Double, sensorTimestampNs: Long?, timestampsComparable: Boolean)` and the record's `id` = current frame count, `nodeId/ring/index/plannedYawDeg/plannedPitchDeg` come from `plan.nodes[nodeId]`, `capturedAtElapsedNs` = `nowNs`, `neighbors` = empty list (filled by the finalizer), and `quat` = `averageOver(sensorTs − PAD, sensorTs + exposure + PAD)` (PAD = `QUAT_WINDOW_PAD_MS`) when `timestampsComparable && sensorTimestampNs != null`, else `averageOver(nowNs − QUAT_FALLBACK_WINDOW_MS, nowNs)`; `removeLast(): FrameRecord?`; `frames: List<FrameRecord>` (read-only view); `capturedNodeIds(): Set<Int>`; `toSessionFile(base: SessionFile): SessionFile` (replaces `frames`, sets `status = CAPTURING`, `capture.plannedFrameCount = plan.nodes.size`).
6. **Scenario tests (`CaptureScenarioTest`)** with a scripted simulator (put the simulator in its own file `core/src/test/kotlin/app/spherecam/core/testutil/ScriptedSweep.kt`, public to the test source set, because step 9 reuses it): 100 Hz orientation samples that sweep to each node in `plan.order`, hold ±0.4° jitter for 450 ms, a fake shutter completing 120 ms after `FireShutter` — assert for the 51.5×66 plan: all 28 nodes captured, each `FireShutter` once, order respects guidance, no shot while speed > limit, jittery hold (±3°/s) never fires with a 2.8°/s limit, undo re-arms the node and deletes the last record, rolled-phone (40°) blocks arming, sensor stall pauses and resumes, `finishReport` after removing the zenith lists a hole with pitch ≥ 75°.

## 5. PITFALLS
- No `System.nanoTime()` anywhere in `:core`; tests must be deterministic and fast (< 2 s total).
- `FireShutter` must never be emitted twice for one hold (guard with the CAPTURING phase and the node id).
- Do not project with Euler angles; always use `Rᵀ·d_world` as in the contract.
- Angular errors use `|dot|` rules only for quaternions; directions use `angleTo` (no `acos` of an unclamped dot).
- Keep `onOrientation` allocation-light (it runs at 100+ Hz): reuse arrays, avoid `List` rebuilds when nothing changed (state objects may be cached when equal).

## 6. FILES
`core/capture/{OverlayProjection,NodeMath,QuatAverager,CaptureStateMachine,CaptureSession,CaptureUiModels}.kt` (+ `CaptureTuning` modified), matching tests incl. `CaptureScenarioTest`.

## 7. ACCEPTANCE
1. `./gradlew :core:test` passes in under 30 s; the REPORT lists each test name against the rule it proves.
2. The scenario test captures all 28 planned frames with zero double fires, and `finishReport` hole detection works.
3. `./gradlew :app:assembleDebug` still passes (no app change except compile fixes).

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
