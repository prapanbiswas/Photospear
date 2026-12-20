#!/usr/bin/env bash
set -euo pipefail

# Checks packaged libspherecam_stitcher.so (from an APK/AAB or direct .so path) to verify
# no libjpeg-turbo (`jpeg_*`) or C++ `cv::` symbols leak from the dynamic symbol table.

if [[ "$#" -lt 1 ]]; then
  echo "Usage: $0 <path-to-apk-aab-or-.so> [...]" >&2
  exit 2
fi

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
LLVM_NM="${LLVM_NM:-}"

if [[ -z "${LLVM_NM}" ]]; then
  if [[ -n "${SDK_ROOT}" && -d "${SDK_ROOT}/ndk" ]]; then
    LLVM_NM="$(find "${SDK_ROOT}/ndk" -name "llvm-nm" -type f 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
  if [[ -z "${LLVM_NM}" ]]; then
    LLVM_NM="$(command -v llvm-nm || true)"
  fi
fi

if [[ -z "${LLVM_NM}" || ! -x "${LLVM_NM}" ]]; then
  echo "ERROR: llvm-nm not found. Set LLVM_NM or ANDROID_SDK_ROOT." >&2
  exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

FAIL=0

check_so() {
  local label="$1"
  local so_file="$2"
  local syms
  syms="$("${LLVM_NM}" -D --defined-only "${so_file}")"
  local leaked
  leaked="$(echo "${syms}" | grep -E '(\bjpeg_|_ZN2cv|_ZNK2cv)' || true)"
  if [[ -n "${leaked}" ]]; then
    echo "FAIL ${label}: leaked symbols found:"
    echo "${leaked}" | head -n 30
    FAIL=1
  else
    echo "PASS ${label}: no leaked jpeg_* or cv:: symbols."
    echo "${syms}" | sed 's/^/  exported: /'
  fi
}

for target in "$@"; do
  if [[ ! -f "${target}" ]]; then
    echo "FAIL: missing file ${target}" >&2
    FAIL=1
    continue
  fi
  if [[ "${target}" == *.so ]]; then
    check_so "${target}" "${target}"
  else
    ARC_TMP="${TMP_DIR}/$(basename "${target}")"
    mkdir -p "${ARC_TMP}"
    unzip -q -o "${target}" "*libspherecam_stitcher.so" -d "${ARC_TMP}" || true
    mapfile -t FOUND_SOS < <(find "${ARC_TMP}" -type f -name "libspherecam_stitcher.so" | sort)
    if [[ "${#FOUND_SOS[@]}" -eq 0 ]]; then
      echo "FAIL: libspherecam_stitcher.so not found in ${target}"
      FAIL=1
      continue
    fi
    for f in "${FOUND_SOS[@]}"; do
      rel="${f#"${ARC_TMP}"/}"
      check_so "${target}:${rel}" "${f}"
    done
  fi
done

exit "${FAIL}"
