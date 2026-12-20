# PROMPT 04 / 27 — Viewer pro: gyro, projections, partial panoramas, share
> Part A · App shell, UI/UX and the 360° viewer · Prerequisite: prompt 03 works on a phone · Output: ~14 files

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
Step 3 delivered `ViewerMath` (`:core`), the GLSL full-screen-triangle renderer (`PanoRenderer`, `PanoGlView`), `ViewerController` (touch, inertia, reset), `TextureLoader`, `TestPanoramaGenerator`, and `ViewerScreen` on route `viewer/{sessionId}`. The viewer conventions (viewer world, yaw/pitch, `uView`) are fixed by step 3 — reuse them, never redefine them.

## 2. YOUR TASK (this prompt only)
Make the viewer feel like a product: **gyro look-around**, **three projections** (Normal, Little Planet, Fisheye), **partial-panorama support via GPano XMP**, **share**, and polished auto-hiding controls. Everything stays offline and native.

## 3. CONTRACTS (copy exactly)
**Gyro (matrix based — no Euler angles).** Sensor: `TYPE_GAME_ROTATION_VECTOR`, fallback `TYPE_ROTATION_VECTOR`; `R = R_W_from_D` from `SensorManager.getRotationMatrixFromVector` (device→IMU world, Z up). The virtual camera looks through the back of the phone: in device axes `forward = (0,0,−1)` and, per `Display.rotation`: `ROTATION_0: right=(1,0,0) up=(0,1,0)`; `ROTATION_90: right=(0,−1,0) up=(1,0,0)`; `ROTATION_180: right=(−1,0,0) up=(0,−1,0)`; `ROTATION_270: right=(0,1,0) up=(−1,0,0)`. Rotate each by `R`, then map IMU→viewer with `S(x,y,z) = (x, z, y)` (a reflection, because the viewer world is left-handed — keep it), then rotate about the viewer's +y by `yawOffsetDeg` (`x' = x·cos o + z·sin o`, `z' = −x·sin o + z·cos o`). The three resulting vectors are the columns of `uView` (`right, up, forward`). `gyroViewMatrix(R, displayRotation, yawOffsetDeg): FloatArray(9)` lives in `ViewerMath`. Fixtures: phone upright facing +Y_IMU (`R = [[1,0,0],[0,0,−1],[0,1,0]]`) ⇒ identity; turning right 90° about world Z (`Rz(−90°)·R`) ⇒ forward (1,0,0); tilting the top away by 30° ⇒ forward `(0, sin30, cos30)`. Recentre: `yawOffset = currentViewYaw − atan2(f.x, f.z)` of the gyro matrix with offset 0. While gyro is ON, horizontal drag changes `yawOffset`, vertical drag is ignored, pinch still zooms. Smooth with quaternion SLERP (≈ 0.35 per sample at `SENSOR_DELAY_GAME`), never by averaging Euler angles.

**Projections — one shader, `uProjection`.** With `pn = vec2(vNdc.x·uAspect, vNdc.y)` and `r = |pn|`, the camera-space ray is `r > 1e-6 ? vec3(sin θ·pn/r, cos θ) : vec3(0,0,1)` and then `d = uView·ray`; only `θ(r)` differs: `0 rectilinear: θ = atan(r·tan(fovY/2))`; `1 little planet (stereographic): θ = 2·atan(r·tan(fovY/4))`; `2 fisheye (equidistant): θ = r·fovY/2`. If `θ > π` show `uBackground`. Little Planet uses the camera pitch −90° (looking straight down; yaw rotates the planet; N at the top of the screen, E at the right), `fovY` 180°–300° (default 240°, shown to the user as "planet size"), pinch changes it. Fisheye: `fovY` 90°–200° (default 160°). Normal: 30°–110° (default 80°). Switching projection animates `fovY`/pitch over 300 ms. Keep the derivative-selection trick from step 3 for every projection.

**GPano partial panoramas.** `core/viewer/GpanoParser.kt` reads the JPEG APP1 segments (XMP header `http://ns.adobe.com/xap/1.0/\0`; scan all APP1 segments up to SOS; EXIF may come first) and extracts, from namespace `http://ns.google.com/photos/1.0/panorama/` (attributes OR child elements): `ProjectionType`, `FullPanoWidthPixels/HeightPixels`, `CroppedAreaImageWidthPixels/HeightPixels`, `CroppedAreaLeftPixels/TopPixels`, `PoseHeadingDegrees`, `InitialViewHeadingDegrees`, `InitialViewPitchDegrees`. Pure Kotlin, tolerant (missing tags → null, truncated file → null, never throws). Renderer uniforms `uCropOrigin = (left/fullW, top/fullH)` and `uCropScale = (cropW/fullW, cropH/fullH)`; the texture is sampled at `((uv − origin)/scale)`; outside `[0,1]` show `uBackground`. A full 360×180 image behaves exactly as in step 3. No `ProjectionType`/not `equirectangular` ⇒ accept only if the aspect ratio is 2:1, else show "Unsupported image" (no crash). `InitialViewHeadingDegrees` is the start yaw.

**Share.** `Intent.ACTION_SEND`, `image/jpeg`, `FLAG_GRANT_READ_URI_PERMISSION`, chooser title from strings. Source = the session's `mediaUri` if present, else `out/pano.jpg`/proxy via `FileProvider` (authority `${applicationId}.fileprovider`; `res/xml/file_paths.xml` limited to `files/sessions/` and `cache/share/`). Never copy large files on the main thread.

## 4. REQUIREMENTS
1. `:core`: `ViewerMath.gyroViewMatrix`, `Quat.kt` (minimal now: `normalize`, `slerp`, `toMatrix`, `fromMatrix`; step 6 extends it), `GpanoParser.kt`, with JUnit tests: the three gyro fixtures above, all four display rotations keep the horizon level, SLERP stays unit length and hits t=0/t=1 exactly; GPano tests with hand-built JPEG byte arrays (attribute style, element style, missing tags, truncated data, EXIF APP1 before XMP APP1, two APP1s).
2. `sensors/OrientationSource.kt` (shared with step 6): `Flow<OrientationSample(timestampNs: Long, qw, qx, qy, qz, accuracy: Int)>` from the best rotation-vector sensor, registered only while collected, `SENSOR_DELAY_GAME`; exposes `sensorKind: GAME | MAGNETIC | NONE`. Quaternion = `getQuaternionFromVector` (w,x,y,z); a unit test (in `:core`, formula fixture) proves `Quat.toMatrix` equals the CONTRACT `frames` matrix formula.
3. Shader/renderer: add `uProjection`, `uCropOrigin`, `uCropScale`; one program; no new textures; ≥ 55 fps on a mid-range phone.
4. `ViewerController`: `setProjection`, `setGyroEnabled`, `recenter`; sensors unregistered on `ON_PAUSE` and when the composable leaves.
5. UI overlay (auto-hide after 3 s idle, tap toggles): top bar (back, title, share), bottom pill with three projection buttons, gyro toggle (disabled with tooltip text when `sensorKind == NONE`), recentre (visible when gyro on), info sheet (pixel size, preset, file size, capture date, GPano summary), reset view. First-run hint "Drag to look around · pinch to zoom" once (create `SettingsRepository` with DataStore and ONLY these keys from CONTRACT `nav_settings`: `viewer_gyro_default`, `last_seen_version`).
6. Battery: no continuous rendering when idle and gyro is off; stop sensors and rendering when paused.
7. Accessibility: 48 dp targets, content descriptions, the gyro toggle announces its state.

## 5. PITFALLS
- The IMU→viewer swap `(x,z,y)` is a reflection — a "fix" that makes the determinant +1 mirrors the world. Keep it and trust the fixtures.
- Unregister sensor listeners on pause; remove the `Choreographer` callback when idle.
- XMP lives in APP1 (UTF-8), the JPEG can have several APP1s; stop scanning at SOS (0xFFDA); lengths are big-endian and include the 2 length bytes.
- `FileProvider` requires the manifest `<provider>` entry; MediaStore Uris need no provider.
- Little planet: guard `r = 0` (no NaN at the centre).

## 6. FILES
`core/viewer/{ViewerMath(modify),GpanoParser}.kt`, `core/math/Quat.kt`, tests for each, `app/sensors/OrientationSource.kt`, `app/data/{SettingsRepository,ShareHelper}.kt`, `app/viewer/gl/{ShaderSources,PanoRenderer,PanoGlView}.kt` (modify), `app/viewer/ViewerController.kt` (modify), `app/ui/viewer/{ViewerScreen,ViewerViewModel,ViewerControls,InfoSheet}.kt`, `AndroidManifest.xml` (provider), `res/xml/file_paths.xml`, `strings.xml`.

## 7. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` pass.
2. Test panorama, gyro ON: turning right moves the view right 1:1, tilting up looks up, landscape stays level and 1:1; Recentre realigns without a jump; dragging horizontally adds a yaw offset.
3. Little Planet: a round planet with the horizon as a circle, N up, no centre artefact; Fisheye is round; switching animates; pinch in Little Planet changes planet size.
4. A hand-made partial GPano JPEG (the human supplies any 360 photo cropped to ~120° wide with correct tags) shows only that area, background elsewhere, and starts at `InitialViewHeadingDegrees`.
5. The share sheet delivers a readable JPEG. With gyro off and no touch, the GPU is idle (check with the GPU profiler or `dumpsys gfxinfo`).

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
