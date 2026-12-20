#!/usr/bin/env bash
set -euo pipefail

# Generates all 7 fast 800x600 synthetic scenarios under tools/synth_session/out/
# plus optionally the 4000x3000 full-resolution noisy benchmark when --full is passed.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_BASE="${SCRIPT_DIR}/out"
SCENARIOS=(clean noisy exposure featureless-zenith missing-frames bad-focal drift)

python3 "${SCRIPT_DIR}/synth.py" --self-check

for scenario in "${SCENARIOS[@]}"; do
  python3 "${SCRIPT_DIR}/synth.py" \
    --scenario "${scenario}" \
    --out "${OUT_BASE}/${scenario}" \
    --world-width 2048 \
    --frame-width 800 \
    --seed 42
done

python3 "${SCRIPT_DIR}/synth.py" \
  --scenario bright-sun \
  --hdr \
  --out "${OUT_BASE}/bright-sun" \
  --world-width 2048 \
  --frame-width 800 \
  --seed 42

if [[ "${1:-}" == "--full" ]]; then
  python3 "${SCRIPT_DIR}/synth.py" \
    --scenario noisy \
    --out "${OUT_BASE}/noisy_4000" \
    --world-width 8192 \
    --frame-width 4000 \
    --seed 42
fi

echo "Created synthetic sessions (including bright-sun --hdr) under ${OUT_BASE}."
