"""Pinhole camera model, planned pose grid, and equirectangular world sampler.

All coordinate chains strictly follow CONTRACT `frames`:
- IMU world `W`: X east, Y north, Z up (right-handed).
- Portrait device `D`: x right, y top, z toward user; back camera looks along -z_D.
- Stored JPEG camera `C`: x right along image width, y down along image height, z forward.
- CV world `V`: x right, y down, z forward; `M = [[1,0,0],[0,0,-1],[0,1,0]]`.
- `R_W_from_C = R_W_from_D * R_D_from_C(sensorOrientation)`.
- Equirect canvas (Wc, Hc=Wc/2): px = Wc/2 + s*atan2(x_V, z_V), py = s*(pi - acos(y_V)).
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import List, Tuple

import numpy as np

# Default camera sensor dimensions & focal length matching CONTRACT `session_json` (Xiaomi 4000x3000).
DEFAULT_REF_WIDTH = 4000
DEFAULT_REF_HEIGHT = 3000
DEFAULT_REF_FX = 3080.0
DEFAULT_REF_FY = 3080.0
DEFAULT_SENSOR_ORIENTATION_DEG = 90

# Reference overlap grid resolution from CONTRACT planner & Kotlin Adjacency.kt.
OVERLAP_GRID_X = 24
OVERLAP_GRID_Y = 18
OVERLAP_DEFAULT = 0.30

# Matrix converting IMU world W -> CV world V per CONTRACT `frames` (`det = +1`).
M_CV_FROM_IMU = np.array(
    [
        [1.0, 0.0, 0.0],
        [0.0, 0.0, -1.0],
        [0.0, 1.0, 0.0],
    ],
    dtype=np.float64,
)


@dataclass(frozen=True)
class CameraIntrinsics:
    width: int
    height: int
    fx: float
    fy: float
    cx: float
    cy: float
    sensor_orientation: int = DEFAULT_SENSOR_ORIENTATION_DEG

    @property
    def hfov_deg(self) -> float:
        return math.degrees(2.0 * math.atan(self.width / (2.0 * self.fx)))

    @property
    def vfov_deg(self) -> float:
        return math.degrees(2.0 * math.atan(self.height / (2.0 * self.fy)))

    @property
    def portrait_hfov_deg(self) -> float:
        if self.sensor_orientation in (90, 270):
            return self.vfov_deg
        return self.hfov_deg

    @property
    def portrait_vfov_deg(self) -> float:
        if self.sensor_orientation in (90, 270):
            return self.hfov_deg
        return self.vfov_deg


def make_intrinsics(frame_width: int = DEFAULT_REF_WIDTH, sensor_orientation: int = 90) -> CameraIntrinsics:
    if frame_width < 64 or frame_width % 4 != 0:
        raise ValueError(f"frame_width must be >= 64 and divisible by 4, got {frame_width}")
    scale = frame_width / float(DEFAULT_REF_WIDTH)
    frame_height = int(round(DEFAULT_REF_HEIGHT * scale))
    return CameraIntrinsics(
        width=frame_width,
        height=frame_height,
        fx=DEFAULT_REF_FX * scale,
        fy=DEFAULT_REF_FY * scale,
        cx=frame_width * 0.5,
        cy=frame_height * 0.5,
        sensor_orientation=sensor_orientation,
    )


def r_device_from_camera(sensor_orientation: int) -> np.ndarray:
    """R_D_from_C(theta) = diag(1, -1, -1) * Rz(theta) per CONTRACT `frames`."""
    theta = math.radians(sensor_orientation)
    c = round(math.cos(theta), 12)
    s = round(math.sin(theta), 12)
    return np.array(
        [
            [c, -s, 0.0],
            [-s, -c, 0.0],
            [0.0, 0.0, -1.0],
        ],
        dtype=np.float64,
    )


def quat_to_mat3(q: Tuple[float, float, float, float]) -> np.ndarray:
    """Hamilton unit quaternion (w, x, y, z) -> 3x3 R_W_from_D per CONTRACT `frames`."""
    w, x, y, z = q
    norm = math.sqrt(w * w + x * x + y * y + z * z)
    if norm <= 1e-12:
        return np.eye(3, dtype=np.float64)
    w, x, y, z = w / norm, x / norm, y / norm, z / norm
    return np.array(
        [
            [1.0 - 2.0 * (y * y + z * z), 2.0 * (x * y - z * w), 2.0 * (x * z + y * w)],
            [2.0 * (x * y + z * w), 1.0 - 2.0 * (x * x + z * z), 2.0 * (y * z - x * w)],
            [2.0 * (x * z - y * w), 2.0 * (y * z + x * w), 1.0 - 2.0 * (x * x + y * y)],
        ],
        dtype=np.float64,
    )


def mat3_to_quat(m: np.ndarray) -> Tuple[float, float, float, float]:
    """Shepperd conversion from 3x3 proper orthogonal matrix to unit (w, x, y, z)."""
    trace = float(m[0, 0] + m[1, 1] + m[2, 2])
    if trace >= m[0, 0] and trace >= m[1, 1] and trace >= m[2, 2]:
        s = math.sqrt(max(0.0, trace + 1.0)) * 2.0
        w = 0.25 * s
        x = (m[2, 1] - m[1, 2]) / s
        y = (m[0, 2] - m[2, 0]) / s
        z = (m[1, 0] - m[0, 1]) / s
    elif m[0, 0] >= m[1, 1] and m[0, 0] >= m[2, 2]:
        s = math.sqrt(max(0.0, 1.0 + m[0, 0] - m[1, 1] - m[2, 2])) * 2.0
        w = (m[2, 1] - m[1, 2]) / s
        x = 0.25 * s
        y = (m[0, 1] + m[1, 0]) / s
        z = (m[0, 2] + m[2, 0]) / s
    elif m[1, 1] >= m[2, 2]:
        s = math.sqrt(max(0.0, 1.0 + m[1, 1] - m[0, 0] - m[2, 2])) * 2.0
        w = (m[0, 2] - m[2, 0]) / s
        x = (m[0, 1] + m[1, 0]) / s
        y = 0.25 * s
        z = (m[1, 2] + m[2, 1]) / s
    else:
        s = math.sqrt(max(0.0, 1.0 + m[2, 2] - m[0, 0] - m[1, 1])) * 2.0
        w = (m[1, 0] - m[0, 1]) / s
        x = (m[0, 2] + m[2, 0]) / s
        y = (m[1, 2] + m[2, 1]) / s
        z = 0.25 * s
    norm = math.sqrt(w * w + x * x + y * y + z * z)
    return (w / norm, x / norm, y / norm, z / norm)


def basis_from_yaw_pitch(yaw_deg: float, pitch_deg: float) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Reference planner basis(yaw, pitch) in IMU world W:
    x east, y north, z up; yaw clockwise from +Y north, pitch + up.
    """
    y = math.radians(yaw_deg)
    p = math.radians(pitch_deg)
    forward = np.array([math.sin(y) * math.cos(p), math.cos(y) * math.cos(p), math.sin(p)], dtype=np.float64)
    right = np.array([math.cos(y), -math.sin(y), 0.0], dtype=np.float64)
    up = np.cross(right, forward)
    return right, up, forward


def r_world_from_device_for_pose(yaw_deg: float, pitch_deg: float) -> np.ndarray:
    """Builds upright portrait device orientation R_W_from_D looking toward (yaw_deg, pitch_deg).

    Derivation (CONTRACT `frames`):
    - Back camera optical axis looks along -z_D => z_D = -forward.
    - Device natural portrait +x_D points right => x_D = right.
    - Device natural portrait +y_D points top of screen => y_D = up = right x forward.
    - Columns [x_D | y_D | z_D] form an orthonormal right-handed matrix R_W_from_D.
      For yaw=0, pitch=0: R_W_from_D = [[1,0,0],[0,0,-1],[0,1,0]] (exact contract fixture).
    """
    right, up, forward = basis_from_yaw_pitch(yaw_deg, pitch_deg)
    return np.column_stack((right, up, -forward))


def axis_angle_mat3(axis: np.ndarray, angle_rad: float) -> np.ndarray:
    """Rodrigues rotation matrix for a unit axis and angle in radians."""
    norm = float(np.linalg.norm(axis))
    if norm <= 1e-12 or abs(angle_rad) <= 1e-15:
        return np.eye(3, dtype=np.float64)
    u = axis / norm
    c = math.cos(angle_rad)
    s = math.sin(angle_rad)
    k = np.array([[0.0, -u[2], u[1]], [u[2], 0.0, -u[0]], [-u[1], u[0], 0.0]], dtype=np.float64)
    return np.eye(3, dtype=np.float64) + s * k + (1.0 - c) * (k @ k)


def add_pose_noise_and_drift(
    true_r_wd: np.ndarray,
    rng: np.random.Generator,
    imu_noise_deg: float,
    drift_yaw_deg: float,
) -> np.ndarray:
    """Applies slow yaw drift around IMU world +Z followed by zero-mean random 3D rotation noise."""
    noisy = true_r_wd
    if abs(drift_yaw_deg) > 0.0:
        # Clockwise heading drift around IMU +Z equals right-handed rotation by -drift_yaw_deg.
        r_drift = axis_angle_mat3(np.array([0.0, 0.0, 1.0]), -math.radians(drift_yaw_deg))
        noisy = r_drift @ noisy
    if imu_noise_deg > 0.0:
        axis = rng.normal(size=3)
        angle_rad = math.radians(float(rng.normal(0.0, imu_noise_deg)))
        r_jitter = axis_angle_mat3(axis, angle_rad)
        noisy = r_jitter @ noisy
    return noisy


def _inside_fov(ray: np.ndarray, b: Tuple[np.ndarray, np.ndarray, np.ndarray], th: float, tv: float) -> bool:
    r, u, f = b
    z = float(np.dot(ray, f))
    return z > 1e-9 and abs(float(np.dot(ray, r)) / z) <= th and abs(float(np.dot(ray, u)) / z) <= tv


def symmetric_overlap(
    b_a: Tuple[np.ndarray, np.ndarray, np.ndarray],
    b_b: Tuple[np.ndarray, np.ndarray, np.ndarray],
    h_deg: float,
    v_deg: float,
) -> float:
    th = math.tan(math.radians(h_deg) * 0.5)
    tv = math.tan(math.radians(v_deg) * 0.5)

    def one_way(src: Tuple[np.ndarray, np.ndarray, np.ndarray], dst: Tuple[np.ndarray, np.ndarray, np.ndarray]) -> float:
        hits = 0
        for i in range(OVERLAP_GRID_X):
            ax = -1.0 + 2.0 * (i + 0.5) / OVERLAP_GRID_X
            for j in range(OVERLAP_GRID_Y):
                by = -1.0 + 2.0 * (j + 0.5) / OVERLAP_GRID_Y
                ray = src[2] + ax * th * src[0] + by * tv * src[1]
                if _inside_fov(ray, dst, th, tv):
                    hits += 1
        return hits / float(OVERLAP_GRID_X * OVERLAP_GRID_Y)

    return 0.5 * (one_way(b_a, b_b) + one_way(b_b, b_a))


@dataclass(frozen=True)
class PlannedNode:
    id: int
    node_id: str
    ring: int
    index: int
    yaw_deg: float
    pitch_deg: float


def plan_grid(portrait_h_deg: float, portrait_v_deg: float, overlap_target: float = OVERLAP_DEFAULT) -> List[PlannedNode]:
    """1:1 port of the reference planner + GridPlanner.kt node ordering/naming."""
    step_v = portrait_v_deg * (1.0 - overlap_target)
    p_last = 90.0 - step_v
    n_up = max(1, math.ceil(p_last / step_v - 1e-9))
    ups = [p_last * k / float(n_up) for k in range(1, n_up + 1)]
    pitches = [-p for p in reversed(ups)] + [0.0] + ups
    h_idx = pitches.index(0.0)

    nodes: List[PlannedNode] = []
    next_id = 0
    for ri, pitch in enumerate(pitches):
        n_ring = 3
        while True:
            step = 360.0 / n_ring
            if symmetric_overlap(basis_from_yaw_pitch(0.0, pitch), basis_from_yaw_pitch(step, pitch), portrait_h_deg, portrait_v_deg) >= overlap_target:
                break
            n_ring += 1
        off = (360.0 / n_ring / 2.0) if ((ri - h_idx) % 2 != 0) else 0.0
        for k in range(n_ring):
            yaw = (k * 360.0 / n_ring + off) % 360.0
            nodes.append(PlannedNode(next_id, f"r{ri}c{k}", ri, k, yaw, pitch))
            next_id += 1

    zenith_ring = len(pitches)
    nodes.append(PlannedNode(next_id, f"r{zenith_ring}c0", zenith_ring, 0, 0.0, 90.0))
    next_id += 1
    nodes.append(PlannedNode(next_id, "r-1c0", -1, 0, 0.0, -90.0))
    return nodes


def render_frame(
    world_rgb: np.ndarray,
    r_w_from_d: np.ndarray,
    intrinsics: CameraIntrinsics,
    exposure_gain: float = 1.0,
    vignette_strength: float = 0.0,
) -> np.ndarray:
    """Renders one sensor-layout BGR/RGB uint8 frame from equirectangular world_rgb via pinhole ray casting."""
    w_h, w_w, _ = world_rgb.shape
    f_w, f_h = intrinsics.width, intrinsics.height

    r_w_from_c = r_w_from_d @ r_device_from_camera(intrinsics.sensor_orientation)
    r_v_from_c = M_CV_FROM_IMU @ r_w_from_c

    u = np.arange(f_w, dtype=np.float32) - np.float32(intrinsics.cx)
    v = np.arange(f_h, dtype=np.float32) - np.float32(intrinsics.cy)
    uu, vv = np.meshgrid(u / np.float32(intrinsics.fx), v / np.float32(intrinsics.fy))

    # Camera rays d_C = (u/fx, v/fy, 1); map into CV world V via R_V_from_C.
    r00, r01, r02 = np.float32(r_v_from_c[0, 0]), np.float32(r_v_from_c[0, 1]), np.float32(r_v_from_c[0, 2])
    r10, r11, r12 = np.float32(r_v_from_c[1, 0]), np.float32(r_v_from_c[1, 1]), np.float32(r_v_from_c[1, 2])
    r20, r21, r22 = np.float32(r_v_from_c[2, 0]), np.float32(r_v_from_c[2, 1]), np.float32(r_v_from_c[2, 2])

    dx = r00 * uu + r01 * vv + r02
    dy = r10 * uu + r11 * vv + r12
    dz = r20 * uu + r21 * vv + r22
    inv_norm = 1.0 / np.sqrt(dx * dx + dy * dy + dz * dz)
    ny = np.clip(dy * inv_norm, -1.0, 1.0)

    scale = np.float32(w_w / (2.0 * math.pi))
    px = np.mod(np.float32(w_w * 0.5) + scale * np.arctan2(dx, dz), np.float32(w_w))
    py = np.clip(scale * (np.float32(math.pi) - np.arccos(ny)), 0.0, np.float32(w_h - 1.0001))

    # Bilinear interpolation over equirectangular world (horizontal wrap modulo w_w, vertical clamp).
    x0 = np.floor(px).astype(np.int32) % w_w
    y0 = np.floor(py).astype(np.int32)
    fx = (px - np.floor(px))[..., None]
    fy = (py - y0)[..., None]
    x1 = (x0 + 1) % w_w
    y1 = np.minimum(y0 + 1, w_h - 1)

    c00 = world_rgb[y0, x0].astype(np.float32)
    c10 = world_rgb[y0, x1].astype(np.float32)
    c01 = world_rgb[y1, x0].astype(np.float32)
    c11 = world_rgb[y1, x1].astype(np.float32)

    sampled = (
        c00 * (1.0 - fx) * (1.0 - fy)
        + c10 * fx * (1.0 - fy)
        + c01 * (1.0 - fx) * fy
        + c11 * fx * fy
    )

    if vignette_strength > 0.0:
        max_r2 = np.float32((f_w * 0.5) ** 2 + (f_h * 0.5) ** 2)
        ru = (np.arange(f_w, dtype=np.float32) - np.float32(f_w * 0.5))[None, :]
        rv = (np.arange(f_h, dtype=np.float32) - np.float32(f_h * 0.5))[:, None]
        vign = 1.0 - np.float32(vignette_strength) * ((ru * ru + rv * rv) / max_r2)
        sampled *= vign[..., None]

    if exposure_gain != 1.0:
        sampled *= np.float32(exposure_gain)

    return np.clip(sampled + 0.5, 0.0, 255.0).astype(np.uint8)
