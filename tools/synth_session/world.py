"""Deterministic procedural 2:1 equirectangular world texture generator.

Generates an RGB8 equirectangular panorama containing:
- Smooth sky-to-horizon-to-ground gradient
- Latitude/longitude graticule every 30 degrees with degree labels
- ~400 multi-scale textured shapes/blobs for dense feature extraction
- Repetitive brick-wall patch near (lon=+60 deg, lat=-5 deg) for matching stress
- Deliberately featureless uniform sky cap around zenith (radius >= 25 deg)
- Embedded high-contrast calibration landmark target at (lon=0 deg, lat=0 deg)
"""

from __future__ import annotations

import math
from typing import Tuple

import numpy as np
from PIL import Image, ImageDraw, ImageFont

# Default equirectangular world width in pixels (2:1 aspect => 8192x4096).
DEFAULT_WORLD_WIDTH = 8192

# Angular spacing of latitude/longitude graticule lines in degrees.
GRATICULE_STEP_DEG = 30

# Number of random multi-scale textured feature blobs/rectangles across the sphere.
NUM_FEATURE_SHAPES = 400

# Radius in degrees from the north pole (+90 deg) kept deliberately featureless blue sky.
ZENITH_FEATURELESS_RADIUS_DEG = 25.0
ENLARGED_ZENITH_RADIUS_DEG = 35.0

# Landmark color placed cleanly at world center (V = (0, 0, 1), pixel (W/2, H/2)) for self-check.
LANDMARK_CENTER_RGB = (240, 64, 48)


def world_pixel_from_cv_dir(dx: float, dy: float, dz: float, width: int, height: int) -> Tuple[float, float]:
    """Maps unit CV world direction V=(x right, y down, z forward) to equirectangular pixel (px, py)
    per CONTRACT `frames`: px = W/2 + s*atan2(x, z), py = s*(pi - acos(y)).
    """
    norm = math.sqrt(dx * dx + dy * dy + dz * dz)
    if norm <= 1e-12:
        return width * 0.5, height * 0.5
    ux, uy, uz = dx / norm, max(-1.0, min(1.0, dy / norm)), dz / norm
    scale = width / (2.0 * math.pi)
    px = (width * 0.5 + scale * math.atan2(ux, uz)) % width
    py = scale * (math.pi - math.acos(uy))
    py = max(0.0, min(float(height - 1), py))
    return px, py


def _draw_textured_shapes(
    img: np.ndarray,
    rng: np.random.Generator,
    width: int,
    height: int,
    zenith_cutoff_row: int,
) -> None:
    """Paints ~400 textured polygons/blobs outside the zenith featureless sky cap."""
    h_scale = height / 4096.0
    for idx in range(NUM_FEATURE_SHAPES):
        # Keep blobs strictly below the zenith featureless cap.
        cy = int(rng.integers(max(zenith_cutoff_row + 4, int(0.08 * height)), int(0.97 * height)))
        cx = int(rng.integers(0, width))
        rx = max(6, int(rng.integers(18, 95) * h_scale))
        ry = max(6, int(rng.integers(16, 85) * h_scale))

        base_col = rng.integers(30, 235, size=3, dtype=np.int16)
        accent_col = rng.integers(25, 240, size=3, dtype=np.int16)

        y0 = max(zenith_cutoff_row, cy - ry)
        y1 = min(height, cy + ry)
        if y1 <= y0:
            continue

        yy, xx = np.mgrid[y0:y1, 0:1]
        # Build local patch with wraparound in X.
        xs = (np.arange(cx - rx, cx + rx) % width)
        patch_w = len(xs)
        patch_h = y1 - y0
        if patch_w <= 0 or patch_h <= 0:
            continue

        local_y = np.linspace(-1.0, 1.0, patch_h, dtype=np.float32)[:, None]
        local_x = np.linspace(-1.0, 1.0, patch_w, dtype=np.float32)[None, :]

        if idx % 3 == 0:
            mask = (local_x * local_x + local_y * local_y) <= 1.0
        elif idx % 3 == 1:
            mask = (np.abs(local_x) + np.abs(local_y)) <= 1.15
        else:
            mask = np.ones((patch_h, patch_w), dtype=bool)

        freq_x = float(rng.uniform(3.0, 9.0))
        freq_y = float(rng.uniform(3.0, 9.0))
        checker = ((np.sin(local_x * math.pi * freq_x) * np.sin(local_y * math.pi * freq_y)) > 0.0)
        tex = np.where(checker[..., None], base_col, accent_col).astype(np.uint8)

        # Fine deterministic grain inside blob for reliable SIFT/AKAZE corners.
        grain = rng.integers(-18, 19, size=(patch_h, patch_w, 1), dtype=np.int16)
        tex = np.clip(tex.astype(np.int16) + grain, 0, 255).astype(np.uint8)

        dest = img[y0:y1, xs]
        dest[mask] = tex[mask]
        img[y0:y1, xs] = dest


def _draw_brick_patch(img: np.ndarray, width: int, height: int) -> None:
    """Places a repetitive brick-wall patch near lon=+60 deg, lat=-5 deg."""
    # lon=+60 deg corresponds to x = W/2 + 60/360 * W = (2/3) * W.
    cx = int(round(width * (2.0 / 3.0)))
    cy = int(round(height * 0.53))
    pw = max(32, int(round(width * 0.09)))
    ph = max(24, int(round(height * 0.11)))

    x0 = max(0, cx - pw // 2)
    x1 = min(width, cx + pw // 2)
    y0 = max(0, cy - ph // 2)
    y1 = min(height, cy + ph // 2)

    brick_h = max(4, ph // 10)
    brick_w = max(8, pw // 8)
    mortar_t = max(1, brick_h // 6)

    yy = np.arange(y0, y1)[:, None] - y0
    row_idx = yy // brick_h
    xx = np.arange(x0, x1)[None, :] - x0 + ((row_idx % 2) * (brick_w // 2))

    is_mortar = ((yy % brick_h) < mortar_t) | ((xx % brick_w) < mortar_t)
    brick_col = np.array([156, 68, 52], dtype=np.uint8)
    mortar_col = np.array([210, 206, 198], dtype=np.uint8)
    patch = np.where(is_mortar[..., None], mortar_col, brick_col)
    img[y0:y1, x0:x1] = patch


def generate_world(
    width: int = DEFAULT_WORLD_WIDTH,
    seed: int = 42,
    enlarged_zenith: bool = False,
) -> np.ndarray:
    """Generates an RGB uint8 equirectangular world array of shape (height, width, 3)."""
    if width < 64 or width % 2 != 0:
        raise ValueError(f"world width must be even and >= 64, got {width}")
    height = width // 2
    rng = np.random.default_rng(seed)

    # 1. Base vertical sky/horizon/ground gradient: lat in [+90 (top) .. -90 (bottom)].
    v_norm = np.linspace(0.0, 1.0, height, dtype=np.float32)[:, None]  # 0=zenith, 0.5=horizon, 1=nadir
    sky_mask = v_norm <= 0.5

    # Sky: deep zenith blue (46, 108, 204) -> pale horizon cyan-white (202, 224, 244).
    t_sky = np.clip(v_norm / 0.5, 0.0, 1.0)
    sky_rgb = (
        np.array([46.0, 108.0, 204.0], dtype=np.float32) * (1.0 - t_sky[..., None])
        + np.array([202.0, 224.0, 244.0], dtype=np.float32) * t_sky[..., None]
    )
    # Ground: warm terracotta-olive near horizon -> rich earth near nadir.
    t_gnd = np.clip((v_norm - 0.5) / 0.5, 0.0, 1.0)
    gnd_rgb = (
        np.array([164.0, 148.0, 112.0], dtype=np.float32) * (1.0 - t_gnd[..., None])
        + np.array([62.0, 82.0, 52.0], dtype=np.float32) * t_gnd[..., None]
    )
    col_1d = np.where(sky_mask[..., None], sky_rgb, gnd_rgb)
    # Add gentle horizontal sunset warmth wave along longitude so sky/horizon vary smoothly.
    lon_rad = np.linspace(-math.pi, math.pi, width, endpoint=False, dtype=np.float32)[None, :, None]
    wave = (14.0 * np.cos(lon_rad)).astype(np.float32)
    world = np.clip(np.broadcast_to(col_1d, (height, width, 3)) + wave, 0, 255).astype(np.uint8)
    world = world.copy()

    # 2. Multi-scale blobs + repetitive brick patch outside featureless zenith sky cap.
    zenith_radius = ENLARGED_ZENITH_RADIUS_DEG if enlarged_zenith else ZENITH_FEATURELESS_RADIUS_DEG
    zenith_cutoff_row = int(round((zenith_radius / 180.0) * height))
    _draw_textured_shapes(world, rng, width, height, zenith_cutoff_row)
    _draw_brick_patch(world, width, height)

    # 3. Latitude / longitude graticule every 30 deg with labels (strictly outside featureless zenith cap).
    pil_img = Image.fromarray(world, mode="RGB")
    draw = ImageDraw.Draw(pil_img)
    font = ImageFont.load_default()
    line_thickness = max(1, width // 2048)

    for lat in range(-60, 61, GRATICULE_STEP_DEG):
        y = int(round(((90.0 - lat) / 180.0) * (height - 1)))
        col = (245, 245, 245) if lat == 0 else (180, 200, 220)
        draw.line([(0, y), (width - 1, y)], fill=col, width=line_thickness)

    for lon in range(-180, 180, GRATICULE_STEP_DEG):
        x = int(round(((lon + 180.0) / 360.0) * width)) % width
        draw.line([(x, zenith_cutoff_row), (x, height - 1)], fill=(195, 210, 225), width=line_thickness)
        for lat in (-30, 0, 30):
            y = int(round(((90.0 - lat) / 180.0) * (height - 1)))
            label = f"{lon:+d},{lat:+d}"
            draw.rectangle([x + 3, y + 3, x + 58, y + 16], fill=(24, 30, 42))
            draw.text((x + 5, y + 4), label, fill=(245, 245, 220), font=font)

    # 4. Prominent target cross/disc landmark at exact canvas center (V=(0,0,1) => lon=0, lat=0)
    # plus secondary landmark at east horizon (V=(1,0,0) => lon=+90, lat=0) for self-check assertions.
    r_mark = max(10, width // 180)
    cx0, cy0 = width // 2, height // 2
    draw.ellipse([cx0 - r_mark, cy0 - r_mark, cx0 + r_mark, cy0 + r_mark], fill=LANDMARK_CENTER_RGB, outline=(255, 255, 255), width=2)
    cx_east = (width * 3) // 4
    draw.ellipse([cx_east - r_mark, cy0 - r_mark, cx_east + r_mark, cy0 + r_mark], fill=(40, 220, 120), outline=(255, 255, 255), width=2)

    # Re-enforce the smooth featureless sky cap around zenith (radius >= zenith_radius deg from +90 deg)
    # so zero graticule lines or blobs enter it.
    world = np.asarray(pil_img, dtype=np.uint8).copy()
    sky_cap = np.clip(col_1d[:zenith_cutoff_row, :, :], 0, 255).astype(np.uint8)
    world[:zenith_cutoff_row, :, :] = np.broadcast_to(sky_cap, (zenith_cutoff_row, width, 3))
    return world


def generate_bright_sun_hdr_world(
    width: int = DEFAULT_WORLD_WIDTH,
    seed: int = 42,
    enlarged_zenith: bool = False,
) -> np.ndarray:
    """Generates a float32 HDR linear-light world with a bright solar region 6 EV above shadow base.

    Normal terrain keeps shadow tones (~10..20) while a textured solar disc/corona around
    (lon=+10 deg, lat=+12 deg) rises to 64x (6 EV, ~480..840) so 0 EV clips to 255 while
    -2 EV (0.25x gain) preserves rich unsaturated detail (~120..210).
    """
    base_u8 = generate_world(width=width, seed=seed, enlarged_zenith=enlarged_zenith)
    hdr = base_u8.astype(np.float32)

    height = width // 2
    # Deepen lower-hemisphere shadow regions slightly so +2 EV bracket meaningfully lifts detail.
    lat_deg = 90.0 - (np.arange(height, dtype=np.float32) + 0.5) * (180.0 / float(height))
    lon_deg = (np.arange(width, dtype=np.float32) + 0.5) * (360.0 / float(width)) - 180.0

    ground_shadow = np.where(lat_deg < -15.0, 0.35, 1.0).astype(np.float32)[:, None, None]
    hdr *= ground_shadow

    # Bright solar region centered at (lon=+10 deg, lat=+12 deg), angular radius 14 deg (~17% of frame 0).
    sun_lon = 10.0
    sun_lat = 12.0
    sun_radius_deg = 14.0
    cos_lat = math.cos(math.radians(sun_lat))
    dlon = ((lon_deg[None, :] - sun_lon + 180.0) % 360.0 - 180.0) * cos_lat
    dlat = lat_deg[:, None] - sun_lat
    dist_deg = np.sqrt(dlon * dlon + dlat * dlat)

    in_sun = dist_deg <= sun_radius_deg
    theta = np.arctan2(dlat, dlon)
    # High-contrast radial rays + rings (range ~480..840 in [0..255] units => 6 EV above ~10..13 shadow).
    modulation = 1.0 + 0.25 * np.cos(10.0 * theta) * np.sin((dist_deg / sun_radius_deg) * math.pi)
    radial_falloff = 1.0 - 0.32 * (dist_deg / sun_radius_deg)
    sun_intensity = 720.0 * np.maximum(0.65, radial_falloff * modulation)

    sun_rgb = np.stack(
        [
            sun_intensity * 1.02,
            sun_intensity * 0.96,
            sun_intensity * 0.86,
        ],
        axis=-1,
    ).astype(np.float32)

    hdr = np.where(in_sun[..., None], sun_rgb, hdr)
    return hdr

