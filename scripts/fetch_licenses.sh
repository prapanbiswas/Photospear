#!/usr/bin/env bash
set -euo pipefail

# Downloads verbatim upstream license texts into app/src/main/assets/licenses/.
# Run from the repository root once and commit the downloaded files.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${REPO_ROOT}/app/src/main/assets/licenses"

mkdir -p "${OUT_DIR}"

echo "Fetching Apache-2.0 license text..."
curl -fsSL "https://www.apache.org/licenses/LICENSE-2.0.txt" -o "${OUT_DIR}/apache-2.0.txt"

echo "Fetching OpenCV 4.14.0 LICENSE..."
curl -fsSL "https://raw.githubusercontent.com/opencv/opencv/4.14.0/LICENSE" \
  -o "${OUT_DIR}/opencv-4.14.0-license.txt"

echo "Fetching libjpeg-turbo 3.2.0 LICENSE.md and README.ijg..."
{
  curl -fsSL "https://raw.githubusercontent.com/libjpeg-turbo/libjpeg-turbo/3.2.0/LICENSE.md"
  printf "\n\n========================================================================\n"
  printf "README.ijg (Independent JPEG Group License)\n"
  printf "========================================================================\n\n"
  curl -fsSL "https://raw.githubusercontent.com/libjpeg-turbo/libjpeg-turbo/3.2.0/README.ijg"
} > "${OUT_DIR}/libjpeg-turbo-3.2.0-license.txt"

echo "Fetching nlohmann/json v3.12.0 LICENSE.MIT..."
curl -fsSL "https://raw.githubusercontent.com/nlohmann/json/v3.12.0/LICENSE.MIT" \
  -o "${OUT_DIR}/nlohmann-json-3.12.0-license.txt"

for f in \
  "${OUT_DIR}/apache-2.0.txt" \
  "${OUT_DIR}/opencv-4.14.0-license.txt" \
  "${OUT_DIR}/libjpeg-turbo-3.2.0-license.txt" \
  "${OUT_DIR}/nlohmann-json-3.12.0-license.txt"
do
  if [[ ! -s "${f}" ]]; then
    echo "ERROR: Downloaded ${f} is empty." >&2
    exit 1
  fi
done

echo "Done. License files saved in ${OUT_DIR}."
