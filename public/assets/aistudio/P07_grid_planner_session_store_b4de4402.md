# PROMPT 07 / 27 — Spherical grid planner, overlap adjacency graph, session.json store
> Part B · Guided capture engine · Prerequisite: prompt 06 passes its tests · Output: ~20 files (pure Kotlin + tests, small app glue)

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
`:core` has vector/matrix/quaternion maths, `FrameMath`, steady detector, blur budget, `Presets`, settings models. `:app` has Home/Gallery on `DemoSessionLibrary`/`EmptySessionLibrary`, the viewer, settings, onboarding. Nothing writes sessions to disk yet.

## 2. YOUR TASK (this prompt only)
(a) Port the **tested reference grid planner** (Python below) to Kotlin; (b) implement the **geometric overlap adjacency graph** (replaces the "4-to-8 grid neighbours" idea — it handles uneven rings, 0°/360° wrap and the poles automatically); (c) a **coverage checker**; (d) the full `session.json` v1 models, JSON codec, atomic file writes with crash recovery, `FileSessionStore`; (e) switch the app's `SessionLibrary` to real files. All logic in `:core`, JVM-tested.

## 3. CONTRACTS (copy exactly)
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

**Planner inputs.** `GridPlanner.plan(portraitHFovDeg, portraitVFovDeg, overlapTarget = 0.30)`: FOVs of the phone held **upright in portrait** — `portraitH` = FOV along the device x-axis, `portraitV` = along the device y-axis. (Caller rule, used in step 10: stored-image width/height FOV swap when `sensorOrientation` is 90/270.) Yaw = degrees clockwise from the capture start heading (= +Y of the IMU world), pitch + = up. Accepted FOV range 20°–140°, else `IllegalArgumentException`. `GridDensity.NORMAL → 0.30`, `DENSE → 0.40`.

**Reference implementation (Python, tested: full-sphere coverage, connected graph; node counts below are the expected unit-test values). Port it 1:1 — same sampling grids (24×18 pixel-centre samples), same `ceil` epsilon, same ring search, same stagger rule:**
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

**Expected values (unit tests):**
| portraitH × portraitV, overlap | nodes | rings (pitch: count) |
|---|---|---|
| 51.5 × 66, 0.30 | 28 | −90:1, −43.8:8, 0:10, +43.8:8, +90:1 |
| 54 × 69, 0.30 | 28 | −90:1, −41.7:8, 0:10, +41.7:8, +90:1 |
| 60 × 75, 0.30 | 25 | −90:1, −37.5:7, 0:9, +37.5:7, +90:1 |
| 45 × 60, 0.30 | 52 | 7 rings (−90…+90): 1,8,11,12,11,8,1 |
| 51.5 × 66, 0.40 (dense) | 52 | 1,8,11,12,11,8,1 |
Horizon ring (51.5×66) yaws: 0, 36, 72, …; the ±43.8° rings are staggered by half a step (22.5, 67.5, …). Pair overlaps (symmetric, 24×18 samples): horizon neighbours (0,0)–(0,36) = 0.324; (0,0)–(43.8,22.5) = 0.199; (43.8,22.5)–(90,0) = 0.269; opposite (0,0)–(0,180) = 0.

## 4. REQUIREMENTS
1. **`core/grid/`:** `GridNode(id: Int, nodeId: String ("r<ring>c<index>"), ring: Int, index: Int, yawDeg, pitchDeg)`; `GridPlan(nodes, order: List<Int>, portraitHFovDeg, portraitVFovDeg, overlapTarget)`; `GridPlanner` (port; cap the per-ring search at 64, then throw); `order`: horizon ring first (ascending yaw from the node at yaw 0), then upper rings by ascending pitch, zenith, then lower rings by ascending |pitch|, nadir; inside each ring start at the node nearest the previous target's yaw and alternate direction (serpentine); deterministic.
2. **`Adjacency.kt`:** `CameraBasis(right, up, forward)` from a quaternion (`R_W_from_D`: `right = R·(1,0,0)`, `up = R·(0,1,0)`, `forward = R·(0,0,−1)`); `overlapFraction(a, b, hFov, vFov)` (24×18 pixel-centre samples of `a` tested inside `b`'s rectangular FOV: `z>0`, `|x/z| ≤ tan(h/2)`, `|y/z| ≤ tan(v/2)`); `symmetricOverlap = mean(a→b, b→a)`; `buildNeighbors(bases, hFov, vFov, minOverlap = 0.08, maxNeighbors = 8): List<List<Neighbor(id, overlap)>>` — quick-reject by forward-vector angle `> 1.1·max(h,v)`, keep the strongest 8 per node, then **symmetrise** (if a lists b, b lists a), sort by overlap desc, ensure the graph is **connected** (if not, add the strongest missing edges between components, flagged in the return value). Used with the ACTUAL captured quaternions.
3. **`CoverageChecker.kt`:** `check(bases, hFov, vFov, samples = 20000)` using a Fibonacci sphere; returns `uncoveredFraction`, `singleCoverageFraction`, and up to 8 `holes` (cluster centres of uncovered samples as yaw/pitch) for the "missing areas" UI. Tests: every planner output in the table has `uncoveredFraction == 0.0`; removing the zenith node makes `holes` contain a pitch ≥ 75° entry.
4. **Session models (`core/session/SessionModels.kt`)** exactly as CONTRACT `session_json` (`@Serializable`, all optional fields nullable with defaults; `SessionStatus` from step 2). **Class names are fixed (later steps use them):** `SessionFile` (root), `DeviceSection`, `CameraSection`, `ImuSection`, `CaptureSection`, `FrameRecord`, `QuatDto(w,x,y,z)`, `NeighborDto(id, overlap)`, `OutputSection`, `HeadingSection`; `FrameRecord.quat` is a `QuatDto`, with helpers `QuatDto.toQuat()` / `Quat.toDto()`; `SessionJson.kt` (`Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false; prettyPrint = false }`, `decode(bytes)`, `encode(session)`); `schemaVersion` mismatch (> 1) ⇒ typed error `UnsupportedSchema`. Tests: round trip; unknown field ignored; missing optional → null; a full 28-frame example round-trips and stays < 40 KB.
5. **`AtomicFile.kt` + `FileSessionStore`:** `writeAtomically(file, bytes)` = temp file in the same directory → `FileOutputStream.fd.sync()` → keep the previous version as `<name>.prev` (rename) → `Files.move(tmp, target, ATOMIC_MOVE)`; `readWithRecovery(file)`: use `target`; if missing/corrupt use a valid `tmp`, else `.prev`. `SessionStore` interface + `FileSessionStore(root: File)`: `create(initial: SessionFile)`, `read(id)`, `write(session)`, `list(): List<SessionSummary>` (skips unreadable sessions but logs them via an injected `(String)->Unit`), `delete(id)` (recursive), `sessionDir(id)`, `frameFile(id, frameId)`. `SessionIds.newId(nowEpochMs, rnd)` → `20261122T101530Z_ab12cd` (UTC, 6 lowercase base-36 chars). Tests use `kotlin.io.path.createTempDirectory`: crash simulation at each of the 3 steps of `writeAtomically` (inject a failure hook) always leaves a readable session; `list()` ignores a corrupt folder; 1000 ids are unique and sortable by time.
6. **`SessionFinalizer.finalizeCapture(session, portraitH, portraitV)`:** recomputes `neighbors` from the captured quaternions, sets `status = CAPTURED`; pure, tested (wrap neighbours present: horizon yaw 0 and yaw 324 are neighbours; poles connect to the ±43.8 rings).
7. **App glue:** `FileSessionLibrary(store: SessionStore, scope)` implementing `SessionLibrary` (step 2) — scans on `refresh()`, caches by `lastModified`, `delete()` removes folders on `Dispatchers.IO`; `AppContainer` builds `FileSessionStore(File(filesDir, "sessions"))` and uses `FileSessionLibrary` in ALL build types. The debug-only "Add demo sessions" now writes 8 real `session.json` files (various statuses, no frames) through the store (`DemoSessionWriter`, guarded by `BuildConfig.DEBUG`); delete `DemoSessionLibrary`/`EmptySessionLibrary`.

## 5. PITFALLS
- Do not "improve" the ring search or sampling; identical numbers to the table are the acceptance proof.
- `FileOutputStream.fd.sync()` before the rename; `Files.move` needs `StandardCopyOption.ATOMIC_MOVE` (API 26 is our minSdk — fine).
- Quaternion in `session.json` is `R_W_from_D` (not camera); adjacency uses the device axes — do not apply `sensorOrientation` here.
- JSON: Kotlin `Double` NaN/Infinity must never be serialised (validate before writing).
- Never touch the filesystem from `:core` tests outside a temp directory.

## 6. FILES
`core/grid/{GridNode,GridPlanner,Adjacency,CoverageChecker}.kt`, `core/session/{SessionModels,SessionJson,AtomicFile,SessionIds,SessionStore,FileSessionStore,SessionFinalizer}.kt`, matching tests, `app/data/{FileSessionLibrary,DemoSessionWriter}.kt`, `AppContainer.kt`, `ui/home/HomeScreen.kt` (demo button), delete the two demo/empty libraries.

## 7. ACCEPTANCE
1. `./gradlew :core:test` passes; the table of expected node counts and overlap values is asserted in tests (tolerance ±0.005 on overlaps).
2. `./gradlew :app:assembleDebug :app:lintDebug` pass; Home → "Add demo sessions" shows 8 cards that persist after killing the app; delete removes folders on disk (`adb shell run-as app.spherecam.debug ls files/sessions`).
3. Kill the process during a test write (instrumentation optional) — the session still opens.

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
