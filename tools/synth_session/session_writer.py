"""Writes CONTRACT-compliant session.json, EXIF-1 JPEG frames, and ground_truth.json."""

from __future__ import annotations

import json
import math
import os
from collections import deque
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
from PIL import Image

from camera import (
    CameraIntrinsics,
    M_CV_FROM_IMU,
    PlannedNode,
    add_pose_noise_and_drift,
    mat3_to_quat,
    plan_grid,
    r_device_from_camera,
    r_world_from_device_for_pose,
    render_frame,
    symmetric_overlap,
)
from world import DEFAULT_WORLD_WIDTH, generate_bright_sun_hdr_world, generate_world

# CONTRACT `session_json` neighbor constraints.
MIN_NEIGHBOR_OVERLAP = 0.08
MAX_NEIGHBORS_PER_FRAME = 8
QUICK_REJECT_FOV_MULTIPLIER = 1.1

# JPEG EXIF tag id for Orientation (ITU-T T.81 / TIFF 6.0): value 1 = upright sensor pixels.
EXIF_TAG_ORIENTATION = 0x0112

# Bad-focal stress scenario multiplier (+8% focal error written only into session.json).
BAD_FOCAL_MULTIPLIER = 1.08

# Synthetic exposure timing & timestamp increments (8 ms exposure, 1 s spacing).
SYNTH_EXPOSURE_NS = 8_000_000
SYNTH_TIMESTAMP_START_NS = 100_000_000
SYNTH_TIMESTAMP_STEP_NS = 1_000_000_000

# Synthetic HDR bracket relative gains for -2 EV / 0 EV / +2 EV shots.
HDR_M2_GAIN = 0.25
HDR_ZERO_GAIN = 1.0
HDR_P2_GAIN = 4.0


def _basis_from_r_wd(r_wd: np.ndarray) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Extracts (right, up, forward=-z_D) from R_W_from_D matching Kotlin CameraBasis.fromQuaternion."""
    right = r_wd[:, 0]
    up = r_wd[:, 1]
    forward = -r_wd[:, 2]
    return right, up, forward


def _angle_between(a: np.ndarray, b: np.ndarray) -> float:
    dot_v = max(-1.0, min(1.0, float(np.dot(a, b))))
    return math.acos(dot_v)


def _label_components(adj: List[Dict[int, float]]) -> List[int]:
    n = len(adj)
    comp = [-1] * n
    cid = 0
    for start in range(n):
        if comp[start] != -1:
            continue
        comp[start] = cid
        q: deque[int] = deque([start])
        while q:
            u = q.popleft()
            for v in adj[u].keys():
                if comp[v] == -1:
                    comp[v] = cid
                    q.append(v)
        cid += 1
    return comp


def _is_reachable(adj: List[Dict[int, float]], src: int, dst: int) -> bool:
    visited = [False] * len(adj)
    visited[src] = True
    q: deque[int] = deque([src])
    while q:
        u = q.popleft()
        if u == dst:
            return True
        for v in adj[u].keys():
            if not visited[v]:
                visited[v] = True
                q.append(v)
    return False


def build_symmetric_neighbors(
    bases: Sequence[Tuple[np.ndarray, np.ndarray, np.ndarray]],
    h_fov_deg: float,
    v_fov_deg: float,
    min_overlap: float = MIN_NEIGHBOR_OVERLAP,
    max_neighbors: int = MAX_NEIGHBORS_PER_FRAME,
) -> List[List[Dict[str, Any]]]:
    """Python port of Kotlin Adjacency.buildNeighbors producing symmetric <=8 lists."""
    n = len(bases)
    if n <= 1:
        return [[] for _ in range(n)]

    max_reject_rad = QUICK_REJECT_FOV_MULTIPLIER * max(h_fov_deg, v_fov_deg) * math.pi / 180.0
    cache: Dict[Tuple[int, int], float] = {}

    def pair_overlap(i: int, j: int) -> float:
        key = (min(i, j), max(i, j))
        if key not in cache:
            cache[key] = symmetric_overlap(bases[i], bases[j], h_fov_deg, v_fov_deg)
        return cache[key]

    directed_top: List[List[Tuple[int, float]]] = [[] for _ in range(n)]
    for i in range(n):
        cands: List[Tuple[int, float]] = []
        for j in range(n):
            if i == j:
                continue
            if _angle_between(bases[i][2], bases[j][2]) > max_reject_rad:
                continue
            ov = pair_overlap(i, j)
            if ov >= min_overlap:
                cands.append((j, ov))
        cands.sort(key=lambda item: (-item[1], item[0]))
        directed_top[i] = cands[:max_neighbors]

    adj: List[Dict[int, float]] = [{} for _ in range(n)]
    for i in range(n):
        for j, ov in directed_top[i]:
            adj[i][j] = ov
            adj[j][i] = ov

    while True:
        overfull = next((i for i in range(n) if len(adj[i]) > max_neighbors), None)
        if overfull is None:
            break
        cands = sorted(adj[overfull].items(), key=lambda kv: (kv[1], -kv[0]))
        removed = False
        for other, ov in cands:
            del adj[overfull][other]
            del adj[other][overfull]
            if _is_reachable(adj, overfull, other):
                removed = True
                break
            adj[overfull][other] = ov
            adj[other][overfull] = ov
        if not removed:
            break

    comp = _label_components(adj)
    while len(set(comp)) > 1:
        best_pair: Optional[Tuple[int, int, float, float]] = None
        for u in range(n):
            for v in range(u + 1, n):
                if comp[u] == comp[v]:
                    continue
                ov = pair_overlap(u, v)
                ang = _angle_between(bases[u][2], bases[v][2])
                if (
                    best_pair is None
                    or ov > best_pair[2] + 1e-9
                    or (abs(ov - best_pair[2]) <= 1e-9 and ang < best_pair[3])
                ):
                    best_pair = (u, v, ov, ang)
        if best_pair is None:
            break
        u, v, ov, _ = best_pair
        clamped_ov = max(min_overlap, ov)
        adj[u][v] = clamped_ov
        adj[v][u] = clamped_ov
        comp = _label_components(adj)

    out: List[List[Dict[str, Any]]] = []
    for m in adj:
        items = [{"id": fid, "overlap": round(ov, 4)} for fid, ov in m.items()]
        items.sort(key=lambda d: (-d["overlap"], d["id"]))
        out.append(items)
    return out


def _write_json_atomic(path: Path, payload: Dict[str, Any]) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(payload, fh, indent=2)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def _save_jpeg_exif1(path: Path, rgb: np.ndarray, quality: int = 95) -> None:
    img = Image.fromarray(rgb, mode="RGB")
    exif = Image.Exif()
    exif[EXIF_TAG_ORIENTATION] = 1
    tmp = path.with_suffix(path.suffix + ".tmp")
    img.save(tmp, format="JPEG", quality=quality, exif=exif.tobytes())
    with open(tmp, "rb") as fh:
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def generate_synthetic_session(
    out_dir: Path,
    scenario: str,
    intrinsics: CameraIntrinsics,
    world_width: int = DEFAULT_WORLD_WIDTH,
    seed: int = 42,
    start_heading_deg: float = 0.0,
    overlap_target: float = 0.30,
    imu_noise_deg: float = 0.0,
    drift_deg: float = 0.0,
    exposure_jitter: float = 0.0,
    vignette_strength: float = 0.0,
    drop_frame_count: int = 0,
    bad_focal: bool = False,
    enlarged_zenith: bool = False,
    jpeg_quality: int = 95,
    hdr: bool = False,
    bright_sun: bool = False,
) -> Dict[str, Any]:
    """Generates a complete synthetic session folder with world PNG, frames, session.json, and ground_truth.json."""
    out_dir = Path(out_dir)
    frames_dir = out_dir / "frames"
    frames_dir.mkdir(parents=True, exist_ok=True)

    rng = np.random.default_rng(seed)
    if bright_sun:
        world_rgb = generate_bright_sun_hdr_world(
            width=world_width, seed=seed, enlarged_zenith=enlarged_zenith
        )
        world_u8 = np.clip(world_rgb + 0.5, 0.0, 255.0).astype(np.uint8)
    else:
        world_rgb = generate_world(width=world_width, seed=seed, enlarged_zenith=enlarged_zenith)
        world_u8 = world_rgb
    world_path = out_dir / "ground_truth_world.png"
    Image.fromarray(world_u8, mode="RGB").save(world_path, format="PNG")

    planned_nodes: List[PlannedNode] = plan_grid(
        intrinsics.portrait_hfov_deg,
        intrinsics.portrait_vfov_deg,
        overlap_target,
    )

    drop_indices: set[int] = set()
    if drop_frame_count > 0 and len(planned_nodes) > drop_frame_count + 3:
        # Keep index 0 and poles when possible so connectivity remains well-defined.
        candidates = [i for i in range(1, len(planned_nodes) - 2)]
        chosen = rng.choice(candidates, size=drop_frame_count, replace=False)
        drop_indices = {int(c) for c in chosen}

    kept_nodes = [n for n in planned_nodes if n.id not in drop_indices]
    n_kept = len(kept_nodes)

    reported_fx = intrinsics.fx * (BAD_FOCAL_MULTIPLIER if bad_focal else 1.0)
    reported_fy = intrinsics.fy * (BAD_FOCAL_MULTIPLIER if bad_focal else 1.0)

    noisy_bases: List[Tuple[np.ndarray, np.ndarray, np.ndarray]] = []
    frame_records: List[Dict[str, Any]] = []
    gt_frames: List[Dict[str, Any]] = []

    r_dc = r_device_from_camera(intrinsics.sensor_orientation)

    for new_idx, node in enumerate(kept_nodes):
        world_yaw = (start_heading_deg + node.yaw_deg) % 360.0
        true_r_wd = r_world_from_device_for_pose(world_yaw, node.pitch_deg)
        true_r_vc = M_CV_FROM_IMU @ (true_r_wd @ r_dc)
        true_quat = mat3_to_quat(true_r_wd)

        frac = new_idx / float(max(1, n_kept - 1))
        step_drift_deg = drift_deg * frac
        noisy_r_wd = add_pose_noise_and_drift(true_r_wd, rng, imu_noise_deg, step_drift_deg)
        noisy_quat = mat3_to_quat(noisy_r_wd)
        noisy_bases.append(_basis_from_r_wd(noisy_r_wd))

        gain = 1.0
        if exposure_jitter > 0.0:
            gain = float(rng.uniform(1.0 - exposure_jitter, 1.0 + exposure_jitter))

        rgb = render_frame(
            world_rgb,
            true_r_wd,
            intrinsics,
            exposure_gain=gain * HDR_ZERO_GAIN,
            vignette_strength=vignette_strength,
        )
        rel_file = f"frames/f{new_idx:03d}.jpg"
        _save_jpeg_exif1(out_dir / rel_file, rgb, quality=jpeg_quality)

        exposure_files: Optional[List[str]] = None
        if hdr:
            rel_m2 = f"frames/f{new_idx:03d}_m2.jpg"
            rel_p2 = f"frames/f{new_idx:03d}_p2.jpg"
            rgb_m2 = render_frame(
                world_rgb,
                true_r_wd,
                intrinsics,
                exposure_gain=gain * HDR_M2_GAIN,
                vignette_strength=vignette_strength,
            )
            rgb_p2 = render_frame(
                world_rgb,
                true_r_wd,
                intrinsics,
                exposure_gain=gain * HDR_P2_GAIN,
                vignette_strength=vignette_strength,
            )
            _save_jpeg_exif1(out_dir / rel_m2, rgb_m2, quality=jpeg_quality)
            _save_jpeg_exif1(out_dir / rel_p2, rgb_p2, quality=jpeg_quality)
            exposure_files = [rel_m2, rel_p2]

        frame_records.append(
            {
                "id": new_idx,
                "nodeId": node.node_id,
                "ring": node.ring,
                "index": node.index,
                "plannedYawDeg": round(node.yaw_deg, 4),
                "plannedPitchDeg": round(node.pitch_deg, 4),
                "file": rel_file,
                "exposureFiles": exposure_files,
                "quat": {
                    "w": round(noisy_quat[0], 8),
                    "x": round(noisy_quat[1], 8),
                    "y": round(noisy_quat[2], 8),
                    "z": round(noisy_quat[3], 8),
                },
                "capturedAtElapsedNs": SYNTH_TIMESTAMP_START_NS + new_idx * SYNTH_TIMESTAMP_STEP_NS,
                "exposureTimeNs": int(round(SYNTH_EXPOSURE_NS * gain)),
                "iso": 100,
                "focusDistanceDiopters": 0.0,
                "neighbors": [],
            }
        )

        gt_frames.append(
            {
                "id": new_idx,
                "plannedNodeId": node.node_id,
                "plannedYawDeg": node.yaw_deg,
                "plannedPitchDeg": node.pitch_deg,
                "worldHeadingDeg": world_yaw,
                "exposureGain": gain,
                "trueQuat": {
                    "w": true_quat[0],
                    "x": true_quat[1],
                    "y": true_quat[2],
                    "z": true_quat[3],
                },
                "trueRCv": [[float(true_r_vc[r, c]) for c in range(3)] for r in range(3)],
            }
        )

    neighbors_list = build_symmetric_neighbors(
        noisy_bases,
        intrinsics.portrait_hfov_deg,
        intrinsics.portrait_vfov_deg,
    )
    for idx, nbrs in enumerate(neighbors_list):
        frame_records[idx]["neighbors"] = nbrs

    session_id = f"synth_{scenario}_s{seed}_{intrinsics.width}"
    session_json: Dict[str, Any] = {
        "schemaVersion": 1,
        "sessionId": session_id,
        "createdAtEpochMs": 1795000000000,
        "appVersion": "1.0.0",
        "status": "CAPTURED",
        "device": {
            "manufacturer": "SphereCamSynth",
            "model": "VirtualCamera2",
            "androidSdk": 34,
        },
        "camera": {
            "cameraId": "0",
            "sensorOrientation": intrinsics.sensor_orientation,
            "imageWidth": intrinsics.width,
            "imageHeight": intrinsics.height,
            "fxPx": reported_fx,
            "fyPx": reported_fy,
            "cxPx": intrinsics.cx,
            "cyPx": intrinsics.cy,
            "intrinsicsSource": "LENS_INTRINSIC_CALIBRATION",
            "hfovDeg": round(intrinsics.hfov_deg, 4),
            "vfovDeg": round(intrinsics.vfov_deg, 4),
        },
        "imu": {
            "sensorType": "GAME_ROTATION_VECTOR",
            "worldFrame": "GAME",
            "gyroTrustworthy": True,
        },
        "capture": {
            "awbLocked": True,
            "hdr": bool(hdr),
            "jpegQuality": jpeg_quality,
            "keepRawFrames": True,
            "overlapTarget": overlap_target,
            "gridVersion": 1,
            "portraitHFovDeg": round(intrinsics.portrait_hfov_deg, 4),
            "portraitVFovDeg": round(intrinsics.portrait_vfov_deg, 4),
            "startHeadingDeg": start_heading_deg,
            "plannedFrameCount": len(planned_nodes),
        },
        "frames": frame_records,
        "output": None,
    }
    _write_json_atomic(out_dir / "session.json", session_json)

    ground_truth_json: Dict[str, Any] = {
        "schemaVersion": 1,
        "sessionId": session_id,
        "scenario": scenario,
        "seed": seed,
        "worldImagePath": world_path.name,
        "worldWidth": world_width,
        "worldHeight": world_width // 2,
        "sensorOrientation": intrinsics.sensor_orientation,
        "trueFxPx": intrinsics.fx,
        "trueFyPx": intrinsics.fy,
        "trueCxPx": intrinsics.cx,
        "trueCyPx": intrinsics.cy,
        "startHeadingDeg": start_heading_deg,
        "imuNoiseDeg": imu_noise_deg,
        "driftDeg": drift_deg,
        "exposureJitter": exposure_jitter,
        "vignetteStrength": vignette_strength,
        "hdr": bool(hdr),
        "brightSun": bool(bright_sun),
        "droppedOriginalIndices": sorted(drop_indices),
        "frames": gt_frames,
    }
    _write_json_atomic(out_dir / "ground_truth.json", ground_truth_json)
    return ground_truth_json
