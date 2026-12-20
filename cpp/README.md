# SphereCam Native Engine (`cpp/`)

C++17 core stitching library (`spherecam_core`), host PC CLI (`stitch_cli`), doctest unit tests (`spherecam_tests`), and Android JNI shared library (`libspherecam_stitcher.so`).

## Prerequisites

### Host PC build
- CMake >= 3.22
- C++17 compiler (`g++` or `clang++`)
- Git and `curl`
- System OpenCV 4 development package with modules `core`, `imgproc`, `imgcodecs`, `features2d`, `flann`, `calib3d`, `stitching`, `photo` (built **without** `opencv_contrib` / `OPENCV_ENABLE_NONFREE`).
  - Ubuntu/Debian: `sudo apt install cmake g++ libopencv-dev`
  - macOS (Homebrew): `brew install cmake opencv`
  - Custom OpenCV prefix: pass `-DOpenCV_DIR=/path/to/opencv/lib/cmake/opencv4` to `scripts/host_build.sh`

### Android build
- NDK `28.2.13676358`
- CMake `3.22.1`
- Static OpenCV `4.14.0` + `libjpeg-turbo 3.2.0` built once per ABI via `./scripts/build_opencv_android.sh`

## OpenCV-on-Android Decision (Verified Against `org.opencv:opencv:4.14.0` AAR)

Inspected `org.opencv:opencv:4.14.0` AAR contents (`prefab/modules/opencv_java4/libs/<abi>/libopencv_java4.so`, `jni/<abi>/libopencv_java4.so`, `jni/<abi>/libc++_shared.so`):
- **Strategy A (Prefab `OpenCV::opencv_java4` shared library) failed to link:** `llvm-nm -D` and `ld.lld` confirmed `libopencv_java4.so` does **not** export `cv::detail::BestOf2NearestMatcher` or `opencv_stitching` C++ symbols (OpenCV's Java wrapper omits the `stitching` module).
- **Strategy B (Prefab static modules) is unavailable:** the AAR contains no `.a` static archives.
- **Chosen fallback (`scripts/build_opencv_android.sh`):** cross-compiles OpenCV `4.14.0` from official upstream source with NDK `28.2.13676358`, `BUILD_SHARED_LIBS=OFF`, modules restricted to `core,imgproc,imgcodecs,features2d,flann,calib3d,stitching,photo`, `OPENCV_ENABLE_NONFREE=OFF`, `BUILD_JAVA=OFF`, no `opencv_contrib`, and linked directly against our static `libjpeg-turbo 3.2.0` (`-DBUILD_JPEG=OFF`). Both static OpenCV and static `libjpeg-turbo` are compiled with hidden visibility and linked with `-Wl,--gc-sections -Wl,--exclude-libs,ALL` into `libspherecam_stitcher.so`.

## Commands

```bash
# 1. Fetch pinned libjpeg-turbo (3.2.0), nlohmann/json (v3.12.0), doctest (v2.4.12)
./scripts/fetch_third_party.sh

# 2. Cross-compile static OpenCV 4.14.0 + libjpeg-turbo 3.2.0 for Android ABIs
./scripts/build_opencv_android.sh

# 3. Build and run C++ unit tests on PC
./scripts/host_build.sh

# 4. Build Android debug APK and verify 16 KB alignment + hidden symbol table
./gradlew :app:assembleDebug
./scripts/verify_16kb.sh app/build/outputs/apk/debug/*.apk
./scripts/check_symbols.sh app/build/outputs/apk/debug/*.apk
```

## Running the pipeline on a PC

```bash
# 1. Generate fast 800x600 synthetic test sessions (and optional 4000x3000 --full noisy session)
./tools/synth_session/make_all.sh
# ./tools/synth_session/make_all.sh --full

# 2. Build the native engine, CLI, and run all C++ unit & end-to-end tests
./scripts/host_build.sh
SPHERECAM_SYNTH_DIR="$PWD/tools/synth_session/out" ./build/host/spherecam_tests

# 3. Run the full end-to-end CLI pipeline on a session (checkpoint resume is on by default)
./build/host/stitch_cli \
  --session tools/synth_session/out/clean \
  --width 4096 \
  --quality 92 \
  --feature SIFT \
  --budget 600 \
  --degrade 0

# 4. Inspect EXIF and GPano XMP tags on the output panorama
exiftool tools/synth_session/out/clean/out/pano.jpg

# 5. Clean work/ checkpoints and re-stitch from scratch at ULTRA 8K quality
./build/host/stitch_cli \
  --session tools/synth_session/out/noisy_4000 \
  --width 8192 \
  --quality 98 \
  --clean
```

