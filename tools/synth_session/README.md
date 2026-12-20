# SphereCam Synthetic Session Generator (`tools/synth_session`)

Deterministic synthetic 360-degree camera simulator that renders a procedural
2:1 equirectangular world, captures JPEG frames with exact CONTRACT `frames`
poses and pinhole intrinsics, writes `session.json` + `ground_truth.json`, and
supports controlled stress scenarios for PC stitcher verification.

## Quick start

```bash
cd tools/synth_session
python3 -m pip install -r requirements.txt
pytest
./make_all.sh
```

## Self-check landmark test

Verify camera-to-world geometry (`R_W_from_C = R_W_from_D * R_D_from_C(90)`):

```bash
python3 synth.py --self-check
```

## Scenarios (`--scenario`)

- `clean`: zero IMU noise, zero drift, zero exposure jitter
- `noisy`: default 1.5 deg random IMU noise + 3.0 deg slow yaw drift
- `exposure`: +/-30% per-frame exposure gain jitter + optical vignette
- `featureless-zenith`: enlarged featureless sky cap around zenith (+90 deg)
- `missing-frames`: drops 3 frames and rebuilds symmetric neighbor graph
- `bad-focal`: writes +8% erroneous focal length in `session.json` vs ground truth
- `drift`: large 12 deg accumulated yaw drift + 1.5 deg random IMU noise

## C++ stage tests and CLI (`SPHERECAM_SYNTH_DIR`)

Generate all 7 fast 800×600 fixtures and run the C++ feature & matching tests:

```bash
cd tools/synth_session && ./make_all.sh
export SPHERECAM_SYNTH_DIR="$(pwd)/out"
cd ../..
./scripts/host_build.sh
```

To inspect feature extraction and neighbor matching on the `clean` synthetic session:

```bash
./cpp/build-host/stitch_cli --session "${SPHERECAM_SYNTH_DIR}/clean" --stage matching --feature SIFT
```

