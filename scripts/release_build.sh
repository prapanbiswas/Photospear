#!/usr/bin/env bash
set -euo pipefail

# Runs pre-release consistency checks, license audit, lintRelease, release AAB build,
# mapping archival, optional bundletool universal APK extraction, and 16 KB proof.
# Does NOT print or echo signing passwords or keystore contents.

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "${ROOT}"

echo "=== 1/6 Manifest & String Checks ==="
bash scripts/check_manifest.sh
python3 scripts/check_strings.py

echo "=== 2/6 TODO/FIXME Consistency Check ==="
if grep -rnIE '\b(TODO|FIXME)\b' app/src/main core/src/main stitcher/src/main cpp/src cpp/include; then
  echo "ERROR: Found TODO/FIXME in production source files." >&2
  exit 1
fi
echo "OK: No TODO/FIXME in production sources."

echo "=== 3/6 No Demo/Fake/Debug-Override Check ==="
FORBIDDEN_MATCHES="$(grep -rnIE 'DemoSessionWriter|FakeCameraGateway|FakeStitchEngine|SimulatedOrientationProvider|SimulatedPreview|SimControls|TestPanoramaGenerator|DebugSessionImporter|DebugFlags|DebugStitchConfig|NativeSelfTestRow|DEMO_TEST_SESSION_ID|useFakeEngine|memoryBudgetOverrideMb' app/src/main stitcher/src/main core/src/main || true)"
if [[ -n "${FORBIDDEN_MATCHES}" ]]; then
  echo "ERROR: Found removed demo/fake/debug-override symbols in production source:" >&2
  echo "${FORBIDDEN_MATCHES}" >&2
  exit 1
fi
echo "OK: Zero demo/fake/debug-override symbols in production sources."

echo "=== 4/6 License Audit ==="
python3 scripts/license_audit.py --run-gradle

echo "=== 5/6 Lint Release & Build Release AAB ==="
./gradlew --max-workers=2 :app:lintRelease :app:bundleRelease :app:archiveReleaseMappings

AAB_PATH="${ROOT}/app/build/outputs/bundle/release/app-release.aab"
if [[ ! -f "${AAB_PATH}" ]]; then
  echo "ERROR: Expected AAB not found at ${AAB_PATH}" >&2
  exit 1
fi
echo "Built AAB: ${AAB_PATH}"

echo "=== 6/6 16 KB Alignment Proof ==="
if command -v bundletool >/dev/null 2>&1; then
  APKS_TMP="$(mktemp -u /tmp/spherecam-release-XXXXXX.apks)"
  UNIV_TMP="$(mktemp -u /tmp/spherecam-universal-XXXXXX.apk)"
  trap 'rm -f "${APKS_TMP}" "${UNIV_TMP}"' EXIT
  bundletool build-apks --bundle="${AAB_PATH}" --output="${APKS_TMP}" --mode=universal
  unzip -p "${APKS_TMP}" universal.apk > "${UNIV_TMP}"
  bash scripts/verify_16kb.sh "${AAB_PATH}" "${UNIV_TMP}"
else
  echo "WARN: bundletool not installed; verifying AAB archive directly."
  echo "      Install bundletool to verify universal APK zipalign -P 16:"
  echo "      bundletool build-apks --bundle=${AAB_PATH} --output=/tmp/spherecam.apks --mode=universal"
  bash scripts/verify_16kb.sh "${AAB_PATH}"
fi

echo "release_build.sh DONE."
