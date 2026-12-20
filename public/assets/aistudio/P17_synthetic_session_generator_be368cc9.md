# PROMPT 17 / 27 — Synthetic sphere generator with ground truth (the test bench for the whole engine)
> Part D · Native stitching engine · Prerequisite: prompt 16 · Output: ~10 files · Python 3 tool + C++ evaluation helpers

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
The native core utilities exist (session reader, planner, checkpoints, image I/O). There are no real test images for the stitcher, and you cannot run the app on a phone for every algorithm tweak. Correct stitching must be provable on a PC.

## 2. YOUR TASK (this prompt only)
Write `tools/synth_session/` — a Python 3 generator that renders a **known equirectangular world**, "photographs" it with the exact planned grid and a pinhole camera, and writes a complete `sessions/<id>/` folder (CONTRACT `session_json`, frames as JPEG, quaternions with controllable noise) **plus ground truth**. Then add C++ evaluation helpers so later steps can measure alignment error in degrees and seam quality automatically.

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

```python
"""Reference grid planner (tested). Port this algorithm 1:1 to Kotlin (core/grid/GridPlanner.kt).
Yaw is degrees clockwise from the capture start heading (+Y of the IMU world), pitch + is up. world: x east, y north, z up.
"""
import math, random
D=math.radians
def basis(yaw_deg, pitch_deg):
    y,p=D(yaw_deg),D(pitch_deg)
    f=(math.sin(y)*math.cos(p), math.cos(y)*math.cos(p), math.sin(p))
    r=(math.cos(y), -math.sin(y), 0.0)
    u=(r[1]*f[2]-r[2]*f[1], r[2]*f[0]-r[0]*f[2], r[0]*f[1]-r[1]*f[0])
    return r,u,f
def dot(a,b): return a[0]*b[0]+a[1]*b[1]+a[2]*b[2]
def inside(ray,B,th,tv):
    r,u,f=B; z=dot(ray,f)
    return z>1e-9 and abs(dot(ray,r)/z)<=th and abs(dot(ray,u)/z)<=tv
def overlap(A,B,h,v,gx=24,gy=18):
    th,tv=math.tan(D(h)/2),math.tan(D(v)/2); n=0
    for i in range(gx):
        a=-1+2*(i+0.5)/gx
        for j in range(gy):
            b=-1+2*(j+0.5)/gy
            ray=tuple(A[2][k]+a*th*A[0][k]+b*tv*A[1][k] for k in range(3))
            n+= inside(ray,B,th,tv)
    return n/(gx*gy)
def sym_overlap(A,B,h,v): return 0.5*(overlap(A,B,h,v)+overlap(B,A,h,v))
def plan(h,v,o=0.30):
    step_v=v*(1-o); p_last=90-v*(1-o)
    n_up=max(1,math.ceil(p_last/step_v-1e-9))
    ups=[p_last*k/n_up for k in range(1,n_up+1)]
    pitches=[-p for p in reversed(ups)]+[0.0]+ups
    nodes=[]
    h_idx=pitches.index(0.0)
    for ri,p in enumerate(pitches):
        N=3
        while True:
            step=360.0/N; ok=True
            B0=basis(0,p); B1=basis(step,p)
            if sym_overlap(B0,B1,h,v) < o: N+=1; continue
            break
        off=(360.0/N/2.0) if ((ri-h_idx)%2!=0) else 0.0   # horizon ring keeps a node at yaw 0; odd rings are staggered by half a step
        for k in range(N): nodes.append((p, (k*360.0/N+off)%360.0, ri))
    nodes+= [(90.0,0.0,len(pitches)),(-90.0,0.0,-1)]
    return pitches,nodes
def coverage(nodes,h,v,samples=6000,seed=1):
    random.seed(seed); th,tv=math.tan(D(h)/2),math.tan(D(v)/2)
    Bs=[basis(y,p) for p,y,_ in nodes]; miss=0; single=0
    for _ in range(samples):
        z=random.uniform(-1,1); t=random.uniform(0,2*math.pi); s=math.sqrt(1-z*z)
        ray=(s*math.cos(t),s*math.sin(t),z)
        c=sum(inside(ray,B,th,tv) for B in Bs)
        miss+= c==0; single+= c==1
    return miss/samples, single/samples
if __name__=="__main__":
    for (h,v) in [(51.5,66),(60,75),(45,60),(40,53),(75,100)]:
        for o in (0.25,0.30,0.35):
            pitches,nodes=plan(h,v,o)
            cm,cs=coverage(nodes,h,v)
            per={}
            for p,y,ri in nodes: per[p]=per.get(p,0)+1
            print(f"h={h} v={v} o={o}: nodes={len(nodes)} rings={[ (round(p,1),n) for p,n in sorted(per.items())]} uncovered={cm:.4f} single={cs:.3f}")
```

## 4. REQUIREMENTS
1. **Environment:** Python 3.10+, `numpy` and `Pillow` only (plus `opencv-python` if available for speed; fall back to NumPy if not). `tools/synth_session/requirements.txt`, `README.md`, `synth.py` (CLI), `world.py`, `camera.py`, `session_writer.py`, `tests/test_synth.py` (pytest). Deterministic with `--seed`.
2. **`world.py`:** procedural equirectangular world (default 8192×4096, option `--world-width`): low-frequency colour gradients (sky/ground), a latitude/longitude graticule with labels every 30°, ~400 randomly placed coloured blobs/rectangles with fine texture (so features exist everywhere), a deliberately **featureless region** (blue sky patch around the zenith, radius 25°) and a **repetitive texture** patch (brick-like) to test matching robustness; no external images.
3. **`camera.py`:** render a frame for a pose: for each output pixel build the ray with the pinhole intrinsics (`fx, fy, cx, cy`, image 4000×3000 by default; `--frame-width` lets tests use 800×600), transform to world with `R_W_from_C = R_W_from_D · R_D_from_C(θ)` (CONTRACT `frames`, θ = sensorOrientation 90), sample the world bilinearly, then add optional per-frame **exposure scale** (`--exposure-jitter 0.3` = ±30 % gain) and a gentle vignette. Frames are stored in sensor layout (landscape), EXIF orientation 1.
4. **Poses:** use the reference planner (above, `plan(portraitH, portraitV, overlap)`) with the portrait FOV derived from the intrinsics, `startHeadingDeg` configurable; node → `R_W_from_D` for an upright phone looking at (heading, pitch) using the CONTRACT `frames` conventions (document the derivation in code comments). **Noise model:** `--imu-noise-deg 1.5` adds a random rotation (axis uniform, angle ~ N(0, σ)) plus a slow yaw drift `--drift-deg 3`; the ground truth keeps the exact poses.
5. **`session_writer.py`:** writes `session.json` exactly per CONTRACT (`neighbors` computed with the Python port of the step-7 overlap function, ≤ 8 each, symmetric), `frames/fNNN.jpg` (quality 95), `camera` block, `imu` block (`GAME`, `gyroTrustworthy=true`), `capture` block with portrait FOVs and heading, and `ground_truth.json`: true quaternions, the true focal length, the world-image path and parameters, per-frame exposure gains.
6. **Scenarios (`--scenario`):** `clean` (no noise), `noisy` (default noise), `exposure` (jitter 0.3), `featureless-zenith`, `missing-frames` (drop 3 random frames, mark neighbours accordingly), `bad-focal` (intrinsics 8 % wrong), `drift` (large drift). A `make_all.sh` creating each scenario at 800×600 (fast, for CI) and one 4000×3000 `noisy` set (the "real size" fixture; not committed).
7. **C++ evaluation helpers (`cpp/include/spherecam/eval.hpp`, `src/eval.cpp`, `tests/test_eval.cpp`):** `loadGroundTruth(path)`, `alignmentErrorDeg(estimatedR, trueR)` after removing one global rotation (Kabsch/Procrustes over all frames), reporting mean/max per frame; `reprojectionErrorPx`; `seamEnergy(panoJpg, mask?)` (mean gradient magnitude across seam lines, used in step 20/21); `compareToWorld(panoJpg, groundTruth)` computing PSNR on a region of valid coverage after resizing the world to the pano size. Unit-test each on synthetic inputs with known answers (e.g., a pure global rotation ⇒ error 0; one frame off by 2° ⇒ max 2.0°).
8. **Fast pytest tests:** world is deterministic per seed; rendering the central pixel of a frame reproduces the world colour at the commanded direction (within 1 level); neighbours symmetric; JSON validates against the CONTRACT (all required keys); ground-truth quaternions are unit and `R_W_from_C` columns are orthonormal; frame orientation tag is 1.

## 5. PITFALLS
- The camera model must use exactly the CONTRACT `frames` rotation chain, or later steps will chase phantom errors. Include a self-check script that renders a frame, finds a known landmark pixel and asserts its direction in the world (±0.2°).
- Keep the 800×600 scenarios fast (< 30 s total on a laptop).
- Do not depend on OpenCV stitching or the C++ engine; this tool must stay independent so it can judge the engine.
- No real photographs, no network.

## 6. FILES
`tools/synth_session/{README.md,requirements.txt,synth.py,world.py,camera.py,session_writer.py,make_all.sh,tests/test_synth.py}`, `cpp/include/spherecam/eval.hpp`, `cpp/src/eval.cpp`, `cpp/tests/test_eval.cpp`, `cpp/CMakeLists.txt` (modify).

## 7. ACCEPTANCE
1. `cd tools/synth_session && pip install -r requirements.txt && pytest` passes; `./make_all.sh` creates 7 small sessions.
2. `scripts/host_build.sh` passes including `test_eval`.
3. Open `ground_truth` world and one rendered frame: the frame visibly matches the world at the commanded direction (the human checks one image; the REPORT says which file to open).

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
