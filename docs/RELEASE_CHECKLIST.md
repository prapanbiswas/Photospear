# SphereCam Release Checklist

Follow this checklist top to bottom for every Google Play release.

## 1. Version Bump
- [ ] Update `APP_VERSION` in `gradle.properties` (format: `MAJOR.MINOR.PATCH`, with `MINOR` and `PATCH` in `0..99`).
- [ ] Confirm derived `versionCode = major * 10000 + minor * 100 + patch` strictly exceeds the highest `versionCode` uploaded to Play Console (e.g., `0.1.0` → `100`, `0.2.0` → `200`, `1.0.0` → `10000`).
- [ ] Confirm `Settings → About` and `stitch_report.json` (`"software"`) will reflect the new version.

## 2. Signing Setup (No Secrets in Git)
- [ ] Generate an upload keystore **outside** the repository (store safely + keep an encrypted offline backup):
  ```bash
  keytool -genkeypair -v \
    -keystore ~/spherecam-upload-key.jks \
    -storetype PKCS12 \
    -keyalg RSA -keysize 4096 -validity 10000 \
    -alias upload
  ```
- [ ] Enable **Play App Signing** in Google Play Console and upload the upload key certificate.
- [ ] Provide signing credentials without committing them:
  - **AI Studio / CI environment variables** (used directly by `app/build.gradle.kts` — do not modify the existing `signingConfigs` block):
    - `KEYSTORE_PATH=/absolute/path/to/spherecam-upload-key.jks`
    - `STORE_PASSWORD=<secret>`
    - `KEY_PASSWORD=<secret>`
    - Alias is fixed to `upload`.
  - **Local reference template**: see `keystore.properties.example` (copy to git-ignored `keystore.properties` if wiring external Gradle tools). Never commit `*.jks`, `*.keystore`, or `keystore.properties`, and never echo passwords in shell logs.
- [ ] Verify the built AAB/APK signature with `apksigner` / `jarsigner` (external tools):
  ```bash
  jarsigner -verify -verbose -certs app/build/outputs/bundle/release/app-release.aab | head -n 40
  apksigner verify --print-certs /tmp/spherecam-universal.apk
  ```

## 3. Native Dependencies & Automated Checks
- [ ] Fetch C++ third-party sources and build static Android OpenCV 4.14.0 + libjpeg-turbo 3.2.0 (for `arm64-v8a` release):
  ```bash
  bash scripts/fetch_third_party.sh
  ABIS="arm64-v8a" bash scripts/build_opencv_android.sh
  ```
- [ ] Run host C++ tests & symbol checks (optional PC verification):
  ```bash
  bash scripts/host_build.sh
  bash scripts/check_symbols.sh
  ```
- [ ] Run the full release pipeline script:
  ```bash
  bash scripts/release_build.sh
  ```
  Verify every step passes:
  - [ ] `scripts/check_manifest.sh` (no forbidden permissions)
  - [ ] `scripts/check_strings.py` (en/bn key & format parity)
  - [ ] No `TODO`/`FIXME` in `app/src/main`, `core/src/main`, `stitcher/src/main`, `cpp/src`, `cpp/include`
  - [ ] `BuildConfig.DEBUG` gates verified
  - [ ] `python3 scripts/license_audit.py --run-gradle` exits `0`
  - [ ] `:app:lintRelease` passes with zero errors
  - [ ] `:app:bundleRelease` produces `app/build/outputs/bundle/release/app-release.aab`
  - [ ] `:app:archiveReleaseMappings` copies `mapping.txt` and `usage.txt` into `app/build/outputs/release-mappings/<versionName>-<versionCode>/`
- [ ] Review `app/build/outputs/mapping/release/usage.txt` to confirm `NativeStitcher`, `NativeProgressListener`, `StitchService`, and `StitchClient$ClientIncomingHandler` were **not** stripped by R8.
- [ ] Archive `mapping.txt` and native debug symbols (bundled via `ndk.debugSymbolLevel = "SYMBOL_TABLE"`; justify: keeps APK `.so` stripped while enabling Play Console native crash symbolication).

## 4. 16 KB Page-Size Proof
- [ ] Extract a universal APK from the release AAB using `bundletool`:
  ```bash
  bundletool build-apks \
    --bundle=app/build/outputs/bundle/release/app-release.aab \
    --output=/tmp/spherecam-release.apks \
    --mode=universal
  unzip -p /tmp/spherecam-release.apks universal.apk > /tmp/spherecam-universal.apk
  ```
- [ ] Run 16 KB alignment verification on both archives:
  ```bash
  bash scripts/verify_16kb.sh \
    app/build/outputs/bundle/release/app-release.aab \
    /tmp/spherecam-universal.apk
  ```
- [ ] Confirm output shows `PASS` for `zipalign -P 16`, `libspherecam_stitcher.so`, `libc++_shared.so`, and any `libopencv_*.so` (or static-link note if OpenCV is linked statically).
- [ ] **Fallback decision tree if any `.so` fails alignment:**
  1. `libc++_shared.so` fails → confirm NDK `28.2.13676358` and `pickFirsts += "**/libc++_shared.so"` in `app/build.gradle.kts`.
  2. OpenCV Maven AAR fails → keep static source build (`scripts/build_opencv_android.sh`) or test OpenCV `5.0.0.1` (do **not** use `5.0.0`).
  3. `libspherecam_stitcher.so` fails → confirm `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` and NDK ≥ r28.
- [ ] **Android 15+ 16 KB runtime check:**
  - Start an Android 15/16 emulator with a 16 KB system image OR enable Developer Options → *Boot with 16 KB page size* on a supported device.
  - Install `/tmp/spherecam-universal.apk` via `adb install -r /tmp/spherecam-universal.apk`.
  - Confirm `adb shell getconf PAGE_SIZE` prints `16384`.
  - Run a stitch and confirm `libspherecam_stitcher.so` loads cleanly with no `dlopen` alignment error, and the once-per-process `Native self-test OK:` line appears in `files/logs/stitcher.log` (via **Settings → Share diagnostics**).

## 5. License Audit & Legal Review
- [ ] Confirm `docs/LICENSE_MANIFEST.md` matches `gradle/libs.versions.toml` and `app/src/main/assets/licenses/index.json`.
- [ ] Run `./gradlew --max-workers=2 :app:testDebugUnitTest --tests app.spherecam.data.BundledLicenseIndexTest` and verify PASS.
- [ ] Inspect all `UNVERIFIED (offline)` items in `scripts/license_audit.py` output and `docs/LICENSE_MANIFEST.md`.
- [ ] Confirm **Settings → Open Source Licenses** opens cleanly and renders text for OpenCV, libjpeg-turbo (all three license terms), nlohmann/json, Kotlin, and AndroidX.

## 6. Release-Device Manual Test Matrix (Minified R8 Build)
Install the signed release universal APK on a real `arm64-v8a` phone (and optionally a 16 KB device/emulator):

| Area | Steps | Expected Result | Pass? |
|---|---|---|---|
| Cold start & onboarding | Fresh install → launch → swipe 4 onboarding pages → Get started | Smooth launch, no crash, lands on Home empty state. | [ ] |
| Capture (Camera2) | Tap Start capture → grant CAMERA → capture a full sphere (normal grid) | Auto-shutter fires on dots, counter advances, session saves cleanly as `RAW`. | [ ] |
| Optional location | Capture with location off (default); then enable in Settings, grant, capture once | Off works with zero location prompt; On writes GPS only into local exported JPEG EXIF. | [ ] |
| Stitch — Standard | Queue sphere with Standard preset → lock screen / switch apps | Visible FGS notification updates; `:stitcher` finishes; `pano.jpg` has valid GPano XMP; `stitch_report.json` has `"software": "SphereCam <ver>"`. | [ ] |
| Stitch — Balanced | Re-stitch or stitch Balanced preset | Finishes cleanly; dimensions match preset. | [ ] |
| Stitch — High | Stitch High (8K) preset | Completes or degrades cleanly under low RAM without OOM crash. | [ ] |
| Stitch — Studio | Stitch Studio preset (on ≥ 3 GB free RAM phone) | RAM warning shown when low; stitches or degrades cleanly without killing main process. | [ ] |
| Gate & timeout resilience | Enable "Stitch only while charging" on battery; verify waiting state; tap "Start now anyway" | Waiting card shown in Queue; override starts stitch immediately. | [ ] |
| 360° Viewer | Open stitched sphere → drag, pinch zoom, switch Normal / Little Planet / Fisheye, toggle Gyro, open InfoSheet | Smooth GLES 3.0 rendering, accurate GPano/preset/time/RSS info, Recentre resets orientation. | [ ] |
| Export & Share | Viewer → Save to Photos; Viewer → Share | JPEG saved in MediaStore with GPano XMP intact; share sheet attaches file cleanly. | [ ] |
| Diagnostics ZIP | Settings → Share diagnostics → review preview → Create & share | Preview lists stripped files; ZIP opens with no GPS coordinates, URIs, or absolute paths. | [ ] |
| Language switch | Settings → Language → switch English ↔ বাংলা (API 33+) | All screens, dialogs, notifications, and plurals switch cleanly with zero raw keys or truncation. | [ ] |
| R8 smoke check | Inspect `stitcher.log` in exported diagnostics | Contains `Native self-test OK:` from the first release stitch (proves JNI/R8 kept `NativeStitcher`). | [ ] |

*(If a crash occurs only in release and not in debug, inspect the deobfuscated stack trace with `mapping.txt`, identify the stripped class/member, add a scoped commented keep rule to `app/proguard-rules.pro` or `stitcher/consumer-rules.pro`, and re-run.)*

## 7. Google Play Rollout
- [ ] Complete all Play Console declarations from `docs/PLAY_CONSOLE_TEXTS.md` (target API 36, FGS `dataSync` & `mediaProcessing` + demo video, Data safety, permissions, content rating, 16 KB compatibility, privacy policy URL).
- [ ] Host `docs/PRIVACY_POLICY.md` at a public HTTPS URL and enter it in Play Console.
- [ ] Upload `app-release.aab` to **Internal testing** → install via Play Store → run smoke test (capture, stitch, viewer, export).
- [ ] Promote to **Closed testing** (verify requirements for your developer account, collect crash/ANR reports from Android Vitals).
- [ ] Monitor Android Vitals (native crash symbolication, 0 ANRs in FGS start/timeout) before promoting to **Production** via staged rollout (e.g., 10% → 25% → 50% → 100%).
