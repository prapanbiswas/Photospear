# PROMPT 06 / 27 — Orientation math, steady-hold detector, motion-blur budget
> Part B · Guided capture engine · Prerequisite: prompts 01–05 done · Output: ~12 files (mostly pure Kotlin + tests)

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
`:core` has `ViewerMath`, a minimal `Quat.kt` (normalize, slerp, toMatrix, fromMatrix), `Presets.kt`, settings models. `:app` has `sensors/OrientationSource.kt` (flow of `OrientationSample` from the best rotation-vector sensor) and the viewer. Capture has not been started. This step builds the **math brain** of the capture screen, with zero Android dependencies in the logic.

## 2. YOUR TASK (this prompt only)
Implement, in pure Kotlin with exhaustive unit tests: vector/matrix/quaternion maths, the frame conversions of CONTRACT `frames`, camera yaw/pitch/roll for the UI, angular velocity estimation, the **steady-hold detector** that decides when the shutter fires, and the **blur budget**. Then split the app-side sensor wrapper into an interface with a real and a simulated implementation (so capture UI can be developed and tested on an emulator).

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

**Capture timing constants (put them in one `CaptureTuning` object, each with a comment):** `ENTER_ALIGN_DEG = 3.5` (reticle within this angle of the target to start holding), `LEAVE_ALIGN_DEG = 5.5` (hysteresis: leave only beyond this), `HOLD_MS = 350`, `MAX_SPEED_CAP_DEG_S = 12.0`, `MIN_SPEED_FLOOR_DEG_S = 1.0`, `MAX_BLUR_PX = 1.5`, `PATIENCE_MS = 2500` (if the user has been aligned and below `2× floor` for this long, fire anyway so dim scenes never dead-lock), `COOLDOWN_MS = 600` (after a shot), `VELOCITY_WINDOW_MS = 120`.

## 4. REQUIREMENTS
1. **`core/math/Vec3.kt`, `Mat3.kt`, `Quat.kt`** (Double precision; immutable `data class`es). `Vec3`: plus, minus, times, dot, cross, norm, normalized, `angleTo` (stable `atan2(|a×b|, a·b)`). `Mat3`: row-major, `times(Mat3)`, `times(Vec3)`, `transpose`, `det`, `isRotation(eps)`, `rotX/rotY/rotZ(deg)`, `IDENTITY`. `Quat (w,x,y,z)`: `normalized`, `conjugate`, `times`, `rotate(Vec3)`, `toMat3`, `fromMat3` (Shepperd, branch on the largest of trace/diagonal), `slerp` (short path, falls back to nlerp for tiny angles), `angleTo(other)` in radians, `fromAxisAngle`. Extend the step-4 `Quat` without breaking its API (migrate callers if the type changes; keep Float helpers only if the viewer needs them).
2. **`core/math/FrameMath.kt`** implementing CONTRACT `frames` exactly: `rDeviceFromCamera(sensorOrientationDeg)`, `rWorldFromCamera(qWorldFromDevice, sensorOrientationDeg)`, `cameraForwardWorld(q)` (= `R·(0,0,−1)`, independent of θ), `imuToCvWorld: Mat3` (= `M`), `cvCameraRotation(q, θ) = M·R_W_from_C`. **`core/math/Angles.kt`:** for the portrait capture camera compute `headingDeg` (`atan2(f.x, f.y)`, clockwise from +Y, 0..360), `pitchDeg` (`asin(f.z)`, + up) and `rollDeg` (angle of the device's +y axis relative to the horizontal-right vector; + = top of the phone tilts right) with a documented fallback when `|pitch| > 85°` (roll computed from the device-up vector projected on the horizontal plane; heading held from the previous sample — expose as nullable/`Double.NaN` and test it).
3. **`core/capture/AngularVelocityEstimator.kt`:** push `(timestampNs, quat)`; returns rad/s from the rotation angle between the oldest and newest sample inside `VELOCITY_WINDOW_MS` (never from Euler angles; handles `q` and `−q` equivalence; returns `null` until ≥ 2 samples span ≥ 30 ms; resets on a timestamp jump > 500 ms).
4. **`core/capture/BlurBudget.kt`:** `maxAngularSpeedRadPerSec(exposureTimeNs: Long, fxPx: Double): Double = clamp(MAX_BLUR_PX/(t·fxPx), floor, cap)`. Tests: t=1/100 s, fx=3080 → 2.79°/s; t=1/1000 s → capped 12°/s; t=1/10 s → floored 1°/s; unknown exposure (≤ 0) → default 6°/s.
5. **`core/capture/SteadyDetector.kt`:** pure state machine, no clocks inside — time comes from sample timestamps. `update(sample: OrientationInput(timestampNs, q), targetForwardWorld: Vec3, cameraForwardWorld: Vec3 (derived inside from q), maxSpeedRadPerSec: Double): SteadyResult(state, holdProgress 0..1, angularErrorDeg, speedDegPerSec)` with states `NOT_ALIGNED, ALIGNED_MOVING, HOLDING, READY, COOLDOWN`. Rules: enter alignment below `ENTER_ALIGN_DEG`, leave above `LEAVE_ALIGN_DEG` (hysteresis); `HOLDING` requires speed ≤ max for the whole hold; the hold timer resets when speed exceeds max or alignment is lost; `READY` is emitted exactly once, then `COOLDOWN` for `COOLDOWN_MS`; patience rule as in the constants; `reset()` and `setCooldownUntil`. Tests with synthetic sample sequences: steady → READY after ≥ 350 ms; jitter above the speed limit never fires; leaving at 5° does not flicker; patience fires; READY emitted once; timestamps going backwards are ignored safely.
6. **App side (`sensors/`):** introduce `interface OrientationProvider { val sensorKind: SensorKind; fun samples(): Flow<OrientationSample> }`, make the step-4 class `SensorOrientationProvider : OrientationProvider` (behaviour unchanged, rename carefully and fix callers, including the viewer), and add `SimulatedOrientationProvider` (yaw/pitch/roll driven by `MutableStateFlow` that a touch-drag UI will set; emits at 60 Hz while collected; `sensorKind = SIMULATED`). `AppContainer.orientationProvider(simulated: Boolean)` returns the right one. Update `SensorKind` to `GAME, MAGNETIC, SIMULATED, NONE`.

## 5. PITFALLS
- Quaternions `q` and `−q` are the same rotation: any distance/velocity code must use `|dot|`.
- Never compute angular speed by differencing yaw/pitch (wraps at ±180°, gimbal at the poles).
- Do not put wall-clock/`System.nanoTime()` calls in `SteadyDetector`; tests must be deterministic.
- `Quat.fromMat3` numerical failure at trace ≈ −1: use the largest-diagonal branch.
- Keep `:core` free of `android.*` and of `kotlin.math` platform quirks (use `kotlin.math`).

## 6. FILES
`core/math/{Vec3,Mat3,Quat,FrameMath,Angles}.kt`, `core/capture/{CaptureTuning,AngularVelocityEstimator,BlurBudget,SteadyDetector}.kt`, a test file per source, `app/sensors/{OrientationProvider,SensorOrientationProvider,SimulatedOrientationProvider}.kt` (+ modify `OrientationSource.kt` → removed/renamed, `AppContainer.kt`, viewer files that referenced it).

## 7. ACCEPTANCE
1. `./gradlew :core:test` passes; the CONTRACT `frames` fixture tests exist and assert: θ=90 `rDeviceFromCamera`; upright-north phone → camera forward in W = (0,1,0) and in V = (0,0,1); yaw +90° → (1,0,0); `fromMat3(toMat3(q)) ≈ q` for 500 random quaternions; `toMat3` equals the CONTRACT `frames` formula.
2. `./gradlew :app:assembleDebug :app:lintDebug` pass; the viewer's gyro mode still works exactly as in step 4 (regression check by the human).
3. SteadyDetector tests cover every rule in requirement 5 (list them in the REPORT with test names).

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
