"""Fast pytest suite validating synthetic world, pinhole camera, poses, and CONTRACT JSON."""

from __future__ import annotations

import json
import math
import sys
from pathlib import Path

import numpy as np
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from camera import (
    M_CV_FROM_IMU,
    make_intrinsics,
    quat_to_mat3,
    r_device_from_camera,
    r_world_from_device_for_pose,
    render_frame,
)
from session_writer import EXIF_TAG_ORIENTATION, generate_synthetic_session
from synth import SCENARIOS, run_self_check
from world import generate_world, world_pixel_from_cv_dir


def test_world_deterministic_and_zenith_featureless() -> None:
    w1 = generate_world(width=1024, seed=123)
    w2 = generate_world(width=1024, seed=123)
    assert np.array_equal(w1, w2)
    assert w1.shape == (512, 1024, 3)

    # North pole cap (first ~12% rows inside 25 deg radius) must have smooth constant rows.
    row_std = np.std(w1[5, :, :].astype(np.float32), axis=0)
    # Only gentle smooth longitudinal sunset wave (~14 amplitude), zero high-frequency edges.
    diffs = np.abs(np.diff(w1[5, :, :].astype(np.int16), axis=0))
    assert int(np.max(diffs)) <= 2
    assert float(np.max(row_std)) < 15.0


def test_central_pixel_matches_world_color_and_self_check() -> None:
    assert run_self_check() == 0

    world = generate_world(width=1024, seed=99)
    intr = make_intrinsics(frame_width=400, sensor_orientation=90)

    r_wd = r_world_from_device_for_pose(yaw_deg=35.0, pitch_deg=15.0)
    frame = render_frame(world, r_wd, intr)

    r_vc = M_CV_FROM_IMU @ (r_wd @ r_device_from_camera(90))
    center_dir_v = r_vc @ np.array([0.0, 0.0, 1.0])
    wx, wy = world_pixel_from_cv_dir(center_dir_v[0], center_dir_v[1], center_dir_v[2], 1024, 512)
    expected_rgb = world[int(round(wy)), int(round(wx)) % 1024]
    rendered_center = frame[int(round(intr.cy)), int(round(intr.cx))]
    assert int(np.max(np.abs(rendered_center.astype(np.int16) - expected_rgb.astype(np.int16)))) <= 2


def test_session_json_contract_and_ground_truth_orthonormality(tmp_path: Path) -> None:
    intr = make_intrinsics(frame_width=400, sensor_orientation=90)
    out = tmp_path / "clean_sess"
    generate_synthetic_session(out_dir=out, scenario="clean", intrinsics=intr, world_width=1024, seed=7)

    session = json.loads((out / "session.json").read_text(encoding="utf-8"))
    gt = json.loads((out / "ground_truth.json").read_text(encoding="utf-8"))

    assert session["schemaVersion"] == 1
    assert session["status"] == "CAPTURED"
    assert session["imu"]["worldFrame"] == "GAME"
    assert session["imu"]["gyroTrustworthy"] is True
    for k in ("cameraId", "sensorOrientation", "imageWidth", "imageHeight", "fxPx", "fyPx", "cxPx", "cyPx", "intrinsicsSource"):
        assert k in session["camera"]

    frames = session["frames"]
    assert len(frames) == len(gt["frames"]) >= 20

    nbr_map = {}
    for idx, f in enumerate(frames):
        assert f["id"] == idx
        assert not Path(f["file"]).is_absolute()
        jpg_path = out / f["file"]
        assert jpg_path.is_file()
        with Image.open(jpg_path) as im:
            assert im.size == (400, 300)
            assert im.getexif().get(EXIF_TAG_ORIENTATION) == 1
        assert len(f["neighbors"]) <= 8
        nbr_map[idx] = {n["id"]: n["overlap"] for n in f["neighbors"]}
        for n in f["neighbors"]:
            assert 0.08 <= n["overlap"] <= 1.0

    # Symmetric neighbor invariant.
    for i, nbrs in nbr_map.items():
        for j, ov in nbrs.items():
            assert i in nbr_map[j]
            assert math.isclose(nbr_map[j][i], ov, abs_tol=1e-4)

    # Ground-truth quaternions are unit and R_W_from_C columns are orthonormal.
    r_dc = r_device_from_camera(90)
    for gf in gt["frames"]:
        q = gf["trueQuat"]
        norm = math.sqrt(q["w"] ** 2 + q["x"] ** 2 + q["y"] ** 2 + q["z"] ** 2)
        assert math.isclose(norm, 1.0, abs_tol=1e-7)
        r_wd = quat_to_mat3((q["w"], q["x"], q["y"], q["z"]))
        r_wc = r_wd @ r_dc
        assert np.allclose(r_wc.T @ r_wc, np.eye(3), atol=1e-7)
        assert math.isclose(float(np.linalg.det(r_wc)), 1.0, abs_tol=1e-7)


def test_missing_frames_and_bad_focal_scenarios(tmp_path: Path) -> None:
    intr = make_intrinsics(frame_width=400, sensor_orientation=90)

    out_miss = tmp_path / "miss"
    gt_miss = generate_synthetic_session(
        out_dir=out_miss,
        scenario="missing-frames",
        intrinsics=intr,
        world_width=1024,
        seed=5,
        drop_frame_count=SCENARIOS["missing-frames"].drop_frames,
    )
    sess_miss = json.loads((out_miss / "session.json").read_text(encoding="utf-8"))
    assert len(gt_miss["droppedOriginalIndices"]) == 3
    assert len(sess_miss["frames"]) == sess_miss["capture"]["plannedFrameCount"] - 3
    for idx, f in enumerate(sess_miss["frames"]):
        assert f["id"] == idx

    out_focal = tmp_path / "focal"
    gt_focal = generate_synthetic_session(
        out_dir=out_focal,
        scenario="bad-focal",
        intrinsics=intr,
        world_width=1024,
        seed=5,
        bad_focal=True,
    )
    sess_focal = json.loads((out_focal / "session.json").read_text(encoding="utf-8"))
    assert math.isclose(sess_focal["camera"]["fxPx"], gt_focal["trueFxPx"] * 1.08, rel_tol=1e-6)


def test_hdr_brackets_and_bright_sun_scenario(tmp_path: Path) -> None:
    intr = make_intrinsics(frame_width=400, sensor_orientation=90)
    out_hdr = tmp_path / "bright_sun_hdr"
    gt = generate_synthetic_session(
        out_dir=out_hdr,
        scenario="bright-sun",
        intrinsics=intr,
        world_width=1024,
        seed=42,
        hdr=True,
        bright_sun=True,
    )
    assert gt["hdr"] is True
    assert gt["brightSun"] is True

    sess = json.loads((out_hdr / "session.json").read_text(encoding="utf-8"))
    assert sess["capture"]["hdr"] is True
    assert len(sess["frames"]) >= 20

    max_clipped_zero_ev = 0.0
    for idx, f in enumerate(sess["frames"]):
        exp_files = f["exposureFiles"]
        assert isinstance(exp_files, list) and len(exp_files) == 2
        assert exp_files[0].endswith("_m2.jpg")
        assert exp_files[1].endswith("_p2.jpg")
        p0 = out_hdr / f["file"]
        pm2 = out_hdr / exp_files[0]
        pp2 = out_hdr / exp_files[1]
        assert p0.is_file() and pm2.is_file() and pp2.is_file()

        arr0 = np.asarray(Image.open(p0), dtype=np.uint8)
        arrm2 = np.asarray(Image.open(pm2), dtype=np.uint8)
        arrp2 = np.asarray(Image.open(pp2), dtype=np.uint8)
        assert float(np.mean(arrm2)) < float(np.mean(arr0)) < float(np.mean(arrp2))

        clipped_frac = float(np.mean(np.max(arr0, axis=-1) >= 254))
        max_clipped_zero_ev = max(max_clipped_zero_ev, clipped_frac)

    # At least one frame facing the 6 EV bright-sun patch must clip >= 8% of pixels at 0 EV.
    assert max_clipped_zero_ev >= 0.08

