#!/usr/bin/env bash
set -euo pipefail

# Fetches pinned C++ third-party dependencies into cpp/third_party/ and copies
# verbatim upstream license files into cpp/third_party/licenses/.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
TP_DIR="${REPO_ROOT}/cpp/third_party"
LICENSES_DIR="${TP_DIR}/licenses"

LIBJPEG_TURBO_TAG="3.2.0"
NLOHMANN_JSON_TAG="v3.12.0"
DOCTEST_TAG="v2.4.12"

mkdir -p "${TP_DIR}/nlohmann" "${TP_DIR}/doctest" "${LICENSES_DIR}"

JPEG_DIR="${TP_DIR}/libjpeg-turbo"
if [[ -d "${JPEG_DIR}/.git" ]]; then
  echo "libjpeg-turbo already present at ${JPEG_DIR}; verifying tag ${LIBJPEG_TURBO_TAG}..."
  git -C "${JPEG_DIR}" fetch --depth 1 origin "refs/tags/${LIBJPEG_TURBO_TAG}:refs/tags/${LIBJPEG_TURBO_TAG}" >/dev/null 2>&1 || true
  git -C "${JPEG_DIR}" checkout -q "tags/${LIBJPEG_TURBO_TAG}"
else
  rm -rf "${JPEG_DIR}"
  echo "Cloning libjpeg-turbo ${LIBJPEG_TURBO_TAG}..."
  git clone --depth 1 --branch "${LIBJPEG_TURBO_TAG}" \
    "https://github.com/libjpeg-turbo/libjpeg-turbo.git" "${JPEG_DIR}"
fi

cp -f "${JPEG_DIR}/LICENSE.md" "${LICENSES_DIR}/libjpeg-turbo.LICENSE"
cp -f "${JPEG_DIR}/README.ijg" "${LICENSES_DIR}/libjpeg-turbo-ijg.LICENSE"

echo "Fetching nlohmann/json ${NLOHMANN_JSON_TAG}..."
curl -fsSL \
  "https://raw.githubusercontent.com/nlohmann/json/${NLOHMANN_JSON_TAG}/single_include/nlohmann/json.hpp" \
  -o "${TP_DIR}/nlohmann/json.hpp"
curl -fsSL \
  "https://raw.githubusercontent.com/nlohmann/json/${NLOHMANN_JSON_TAG}/LICENSE.MIT" \
  -o "${LICENSES_DIR}/nlohmann_json.LICENSE"

echo "Fetching doctest ${DOCTEST_TAG}..."
curl -fsSL \
  "https://raw.githubusercontent.com/doctest/doctest/${DOCTEST_TAG}/doctest/doctest.h" \
  -o "${TP_DIR}/doctest/doctest.h"
curl -fsSL \
  "https://raw.githubusercontent.com/doctest/doctest/${DOCTEST_TAG}/LICENSE.txt" \
  -o "${LICENSES_DIR}/doctest.LICENSE"

for f in \
  "${JPEG_DIR}/CMakeLists.txt" \
  "${TP_DIR}/nlohmann/json.hpp" \
  "${TP_DIR}/doctest/doctest.h" \
  "${LICENSES_DIR}/libjpeg-turbo.LICENSE" \
  "${LICENSES_DIR}/libjpeg-turbo-ijg.LICENSE" \
  "${LICENSES_DIR}/nlohmann_json.LICENSE" \
  "${LICENSES_DIR}/doctest.LICENSE"
do
  if [[ ! -s "${f}" ]]; then
    echo "ERROR: Expected non-empty file missing: ${f}" >&2
    exit 1
  fi
done

echo "Third-party sources and licenses ready under ${TP_DIR}."
