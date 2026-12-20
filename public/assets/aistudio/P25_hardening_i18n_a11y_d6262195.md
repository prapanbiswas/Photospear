# PROMPT 25 / 27 — Hardening: thermal & charging rules, diagnostics, Bangla (বাংলা) localisation, accessibility, large screens
> Part E · Pro features and release · Prerequisite: prompts 1–24 working · Output: ~20 files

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
The full product works: guided capture (with optional HDR), background native stitching, export, viewer. Settings include `stitch_only_charging`, but nothing enforces it. Thermal throttling is only used to reduce thread count at job start. Strings exist only in English. There is no diagnostics export.

## 2. YOUR TASK (this prompt only)
Make the product dependable and shippable to real users: enforce **charging and thermal rules** for stitching, add **Share diagnostics**, localise to **Bangla** (and keep English default), complete an **accessibility** pass, handle **large screens/foldables**, and tighten **data handling** (backup rules, StrictMode in debug). No new headline features.

## 3. CONTRACTS (copy exactly)
### CONTRACT `nav_settings` — navigation routes, deep link, settings keys, UI rules

**Routes (`Routes.kt`, Navigation Compose, string routes):** `home`, `gallery`, `viewer/{sessionId}`, `capture`, `queue`, `settings`, `settings/licenses`, `onboarding`, and `settings/camera` (camera diagnostics; **created by step 10 — earlier steps must not create it**). Start destination: `onboarding` on first run (flag `onboarding_done`), else `home`. Deep link: `spherecam://viewer/{sessionId}` (declared in the manifest on `MainActivity` and in the `viewer` composable's `deepLinks`). Capture and viewer hide the system bars (immersive) and restore them on exit. Predictive back must work everywhere (`enableEdgeToEdge()` in `MainActivity`; targetSdk 36 enforces edge-to-edge).

**Settings (`SettingsRepository`, Jetpack DataStore Preferences; defaults in parentheses):**
`default_preset` (`HIGH`), `jpeg_quality` (`-1` = use the preset default), `keep_raw_frames` (`true`), `awb_lock` (`true`), `hdr_enabled` (`false`), `location_tagging` (`false`; strictly optional, never requested unless the user turns it on), `haptics` (`true`), `shutter_sound` (`false`), `grid_density` (`NORMAL` | `DENSE`), `stitch_only_charging` (`false`), `viewer_gyro_default` (`false`), `onboarding_done` (`false`), `last_seen_version` (`""`).

**UI rules:** dark-first Material 3 theme (also a light theme); every screen handles loading / empty / error states; all user-visible strings in `res/values/strings.xml` (no hard-coded literals in composables) so that a Bangla `values-bn` can be added in step 25; touch targets ≥ 48 dp; contentDescription on every icon button; no network access anywhere (the app declares NO `INTERNET` permission).

**Capture UI vocabulary (used by steps 8–12):** *reticle* = fixed crosshair at screen centre; *target* = a planned node projected on screen; *current target* = the next uncaptured node; *ring* = a latitude row of nodes (ring 0 = horizon, +1/+2 = up, −1/−2 = down, zenith/nadir = single-node rings); states: `IDLE → READY → HOLDING → CAPTURING → COOLDOWN → (next target | FINISHED)`.

### CONTRACT `service_ipc` — background stitching service, queue, notifications (binding)

**Service.** `app.spherecam.stitcher.StitchService`, declared in the `:stitcher` module manifest with `android:process=":stitcher"`, `android:exported="false"`, `android:foregroundServiceType="dataSync|mediaProcessing"`. Manifest permissions (in `:app`): `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_MEDIA_PROCESSING`, `POST_NOTIFICATIONS`, `WAKE_LOCK`.
- Start with `ServiceCompat.startForeground(service, NOTIF_PROGRESS_ID, notification, type)` where `type = FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` on API ≥ 35, `FOREGROUND_SERVICE_TYPE_DATA_SYNC` on API 29–34, `0` below 29. Call it within 5 s of `onStartCommand`.
- Catch `ForegroundServiceStartNotAllowedException` (API 31+): persist state, post the "Tap to resume stitching" notification, `stopSelf()`.
- **API 35 timeout (verified):** `dataSync` and `mediaProcessing` FGS get 6 h per 24 h. Override `onTimeout(startId: Int, fgsType: Int)` (and the 1-arg variant): checkpoint, mark the running job `QUEUED` (resumable), post "Stitching paused — tap to resume", and call `stopSelf()` within ~2 s. Opening the app resets the budget.
- Hold a `PARTIAL_WAKE_LOCK` (tag `spherecam:stitch`, timeout 60 min, re-acquired per job) only while a job is RUNNING. `START_REDELIVER_INTENT`.

**Intent actions (explicit intents to the service; `app.spherecam.action.*`):**
`ENQUEUE` (extras: `extra.JOB_ID`, `extra.SESSION_ID`, `extra.PRESET`, `extra.JPEG_QUALITY`, `extra.CANVAS_WIDTH`), `CANCEL` (extra `extra.JOB_ID`, optional = current job), `RETRY` (`extra.JOB_ID`), `RESUME_QUEUE` (no extras), `REMOVE` (`extra.JOB_ID`, only non-running jobs).

**Messenger (bound clients, in the main process).** `onBind` returns `Messenger.binder`. `what` codes: `MSG_REGISTER_CLIENT=1` (replyTo = client), `MSG_UNREGISTER_CLIENT=2`, `MSG_PROGRESS=3` (Bundle: `jobId:String`, `stageId:Int`, `tenthsOfPercent:Int`, `current:Int`, `total:Int`), `MSG_JOB_STATE=4` (Bundle: `jobId`, `state`, `errorCode:Int`, `errorMessage:String?`, `mediaUri:String?`), `MSG_QUEUE_SNAPSHOT=5` (Bundle: `json:String` = full queue.json), `MSG_REQUEST_SNAPSHOT=6` (client → service). On register the service immediately sends a snapshot. Clients re-register after `onServiceDisconnected` (process death) and re-bind with `BIND_AUTO_CREATE`.

**Queue file `queue/queue.json` (written ONLY by the `:stitcher` process, atomic):**
```json
{ "schemaVersion": 1, "jobs": [ {
  "jobId": "j_20261122T101700Z_x9", "sessionId": "20261122T101530Z_ab12cd",
  "preset": "ULTRA", "canvasWidth": 8192, "jpegQuality": 98,
  "state": "QUEUED", "attempt": 0, "degradeLevel": 0,
  "enqueuedAtEpochMs": 1795000100000, "startedAtEpochMs": null, "finishedAtEpochMs": null,
  "lastStageId": null, "tenthsOfPercent": 0,
  "errorCode": null, "errorMessage": null } ] }
```
`state` ∈ `QUEUED | RUNNING | DONE | FAILED | CANCELLED`. FIFO by `enqueuedAtEpochMs`; exactly one RUNNING job. On service start, any job found `RUNNING` was interrupted (process killed): set it back to `QUEUED`, `attempt+1`, and if `attempt ≥ 2` raise `degradeLevel` by 1 (max 3) before re-running. Keep at most the last 30 finished jobs.

**Notifications.** Channels: `stitch_progress` (IMPORTANCE_LOW, no sound/vibration), `stitch_done` (IMPORTANCE_DEFAULT), `stitch_error` (IMPORTANCE_DEFAULT). Ids: `NOTIF_PROGRESS_ID = 1001` (foreground, ongoing, `setOnlyAlertOnce(true)`, `setProgress(1000, tenths, false)`, text = stage label + `current/total`, action "Cancel" → `CANCEL` intent, content intent opens the Queue screen); completion `2000 + (jobId.hashCode() and 0xFFF)` with content intent deep link `spherecam://viewer/<sessionId>`; failure on `stitch_error` with "Retry" action. Throttle progress notification updates to ≤ 2/s and only when the visible text or percent changed.

**Death handling (main process):** `StitchClient` also holds an `IBinder.DeathRecipient`; on death, refresh the snapshot from `queue.json` and show "Stitching was interrupted — resuming" (the service restarts via `START_REDELIVER_INTENT`/`RESUME_QUEUE` when the app is visible).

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
1. **Charging rule:** when `stitch_only_charging` is ON and the device is not charging (`BatteryManager.isCharging`/sticky `ACTION_BATTERY_CHANGED`), the service leaves new jobs `QUEUED`, shows a low-importance notification "Waiting for charger" (no FGS needed while idle) and the Queue card says so with a "Start now anyway" button. Waiting jobs resume (a) when the charger connects while the app is visible (dynamic `ACTION_POWER_CONNECTED` receiver in the main process → `RESUME_QUEUE`), or (b) by the button. Do NOT register a manifest receiver that starts a foreground service from the background (blocked on modern Android) — document this limitation in the REPORT. Pure decision function in `:core` (`StitchGate.evaluate(settings, charging, thermalStatus, batteryPercent)`) + tests.
2. **Thermal rule:** `PowerManager.addThermalStatusListener` (API 29+) inside `:stitcher`: at `THERMAL_STATUS_SEVERE` or above, checkpoint by cancelling the native run cleanly, return the job to `QUEUED` (not counted as a failure/attempt), post "Cooling down — stitching will resume", and resume automatically when status ≤ `THERMAL_STATUS_LIGHT` for 30 s (timer in the service). Below API 29 skip. Battery < 10 % and not charging → same pause. JVM tests of the state logic with injected statuses.
3. **Share diagnostics:** Settings → About → "Share diagnostics": builds a ZIP in `cache/share/` (`FileProvider`, already configured) containing `logs/stitcher.log*`, the last 3 `stitch_report.json`, and `session.json` files of the last 3 sessions **sanitised** by a pure `:core` function (remove `capture.gps`, `output.mediaUri`, any absolute path), plus `device.txt` (model, Android/SDK, ABI, RAM, page size, app version, thermal status, free space). Sharing is user-initiated through `ACTION_SEND` (no network permission). Show the user exactly what is included in a dialog before sharing. Tests for the sanitiser (GPS removed, unknown fields kept).
4. **Localisation:** `res/values-bn/strings.xml` with EVERY string (and plurals; Bangla plural rule is the same one/other shape — use the correct `quantity` set for `bn`), `res/xml/locales_config.xml` (`en`, `bn`) referenced by `android:localeConfig` in the manifest so Android 13+ shows a per-app language entry; an in-app "Language" row (Settings → About) opening the system per-app language screen on API 33+ (`Settings.ACTION_APP_LOCALE_SETTINGS`), hidden below. Rules: no string concatenation of translatable parts (use format args), numbers/dates via locale formatters, no text baked into drawables, layouts must survive 40 % longer strings. **Do not machine-translate silently:** produce the translation yourself, then list in the REPORT the 15 strings you are least sure about so a native speaker can review them; keep technical terms (HDR, JPEG, 360°) as is. Add a lint/test script `scripts/check_strings.py` that fails if a string key exists in `values/` but not in `values-bn/` (and vice versa) or if format specifiers differ between locales.
5. **Accessibility pass (checklist, fix what fails):** every interactive element ≥ 48 dp with a content description or visible label; contrast ≥ 4.5:1 for text (verify the theme tokens numerically with a small script or unit test); no colour-only meaning (status chips, capture hints); font scale 200 % on Home/Gallery/Settings/Queue/Capture HUD without clipped or overlapping content (use `Modifier.testTag` + a screenshot-free layout test where possible, otherwise list manual steps); TalkBack order and state descriptions for the Gallery selection mode, the viewer controls (gyro toggle announces on/off) and capture Undo/Done; reduce-motion respected (animations skipped when `ANIMATOR_DURATION_SCALE = 0`); capture announces target progress via a polite live region ("Photo 12 of 28 taken").
6. **Large screens / foldables:** Android 16 ignores portrait locks on screens ≥ 600 dp, so: Home/Gallery/Queue/Settings use adaptive layouts (`GridCells.Adaptive`, max content width 840 dp, two-pane Queue/Settings list-detail when ≥ 840 dp with `WindowSizeClass` computed from `LocalConfiguration`, no new library); capture on such devices keeps the step-9 "Rotate to portrait" guard but ALSO supports the real device orientation properly: document precisely what works on tablets (natural-landscape tablets are NOT supported for capture in v1 → show "Capture needs a phone-shaped device" when the device's natural orientation is landscape; detect with the display's `rotation` vs window aspect and the sensor-vs-natural orientation rule) while the viewer and gallery work everywhere. State in the REPORT which devices you could not test.
7. **Data handling:** update `data_extraction_rules.xml` and `backup_rules.xml` to exclude `sessions/`, `queue/`, `logs/`; confirm `android:allowBackup` decision and explain it; debug-only `StrictMode` (thread + VM policy, `penaltyLog`) enabled in `SphereCamApp`; fix any violation it reveals on the main thread; verify no `INTERNET`, no analytics, no advertising ID usage (`grep` script `scripts/check_manifest.sh` that fails on forbidden permissions: INTERNET, ACCESS_NETWORK_STATE is allowed but unused, READ/WRITE_EXTERNAL_STORAGE, ACCESS_BACKGROUND_LOCATION, RECORD_AUDIO).
8. **Startup & memory hygiene:** cold start < 1.5 s on a mid-range phone (measure with `adb shell am start -W`, put numbers in the REPORT); no work in `Application.onCreate` beyond creating `AppContainer` lazily; verify the `:stitcher` process does not initialise UI state; Gallery list memory flat while scrolling 200 demo items.

## 5. PITFALLS
- Pausing must never lose progress: always checkpoint through the native cancel path, never `kill`.
- A FGS cannot be started from a background receiver on API 31+; only start it from visible-app paths.
- Translations that change placeholder order need positional format args (`%1$s`).
- Per-app locale API differs between API 33+ and older; below 33 the app simply follows the system locale.
- Do not add libraries (no AppCompat just for locales unless unavoidable — say so first).

## 6. FILES
`core/stitch/StitchGate.kt`, `core/diagnostics/DiagnosticsSanitizer.kt` + tests, `stitcher/{StitchService,JobRunner,ThermalMonitor}.kt` (modify), `app/diagnostics/DiagnosticsExporter.kt`, `app/ui/settings/*` (rows, language), `app/ui/queue/*` (waiting state), all screens (a11y/adaptive), `res/values-bn/strings.xml`, `res/xml/{locales_config,data_extraction_rules,backup_rules}.xml`, `AndroidManifest.xml`, `scripts/{check_strings.py,check_manifest.sh}`, `SphereCamApp.kt`.

## 7. ACCEPTANCE
1. `./gradlew :core:test :app:assembleDebug :app:lintDebug` pass; `python3 scripts/check_strings.py` and `scripts/check_manifest.sh` pass.
2. Unplugged with "stitch only while charging": a queued job waits, plugging in while the app is open starts it; "Start now anyway" works.
3. Heating test (or a debug override of the thermal status): the job pauses at SEVERE, resumes after cooling, and the final JPEG is identical in size to an uninterrupted run.
4. Switch the app to Bangla: every screen, notification and dialog is translated, no clipped text at 200 % font scale; English still default on other locales.
5. "Share diagnostics" produces a ZIP without GPS or absolute paths.
6. TalkBack walk-through of Home → Capture → Gallery → Viewer works with sensible announcements.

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
