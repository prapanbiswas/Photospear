#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <vector>

namespace spherecam {

// Mathematical constant pi used for equirectangular spherical projection.
inline constexpr double kEquirectPi = 3.14159265358979323846;

// Unwrapped region of interest of one camera frame on an equirectangular canvas of width Wc.
// x0 may be negative or (x0 + width) may exceed Wc when a non-pole frame crosses the 0/360 seam.
struct FrameFootprint {
    int32_t x0 = 0;
    int32_t y0 = 0;
    int32_t width = 0;
    int32_t height = 0;
    bool isPoleFrame = false;
    bool wrapsLeft = false;   // x0 < 0
    bool wrapsRight = false;  // x0 + width > Wc
};

// Horizontal slice mapping [srcX0, srcX0 + width) inside a FrameFootprint onto canonical
// canvas columns [dstX0, dstX0 + width) inside [0, Wc).
struct WrappedSlice {
    int32_t srcX0 = 0;
    int32_t dstX0 = 0;
    int32_t width = 0;
};

// Equirectangular height is always strictly 2:1 (Wc / 2): CONTRACT `frames`.
inline constexpr int32_t canvasHeight(int32_t canvasW) noexcept {
    return canvasW / 2;
}

// Equirectangular pixel scale s = Wc / (2 * pi): CONTRACT `frames`.
inline double canvasScale(int32_t canvasW) noexcept {
    return static_cast<double>(canvasW) / (2.0 * kEquirectPi);
}

// Wraps an integer canvas column into [0, canvasW).
inline int32_t wrapColumn(int32_t px, int32_t canvasW) noexcept {
    if (canvasW <= 0) {
        return 0;
    }
    const int32_t mod = px % canvasW;
    return (mod < 0) ? (mod + canvasW) : mod;
}

// Wraps a continuous canvas x-coordinate into [0.0, canvasW).
double wrapAzimuthPx(double px, int32_t canvasW) noexcept;

// Shortest signed horizontal displacement from prevPx to curPx on a periodic canvas of width Wc,
// returning a value in [-Wc / 2, Wc / 2].
double wrapDeltaPx(double curPx, double prevPx, int32_t canvasW) noexcept;

// Projects a CV-world ray (x right, y down, z forward) onto equirectangular canvas coordinates:
// px = Wc / 2 + s * atan2(x, z), py = s * (pi - acos(clamp(y / |d|, -1, 1))).
cv::Point2d dirToCanvas(const cv::Vec3d& dirCv, int32_t canvasW) noexcept;

// Unprojects equirectangular canvas coordinates (px, py) to a unit CV-world direction vector.
cv::Vec3d canvasToDir(double px, double py, int32_t canvasW) noexcept;

// Splits an unwrapped FrameFootprint horizontally into 1 or 2 canonical slices inside [0, canvasW).
std::vector<WrappedSlice> splitRoiSlices(const FrameFootprint& fp, int32_t canvasW);

// Returns true iff two FrameFootprints overlap vertically and horizontally (considering 0/360 wrap).
bool roisOverlapWrapAware(
    const FrameFootprint& a,
    const FrameFootprint& b,
    int32_t canvasW
) noexcept;

}  // namespace spherecam
