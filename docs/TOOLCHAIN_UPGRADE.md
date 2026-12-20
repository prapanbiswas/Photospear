# SphereCam Toolchain Upgrade Guide (Step 27 — Optional)

> **Status:** Research and rollback plan prepared. **No version bumps have been applied yet.**
> Per Step 27 rules, execute each step only **after** a tagged Step 26 release on a Git branch and **after explicit owner approval**.

## 1. Current Repository Baseline (Verified from Files)

Note that this workspace is **already ahead** of the older Step 27 template baseline on Gradle, AGP, and Kotlin (built-in Kotlin is already enabled), while Compose BOM and several AndroidX libraries are behind the latest stable `compileSdk 36` and `compileSdk 37` releases.

| Component | Current Repo Version | Target (Stay on API 36) | Target (Move to API 37) |
|---|---|---|---|
| JDK | `17` | `17` | `17` |
| Gradle wrapper (`gradle-wrapper.properties`) | `9.3.1` | `9.3.1` (already ≥ 9.3) | `9.6.0` (required by AGP 9.4.0) |
| Android Gradle Plugin (`libs.versions.toml`) | `9.1.1` (built-in Kotlin active) | `9.1.1` or `9.3.0` | `9.4.0` (supports API 37; requires Gradle 9.6.0) |
| Kotlin / Compose / Serialization plugins | `2.4.21` | `2.4.21` (keep aligned with AGP) | `2.4.21` (re-check against AGP 9.4 notes) |
| `compileSdk` | `36` | `36` (or `36.1` for `core-ktx 1.18`) | `37` (`android-37.0` platform present in container SDK) |
| `targetSdk` | `36` | `36` (meets Play ≥ 36 rule) | `36` first, then `37` only after large-screen/JNI audit |
| `minSdk` | `26` | **`26` (do not raise)** | **`26` (do not raise)** |
| NDK (`ndkVersion`) | `28.2.13676358` | `28.2.13676358` | `28.2.13676358` (default in AGP 9.3 / 9.4) |
| CMake | `3.22.1` | `3.22.1` | `3.22.1` |
| OpenCV (static Android source build) | `4.14.0` | `4.14.0` (keep; `5.0.0.1` fallback only) | `4.14.0` (re-verify 16 KB alignment & symbols) |
| libjpeg-turbo / nlohmann/json / doctest | `3.2.0` / `3.12.0` / `2.4.12` | unchanged | unchanged |
| Compose BOM | `2024.09.00` | `2025.12.00` (Compose 1.10 / M3 1.4) | `2026.12.00` (Compose 1.13; requires `compileSdk 37`) |
| `androidx.core:core-ktx` | `1.18.0` | `1.18.0` | `1.18.0` |
| `androidx.activity:activity-compose` | `1.10.1` | verify latest API-36 compatible | `1.13.1` |
| `androidx.lifecycle:*` | `2.8.7` | verify latest API-36 compatible | `2.11.1` |
| `androidx.navigation:navigation-compose` | `2.8.9` | verify latest API-36 compatible | `2.10.2` (stay on Nav 2; Nav 3 `1.0.0` is separate migration) |
| `androidx.datastore:datastore-preferences` | `1.1.7` | `1.1.7` | `1.3.0` |
| `androidx.exifinterface:exifinterface` | `1.4.1` | `1.4.2` | `1.4.2` |
| `kotlinx-coroutines-*` | `1.10.2` | `1.10.2` | `1.10.2` |
| `kotlinx-serialization-json` | `1.8.1` | `1.9.0` or `1.10.0` | `1.10.0` (or `1.12.x`/`1.13.x` with Kotlin 2.4) |
| JUnit 4 | `4.13.2` | `4.13.2` | `4.13.2` |

*(Container SDK observation: `/opt/android/sdk/platforms/` contains `android-36`, `android-36.1`, and `android-37.0`; `build-tools/` contains `36.0.0` and `37.0.0`; `ndk/` and `cmake/` are not installed in this container.)*

## 2. Official Release Notes & Breaking Changes Affecting SphereCam

### AGP 9.x (9.1 → 9.2 / 9.3 / 9.4) & Gradle 9.x
- **Built-in Kotlin (already done in this repo):** `org.jetbrains.kotlin.android` is removed from `:app` and `:stitcher`, and `kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }` is used instead of legacy `kotlinOptions`.
- **Clean public DSL (`BaseExtension` removed):** Only affects custom Gradle scripts using removed internal types; `app/build.gradle.kts` and `stitcher/build.gradle.kts` already use public AGP 9 DSL.
- **AGP 9.2.0 (`Gradle >= 9.4.1`):** Maximum API level `37.0`; Build Tools `36.0.0`; JDK 17. **R8 breaking nuance:** stricter `-keepattributes` semantics for runtime-invisible annotations and negated-name support in member rules — re-check `usage.txt` and `mapping.txt` after upgrade.
- **AGP 9.3.0 (`Gradle >= 9.5.0`):** Default NDK remains `28.2.13676358`. Adds `./gradlew :app:analyzeReleaseR8Config` for standalone R8 rule audits.
- **AGP 9.4.0 (`Gradle >= 9.6.0`):** Maximum API level `37`; default NDK remains `28.2.13676358`; introduces `android.newDsl.optOut` ahead of AGP 10.
- **No `applicationId`, `minSdk`, or signing changes needed** — keep AI Studio's `signingConfigs` block untouched.

### Compose BOM & AndroidX Libraries
- **Compose BOM `2025.12.00` (API 36)** upgrades Compose to `1.10.x` and Material 3 to `1.4.x` (from repo's `2024.09.00`). Check `FlowRow`, `ModalBottomSheet`, and Material 3 typography/color APIs for signature changes or deprecations after bumping.
- **Compose BOM `2026.11.01` / `2026.12.00` (API 37)** requires `compileSdk = 37` (Compose `1.13.x`).
- **`androidx.core:core-ktx 1.18.0`:** Built against `compileSdk 36.1`; Kotlin extensions are now merged into `androidx.core:core` (`core-ktx` is a compatibility artifact). Check if `compileSdk = 36.1` or `37` resolves any metadata warnings.
- **`androidx.exifinterface 1.4.x`:** Expands WebP/PNG/AVIF/HEIF support and separate-segment XMP handling; no breaking change expected for JPEG EXIF in `:stitcher`.

### Android 17 (API 37) Behavior Changes (Only if Raising `compileSdk` / `targetSdk` to 37)
- **Large screens / foldables (`sw >= 600dp`):** Escape hatches for `screenOrientation`, `resizeableActivity`, and aspect-ratio locks are removed when targeting API 37. SphereCam already implements adaptive `EXPANDED` two-pane layouts in Settings/Queue and portrait guards in Capture — verify Camera2 capture preview resizing on foldables/tablets before setting `targetSdk = 37`.
- **Static final field mutation restricted:** JNI/reflection cannot mutate `static final` fields when targeting API 37 (throwing `IllegalAccessException` or crashing). Confirm `cpp/src/jni/jni_bridge.cpp` does not call `SetStatic*Field` on final fields.
- **Local Network permission (`ACCESS_LOCAL_NETWORK`):** Not applicable because SphereCam uses no networking and has no `INTERNET` permission.
- **Lock-free `MessageQueue` & stricter memory limits:** Re-verify `:stitcher` `Messenger` IPC, `onTimeout()`, and `MemoryProbe` budgets on an Android 17 emulator/device.

### OpenCV & 16 KB Page Size
- Keep static source-built OpenCV `4.14.0` (`scripts/build_opencv_android.sh`) because Maven `org.opencv:opencv:4.14.0` omits `cv::detail::BestOf2NearestMatcher`.
- Never use OpenCV `5.0.0` (known unaligned `libc++` in original AAR). Only consider `5.0.0.1` if `4.14.0` fails alignment checks.
- NDK `28.2.13676358` remains the default in AGP 9.3/9.4, preserving 16 KB ELF alignment with `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`.

## 3. Ordered Upgrade Plan (One Git Commit per Step)

**Prerequisite before Step 1:** Initialize/confirm Git repository, verify Step 26 release is clean, and tag it:
```bash
git tag -a v0.1.0-pre-p27 -m "Pre-P27 baseline (AGP 9.1.1, Gradle 9.3.1, compileSdk 36)"
```

Run this **verification gate** after **every** step before committing:
```bash
./gradlew --max-workers=2 :core:test :stitcher:testDebugUnitTest :app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug
python3 scripts/license_audit.py --run-gradle
bash scripts/check_manifest.sh && python3 scripts/check_strings.py
# When native deps + keystore are present:
bash scripts/host_build.sh
bash scripts/release_build.sh
bash scripts/verify_16kb.sh app/build/outputs/bundle/release/app-release.aab /tmp/spherecam-universal.apk
```

| Step | Scope (Minimal Diff) | Files Touched | Commit Message | Exact Rollback Command |
|---|---|---|---|---|
| **1** | Upgrade `kotlinx-serialization-json` (`1.8.1` → `1.10.0`) & `exifinterface` (`1.4.1` → `1.4.2`) | `gradle/libs.versions.toml` (keep old values in comments with date) | `chore(deps): bump kotlinx-serialization-json and exifinterface` | `git revert --no-edit HEAD` |
| **2** | Upgrade Compose BOM on API 36 (`2024.09.00` → `2025.12.00`) | `gradle/libs.versions.toml` | `chore(deps): bump compose-bom to 2025.12.00 (API 36)` | `git revert --no-edit HEAD` |
| **3** | *(Optional API 37 track)* Bump Gradle wrapper (`9.3.1` → `9.6.0`) only | `gradle/wrapper/gradle-wrapper.properties` (via `./gradlew wrapper --gradle-version 9.6.0`) | `chore(build): bump Gradle wrapper to 9.6.0` | `git revert --no-edit HEAD` |
| **4** | *(Optional API 37 track)* Bump AGP (`9.1.1` → `9.4.0`), run `./gradlew :app:analyzeReleaseR8Config`, re-check `usage.txt` | `gradle/libs.versions.toml` | `chore(build): bump AGP to 9.4.0` | `git revert --no-edit HEAD` |
| **5** | *(Optional API 37 track)* Raise `compileSdk` (`36` → `37`) in `:app` and `:stitcher` (keep `targetSdk = 36` first!) | `app/build.gradle.kts`, `stitcher/build.gradle.kts` | `chore(build): raise compileSdk to 37 (targetSdk remains 36)` | `git revert --no-edit HEAD` |
| **6** | *(Optional API 37 track)* Bump Compose BOM (`2025.12.00` → `2026.12.00`), Activity (`1.13.1`), Lifecycle (`2.11.1`), Navigation (`2.10.2`), DataStore (`1.3.0`) — one library group per commit if any API breaks | `gradle/libs.versions.toml` | `chore(deps): align AndroidX and Compose BOM to API 37` | `git revert --no-edit HEAD` |
| **7** | *(Separate decision)* Raise `targetSdk` (`36` → `37`) **only after** foldable/resizable capture testing, JNI `static final` audit, and Android 17 emulator/phone check | `app/build.gradle.kts` | `chore(build): target API 37 after device validation` | `git revert --no-edit HEAD` |

Full rollback to pre-upgrade state at any point:
```bash
git checkout -b rollback-pre-p27 v0.1.0-pre-p27
```

## 4. Stop Conditions

Stop immediately, revert the failing step (`git revert --no-edit HEAD`), and report if any of these occur:
1. Any `.so` in the release AAB or universal APK fails `scripts/verify_16kb.sh` (`PT_LOAD < 2**14` or `zipalign -P 16` fails).
2. OpenCV `4.14.0` static build fails under the updated AGP/CMake/NDK toolchain, or `nativeSelfTest()` fails on device.
3. R8 strips `NativeStitcher`, `NativeProgressListener`, `StitchService`, or `kotlinx.serialization` serializers, or `:app:lintRelease` introduces errors.
4. Any Google Play policy conflict arises (e.g., `targetSdk` requirement, `dataSync|mediaProcessing` FGS review).
5. On-device smoke test regresses (capture → **Standard** stitch → viewer → export → language switch).

## 5. Verification Log (Current Session)

- Official docs researched via web search on `2026-12-19`:
  - AGP 9.1 built-in Kotlin & public DSL: https://developer.android.com/build/migrate-to-built-in-kotlin
  - AGP 9.2 / 9.3 / 9.4 release notes & Gradle compatibility (`9.4.1`, `9.5.0`, `9.6.0`)
  - Compose BOM mapping (`2025.12.00` for API 36, `2026.12.00` for API 37)
  - AndroidX releases (`core-ktx 1.18.0`, `activity 1.13.1`, `lifecycle 2.11.1`, `navigation 2.10.2`, `datastore 1.3.0`, `exifinterface 1.4.x`)
  - Android 17 (API 37) behavior changes (`sw >= 600dp` resizability, `static final` reflection/JNI restriction, lock-free `MessageQueue`)
- **Applied changes:** None yet (awaiting Git tag + human approval per Step 27 Requirement 2).
- **Not verified here:** No Git repository exists in this workspace; no Android NDK/CMake/`cpp/third_party` or physical device exists to run `host_build.sh`, `verify_16kb.sh`, or on-device capture/stitch.
