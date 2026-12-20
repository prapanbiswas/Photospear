#!/usr/bin/env python3
"""CLI entrypoint for SphereCam synthetic spherical capture generator."""

from __future__ import annotations

import argparse
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Dict

import numpy as np

from camera import (
    DEFAULT_REF_WIDTH,
    M_CV_FROM_IMU,
    make_intrinsics,
    r_device_from_camera,
    r_world_from_device_for_pose,
    render_frame,
)
from session_writer import generate_synthetic_session
from world import DEFAULT_WORLD_WIDTH, generate_world


@dataclass(frozen=True)
class ScenarioDefaults:
    imu_noise_deg: float = 0.0
    drift_deg: float = 0.0
    exposure_jitter: float = 0.0
    vignette: float = 0.0
    drop_frames: int = 0
    bad_focal: bool = False
    enlarged_zenith: bool = False
    bright_sun: bool = False


SCENARIOS: Dict[str, ScenarioDefaults] = {
    "clean": ScenarioDefaults(),
    "noisy": ScenarioDefaults(imu_noise_deg=1.5, drift_deg=3.0),
    "exposure": ScenarioDefaults(exposure_jitter=0.30, vignette=0.18),
    "featureless-zenith": ScenarioDefaults(imu_noise_deg=1.5, enlarged_zenith=True),
    "missing-frames": ScenarioDefaults(imu_noise_deg=1.0, drop_frames=3),
    "bad-focal": ScenarioDefaults(imu_noise_deg=0.5, bad_focal=True),
    "drift": ScenarioDefaults(imu_noise_deg=1.5, drift_deg=12.0),
    "bright-sun": ScenarioDefaults(imu_noise_deg=0.8, drift_deg=2.0, bright_sun=True),
}


def run_self_check() -> int:
    """Renders an upright frame aimed at world center landmark (lon=0, lat=0) and
    a turned frame aimed +90 deg east, then asserts pixel-to-world direction error <= 0.2 deg.
    """
    world_w = 2048
    world_rgb = generate_world(width=world_w, seed=7)
    intr = make_intrinsics(frame_width=800, sensor_orientation=90)

    checks = [
        (0.0, 0.0, np.array([0.0, 0.0, 1.0]), "north horizon landmark"),
        (90.0, 0.0, np.array([1.0, 0.0, 0.0]), "east horizon landmark"),
    ]
    for yaw_deg, pitch_deg, expected_cv_dir, label in checks:
        r_wd = r_world_from_device_for_pose(yaw_deg, pitch_deg)
        frame = render_frame(world_rgb, r_wd, intr)

        u = int(round(intr.cx))
        v = int(round(intr.cy))
        ray_cam = np.array([(u - intr.cx) / intr.fx, (v - intr.cy) / intr.fy, 1.0], dtype=np.float64)
        ray_cam /= np.linalg.norm(ray_cam)

        r_vc = M_CV_FROM_IMU @ (r_wd @ r_device_from_camera(intr.sensor_orientation))
        ray_cv = r_vc @ ray_cam
        cos_err = max(-1.0, min(1.0, float(np.dot(ray_cv, expected_cv_dir))))
        ang_err_deg = math.degrees(math.acos(cos_err))
        if ang_err_deg > 0.2:
            raise AssertionError(f"{label}: ray error {ang_err_deg:.4f} deg > 0.2 deg")

        # Verify central rendered pixel reproduces landmark hue (red at north, green at east).
        px = frame[v, u]
        if yaw_deg == 0.0 and not (px[0] > 180 and px[1] < 110):
            raise AssertionError(f"{label}: unexpected center pixel RGB {px.tolist()}")
        if yaw_deg == 90.0 and not (px[1] > 160 and px[0] < 100):
            raise AssertionError(f"{label}: unexpected center pixel RGB {px.tolist()}")

        print(f"SELF-CHECK OK [{label}]: err={ang_err_deg:.5f} deg, centerRGB={px.tolist()}")
    return 0


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Generate synthetic SphereCam capture sessions.")
    parser.add_argument("--out", type=Path, default=Path("out/noisy"))
    parser.add_argument("--scenario", choices=sorted(SCENARIOS.keys()), default="noisy")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--world-width", type=int, default=DEFAULT_WORLD_WIDTH)
    parser.add_argument("--frame-width", type=int, default=DEFAULT_REF_WIDTH)
    parser.add_argument("--start-heading-deg", type=float, default=0.0)
    parser.add_argument("--overlap", type=float, default=0.30)
    parser.add_argument("--imu-noise-deg", type=float, default=None)
    parser.add_argument("--drift-deg", type=float, default=None)
    parser.add_argument("--exposure-jitter", type=float, default=None)
    parser.add_argument("--vignette", type=float, default=None)
    parser.add_argument("--jpeg-quality", type=int, default=95)
    parser.add_argument("--hdr", action="store_true", help="Render -2/0/+2 EV bracket JPEGs per frame")
    parser.add_argument("--self-check", action="store_true")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    if args.self_check:
        return run_self_check()

    defaults = SCENARIOS[args.scenario]
    intr = make_intrinsics(frame_width=args.frame_width, sensor_orientation=90)
    gt = generate_synthetic_session(
        out_dir=args.out,
        scenario=args.scenario,
        intrinsics=intr,
        world_width=args.world_width,
        seed=args.seed,
        start_heading_deg=args.start_heading_deg,
        overlap_target=args.overlap,
        imu_noise_deg=defaults.imu_noise_deg if args.imu_noise_deg is None else args.imu_noise_deg,
        drift_deg=defaults.drift_deg if args.drift_deg is None else args.drift_deg,
        exposure_jitter=defaults.exposure_jitter if args.exposure_jitter is None else args.exposure_jitter,
        vignette_strength=defaults.vignette if args.vignette is None else args.vignette,
        drop_frame_count=defaults.drop_frames,
        bad_focal=defaults.bad_focal,
        enlarged_zenith=defaults.enlarged_zenith,
        jpeg_quality=args.jpeg_quality,
        hdr=args.hdr,
        bright_sun=defaults.bright_sun,
    )
    print(
        f"Generated {gt['sessionId']} at {args.out} "
        f"({len(gt['frames'])} frames, hdr={args.hdr}, {intr.width}x{intr.height}, "
        f"world {args.world_width}x{args.world_width // 2})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
