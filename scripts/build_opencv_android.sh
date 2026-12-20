#!/usr/bin/env bash
set -euo pipefail

# Fallback static Android build of OpenCV 4.14.0 (+ libjpeg-turbo 3.2.0) when the
# Maven AAR (org.opencv:opencv:4.14.0) libopencv_java4.so omits C++ stitching symbols
# such as cv::detail::BestOf2NearestMatcher and ships no static Prefab modules.
#
# Usage:
#   ./scripts/build_opencv_android.sh                 # builds arm64-v8a and x86_64
#   ABIS="arm64-v8a" ./scripts/build_opencv_android.sh

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
TP_DIR="${REPO_ROOT}/cpp/third_party"
OPENCV_TAG="4.14.0"
OPENCV_SRC="${TP_DIR}/opencv-src"
OUT_ROOT="${TP_DIR}/opencv-android"
WORK_ROOT="${REPO_ROOT}/cpp/build-opencv-android"

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-/opt/android/sdk/ndk/28.2.13676358}}"
CMAKE_BIN="${CMAKE_BIN:-/opt/android/sdk/cmake/3.22.1/bin/cmake}"
NINJA_BIN="${NINJA_BIN:-/opt/android/sdk/cmake/3.22.1/bin/ninja}"
if [[ ! -x "${CMAKE_BIN}" ]]; then
  CMAKE_BIN="$(command -v cmake)"
fi
if [[ ! -x "${NINJA_BIN}" ]]; then
  NINJA_BIN="$(command -v ninja || true)"
fi
TOOLCHAIN_FILE="${NDK_DIR}/build/cmake/android.toolchain.cmake"

if [[ ! -f "${TOOLCHAIN_FILE}" ]]; then
  echo "ERROR: Android NDK toolchain not found at ${TOOLCHAIN_FILE}" >&2
  exit 1
fi

if [[ ! -f "${TP_DIR}/libjpeg-turbo/CMakeLists.txt" ]]; then
  echo "libjpeg-turbo not fetched yet; running fetch_third_party.sh..."
  "${SCRIPT_DIR}/fetch_third_party.sh"
fi

if [[ ! -d "${OPENCV_SRC}/.git" ]]; then
  rm -rf "${OPENCV_SRC}"
  echo "Cloning OpenCV ${OPENCV_TAG}..."
  git clone --depth 1 --branch "${OPENCV_TAG}" \
    "https://github.com/opencv/opencv.git" "${OPENCV_SRC}"
fi

ABIS_LIST=(${ABIS:-arm64-v8a x86_64})
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 4)}"

GENERATOR_ARGS=()
if [[ -n "${NINJA_BIN}" ]]; then
  GENERATOR_ARGS=(-G Ninja "-DCMAKE_MAKE_PROGRAM=${NINJA_BIN}")
fi

for ABI in "${ABIS_LIST[@]}"; do
  ABI_OUT="${OUT_ROOT}/${ABI}"
  JPEG_PREFIX="${ABI_OUT}/jpeg"
  OPENCV_PREFIX="${ABI_OUT}/sdk"
  JPEG_BUILD="${WORK_ROOT}/${ABI}/jpeg"
  OPENCV_BUILD="${WORK_ROOT}/${ABI}/opencv"

  if [[ -f "${OPENCV_PREFIX}/sdk/native/jni/OpenCVConfig.cmake" && -f "${JPEG_PREFIX}/lib/libjpeg.a" ]]; then
    echo "[${ABI}] Static OpenCV ${OPENCV_TAG} + libjpeg-turbo already built at ${ABI_OUT}"
    continue
  fi

  echo "=== Building libjpeg-turbo 3.2.0 (${ABI}) ==="
  rm -rf "${JPEG_BUILD}" "${JPEG_PREFIX}"
  JPEG_EXTRA_FLAGS=()
  if [[ "${ABI}" == "x86_64" || "${ABI}" == "x86" ]] && ! command -v nasm >/dev/null 2>&1; then
    JPEG_EXTRA_FLAGS+=("-DWITH_SIMD=OFF")
  fi

  "${CMAKE_BIN}" \
    -S "${TP_DIR}/libjpeg-turbo" \
    -B "${JPEG_BUILD}" \
    "${GENERATOR_ARGS[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=${TOOLCHAIN_FILE}" \
    "-DANDROID_ABI=${ABI}" \
    "-DANDROID_PLATFORM=android-26" \
    "-DANDROID_STL=c++_shared" \
    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" \
    "-DCMAKE_BUILD_TYPE=Release" \
    "-DCMAKE_INSTALL_PREFIX=${JPEG_PREFIX}" \
    "-DCMAKE_INSTALL_LIBDIR=lib" \
    "-DCMAKE_POSITION_INDEPENDENT_CODE=ON" \
    "-DCMAKE_C_VISIBILITY_PRESET=hidden" \
    "-DENABLE_SHARED=OFF" \
    "-DENABLE_STATIC=ON" \
    "-DWITH_TURBOJPEG=OFF" \
    "-DWITH_JAVA=OFF" \
    "${JPEG_EXTRA_FLAGS[@]}"
  "${CMAKE_BIN}" --build "${JPEG_BUILD}" --parallel "${JOBS}"
  "${CMAKE_BIN}" --install "${JPEG_BUILD}"

  echo "=== Building static OpenCV ${OPENCV_TAG} (${ABI}) ==="
  rm -rf "${OPENCV_BUILD}" "${OPENCV_PREFIX}"
  "${CMAKE_BIN}" \
    -S "${OPENCV_SRC}" \
    -B "${OPENCV_BUILD}" \
    "${GENERATOR_ARGS[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=${TOOLCHAIN_FILE}" \
    "-DANDROID_ABI=${ABI}" \
    "-DANDROID_PLATFORM=android-26" \
    "-DANDROID_STL=c++_shared" \
    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" \
    "-DCMAKE_BUILD_TYPE=Release" \
    "-DCMAKE_POSITION_INDEPENDENT_CODE=ON" \
    "-DCMAKE_C_VISIBILITY_PRESET=hidden" \
    "-DCMAKE_CXX_VISIBILITY_PRESET=hidden" \
    "-DCMAKE_VISIBILITY_INLINES_HIDDEN=ON" \
    "-DCMAKE_INSTALL_PREFIX=${OPENCV_PREFIX}" \
    "-DBUILD_SHARED_LIBS=OFF" \
    "-DBUILD_LIST=core,imgproc,imgcodecs,features2d,flann,calib3d,stitching,photo" \
    "-DOPENCV_ENABLE_NONFREE=OFF" \
    "-DBUILD_JAVA=OFF" \
    "-DBUILD_ANDROID_PROJECTS=OFF" \
    "-DBUILD_ANDROID_EXAMPLES=OFF" \
    "-DBUILD_TESTS=OFF" \
    "-DBUILD_PERF_TESTS=OFF" \
    "-DBUILD_EXAMPLES=OFF" \
    "-DBUILD_DOCS=OFF" \
    "-DWITH_CUDA=OFF" \
    "-DWITH_OPENCL=OFF" \
    "-DWITH_FFMPEG=OFF" \
    "-DWITH_GSTREAMER=OFF" \
    "-DWITH_GTK=OFF" \
    "-DWITH_QT=OFF" \
    "-DWITH_VTK=OFF" \
    "-DWITH_ITT=OFF" \
    "-DWITH_IPP=OFF" \
    "-DWITH_1394=OFF" \
    "-DWITH_V4L=OFF" \
    "-DWITH_TBB=OFF" \
    "-DWITH_OPENMP=OFF" \
    "-DWITH_PROTOBUF=OFF" \
    "-DBUILD_PROTOBUF=OFF" \
    "-DWITH_ADE=OFF" \
    "-DWITH_PTHREADS_PF=ON" \
    "-DWITH_JPEG=ON" \
    "-DBUILD_JPEG=OFF" \
    "-DJPEG_INCLUDE_DIR=${JPEG_PREFIX}/include" \
    "-DJPEG_LIBRARY=${JPEG_PREFIX}/lib/libjpeg.a" \
    "-DBUILD_ZLIB=ON" \
    "-DWITH_PNG=ON" \
    "-DBUILD_PNG=ON" \
    "-DWITH_TIFF=OFF" \
    "-DWITH_WEBP=OFF" \
    "-DWITH_JASPER=OFF" \
    "-DWITH_OPENEXR=OFF" \
    "-DWITH_OPENJPEG=OFF"
  "${CMAKE_BIN}" --build "${OPENCV_BUILD}" --parallel "${JOBS}"
  "${CMAKE_BIN}" --install "${OPENCV_BUILD}"

  # OpenCV's export set may still register unused 3rdparty placeholders when dnn/gapi are omitted.
  for cmake_file in "${OPENCV_PREFIX}/sdk/native/jni/abi-${ABI}/OpenCVModules"*.cmake; do
    if [[ -f "${cmake_file}" ]]; then
      python3 - "${cmake_file}" <<'PY'
import re, sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read()
t = t.replace(" libprotobuf ade ", " ").replace(" libprotobuf ", " ").replace(" ade ", " ")
t = re.sub(r"# Create imported target (libprotobuf|ade).*?(?=\n#|\nif\(CMAKE_VERSION)", "", t, flags=re.S)
t = re.sub(r"# Import target \"(libprotobuf|ade)\".*?(?=\n#|\n# Commands beyond)", "", t, flags=re.S)
open(p, "w", encoding="utf-8").write(t)
PY
    fi
  done

  rm -rf "${WORK_ROOT}/${ABI}"
done

echo "Static OpenCV ${OPENCV_TAG} Android SDK ready under ${OUT_ROOT}."
