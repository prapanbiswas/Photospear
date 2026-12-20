#!/usr/bin/env bash
set -euo pipefail

# Configures, builds, and runs doctest unit tests for cpp/ on a host PC.
# Optional arguments are passed directly to cmake configure (e.g. -DOpenCV_DIR=/path/to/opencv/cmake).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CPP_DIR="${REPO_ROOT}/cpp"
BUILD_DIR="${BUILD_DIR:-${CPP_DIR}/build-host}"

CMAKE_BIN="${CMAKE_BIN:-}"
if [[ -z "${CMAKE_BIN}" ]]; then
  if command -v cmake >/dev/null 2>&1; then
    CMAKE_BIN="$(command -v cmake)"
  elif [[ -n "${ANDROID_SDK_ROOT:-}" && -x "${ANDROID_SDK_ROOT}/cmake/3.22.1/bin/cmake" ]]; then
    CMAKE_BIN="${ANDROID_SDK_ROOT}/cmake/3.22.1/bin/cmake"
  else
    echo "ERROR: cmake not found on PATH and ANDROID_SDK_ROOT/cmake/3.22.1/bin/cmake missing." >&2
    exit 1
  fi
fi

CTEST_BIN="${CTEST_BIN:-$(dirname "${CMAKE_BIN}")/ctest}"
if [[ ! -x "${CTEST_BIN}" ]]; then
  CTEST_BIN="$(command -v ctest || true)"
fi
if [[ -z "${CTEST_BIN}" ]]; then
  echo "ERROR: ctest binary not found." >&2
  exit 1
fi

EXTRA_ARGS=()
if [[ -n "${OpenCV_DIR:-}" ]]; then
  EXTRA_ARGS+=("-DOpenCV_DIR=${OpenCV_DIR}")
fi

"${CMAKE_BIN}" -S "${CPP_DIR}" -B "${BUILD_DIR}" \
  -DCMAKE_BUILD_TYPE=Release \
  -DSPHERECAM_ANDROID=OFF \
  "${EXTRA_ARGS[@]}" \
  "$@"

"${CMAKE_BIN}" --build "${BUILD_DIR}" --parallel
"${CTEST_BIN}" --test-dir "${BUILD_DIR}" --output-on-failure

echo "Host build and tests passed. Running stitch_cli --selftest:"
"${BUILD_DIR}/stitch_cli" --version
"${BUILD_DIR}/stitch_cli" --selftest
