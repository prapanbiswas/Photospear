#!/usr/bin/env bash
set -euo pipefail

# Verifies 16 KB ELF LOAD segment alignment (align >= 2**14) for every .so in the given
# APK(s)/AAB(s) using NDK llvm-objdump, runs zipalign -c -P 16 -v 4 on APKs, and prints
# explicit alignment lines for SphereCam, OpenCV, and libc++_shared.so libraries.
#
# To extract a universal APK from an AAB first:
#   bundletool build-apks --bundle=app/build/outputs/bundle/release/app-release.aab \
#     --output=/tmp/spherecam.apks --mode=universal
#   unzip -p /tmp/spherecam.apks universal.apk > /tmp/spherecam-universal.apk
#   ./scripts/verify_16kb.sh /tmp/spherecam-universal.apk

if [[ "$#" -lt 1 ]]; then
  echo "Usage: $0 <path-to.apk-or.aab> [...]" >&2
  exit 2
fi

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
LLVM_OBJDUMP="${LLVM_OBJDUMP:-}"
ZIPALIGN="${ZIPALIGN:-}"

if [[ -z "${LLVM_OBJDUMP}" ]]; then
  if [[ -n "${SDK_ROOT}" && -d "${SDK_ROOT}/ndk" ]]; then
    LLVM_OBJDUMP="$(find "${SDK_ROOT}/ndk" -name "llvm-objdump" -type f 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
  if [[ -z "${LLVM_OBJDUMP}" ]]; then
    LLVM_OBJDUMP="$(command -v llvm-objdump || true)"
  fi
fi

if [[ -z "${LLVM_OBJDUMP}" || ! -x "${LLVM_OBJDUMP}" ]]; then
  echo "ERROR: llvm-objdump not found. Set LLVM_OBJDUMP or ANDROID_SDK_ROOT." >&2
  exit 1
fi

if [[ -z "${ZIPALIGN}" ]]; then
  if [[ -n "${SDK_ROOT}" && -d "${SDK_ROOT}/build-tools" ]]; then
    ZIPALIGN="$(find "${SDK_ROOT}/build-tools" -name "zipalign" -type f 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
  if [[ -z "${ZIPALIGN}" ]]; then
    ZIPALIGN="$(command -v zipalign || true)"
  fi
fi

if [[ -z "${ZIPALIGN}" || ! -x "${ZIPALIGN}" ]]; then
  echo "ERROR: zipalign not found. Set ZIPALIGN or ANDROID_SDK_ROOT." >&2
  exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

OVERALL_FAIL=0

for archive in "$@"; do
  if [[ ! -f "${archive}" ]]; then
    echo "FAIL [archive missing] ${archive}" >&2
    OVERALL_FAIL=1
    continue
  fi

  echo "=== Checking ${archive} ==="
  ARC_TMP="${TMP_DIR}/$(basename "${archive}")"
  rm -rf "${ARC_TMP}"
  mkdir -p "${ARC_TMP}"

  if [[ "${archive}" == *.apk ]]; then
    if "${ZIPALIGN}" -c -P 16 -v 4 "${archive}" >/dev/null 2>&1; then
      echo "PASS zipalign -P 16: ${archive}"
    else
      echo "FAIL zipalign -P 16: ${archive}"
      "${ZIPALIGN}" -c -P 16 -v 4 "${archive}" || true
      OVERALL_FAIL=1
    fi
  elif [[ "${archive}" == *.aab ]]; then
    echo "INFO: Checking .so entries inside AAB. Also verify a universal APK via bundletool --mode=universal."
  fi

  unzip -q -o "${archive}" "*.so" -d "${ARC_TMP}" >/dev/null 2>&1 || true
  mapfile -t SO_FILES < <(find "${ARC_TMP}" -type f -name "*.so" | sort)
  if [[ "${#SO_FILES[@]}" -eq 0 ]]; then
    echo "FAIL: no .so files found inside ${archive}"
    echo "      (Ensure cpp/third_party is fetched and scripts/build_opencv_android.sh has been run.)"
    OVERALL_FAIL=1
    continue
  fi

  SEEN_OPENCV=0
  SEEN_LIBCXX=0
  SEEN_STITCHER=0

  for so_path in "${SO_FILES[@]}"; do
    rel_path="${so_path#"${ARC_TMP}"/}"
    base_name="$(basename "${so_path}")"
    load_lines="$("${LLVM_OBJDUMP}" -p "${so_path}" | awk '/LOAD/{line=$0; getline; print line " " $0}')"
    if [[ -z "${load_lines}" ]]; then
      echo "FAIL ${rel_path} (no PT_LOAD headers)"
      OVERALL_FAIL=1
      continue
    fi

    align_vals="$(echo "${load_lines}" | grep -oE 'align 2\*\*[0-9]+' | sort -u | paste -sd ', ' - || true)"
    bad_align="$(echo "${load_lines}" | grep -v -E 'align 2\*\*(1[4-9]|[2-9][0-9])' || true)"

    if [[ -z "${bad_align}" ]]; then
      echo "PASS ${rel_path} [${align_vals}]"
    else
      echo "FAIL ${rel_path} [${align_vals}] — unaligned PT_LOAD:"
      echo "${bad_align}"
      OVERALL_FAIL=1
    fi

    if [[ "${base_name}" == libopencv_*.so ]]; then
      SEEN_OPENCV=1
      echo "  -> EXPLICIT OpenCV alignment (${rel_path}): ${align_vals}"
    elif [[ "${base_name}" == "libc++_shared.so" ]]; then
      SEEN_LIBCXX=1
      echo "  -> EXPLICIT libc++_shared.so alignment (${rel_path}): ${align_vals}"
    elif [[ "${base_name}" == "libspherecam_stitcher.so" ]]; then
      SEEN_STITCHER=1
      echo "  -> EXPLICIT SphereCam native alignment (${rel_path}): ${align_vals}"
    fi
  done

  if [[ "${SEEN_STITCHER}" -eq 0 ]]; then
    echo "WARN: libspherecam_stitcher.so not found in ${archive}"
  fi
  if [[ "${SEEN_LIBCXX}" -eq 0 ]]; then
    echo "WARN: libc++_shared.so not found in ${archive}"
  fi
  if [[ "${SEEN_OPENCV}" -eq 0 ]]; then
    echo "INFO: No standalone libopencv_*.so present (expected when OpenCV 4.14.0 is statically linked into libspherecam_stitcher.so)."
  fi
done

if [[ "${OVERALL_FAIL}" -ne 0 ]]; then
  echo ""
  echo "16 KB verification FAILED."
  echo "Fallback decision tree:"
  echo "  1) If libc++_shared.so fails: confirm NDK 28.2.13676358 and pickFirsts += \"**/libc++_shared.so\"."
  echo "  2) If a Maven OpenCV AAR .so fails: switch to static source build (scripts/build_opencv_android.sh) or OpenCV 5.0.0.1."
  echo "  3) If libspherecam_stitcher.so fails: ensure -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON and NDK >= r28."
fi

exit "${OVERALL_FAIL}"
