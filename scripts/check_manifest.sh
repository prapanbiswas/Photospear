#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

FORBIDDEN=(
  "android.permission.INTERNET"
  "android.permission.READ_EXTERNAL_STORAGE"
  "android.permission.WRITE_EXTERNAL_STORAGE"
  "android.permission.ACCESS_BACKGROUND_LOCATION"
  "android.permission.RECORD_AUDIO"
)

MANIFESTS=(
  "$ROOT/app/src/main/AndroidManifest.xml"
  "$ROOT/stitcher/src/main/AndroidManifest.xml"
)

MERGED_DEBUG="$ROOT/app/build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml"
if [[ -f "$MERGED_DEBUG" ]]; then
  MANIFESTS+=("$MERGED_DEBUG")
fi

FAILED=0
for manifest in "${MANIFESTS[@]}"; do
  if [[ ! -f "$manifest" ]]; then
    echo "WARN: Manifest not found: $manifest" >&2
    continue
  fi
  for perm in "${FORBIDDEN[@]}"; do
    if grep -qE "uses-permission[^>]*android:name=\"${perm}\"" "$manifest"; then
      echo "ERROR: Forbidden permission '$perm' found in $manifest" >&2
      FAILED=1
    fi
  done
done

if [[ "$FAILED" -ne 0 ]]; then
  echo "check_manifest.sh FAILED" >&2
  exit 1
fi

echo "check_manifest.sh OK: checked ${#MANIFESTS[@]} manifest(s), no forbidden permissions found."
