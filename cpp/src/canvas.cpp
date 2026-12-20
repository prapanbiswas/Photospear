#include "spherecam/canvas.hpp"

#include <algorithm>
#include <cmath>

namespace spherecam {
namespace {

// Minimum vector norm before clamping direction projection cleanly to forward +z_V.
constexpr double kMinDirNorm = 1e-12;

}  // namespace

double wrapAzimuthPx(double px, int32_t canvasW) noexcept {
    if (canvasW <= 0) {
        return 0.0;
    }
    const double w = static_cast<double>(canvasW);
    double wrapped = std::fmod(px, w);
    if (wrapped < 0.0) {
        wrapped += w;
    }
    if (wrapped >= w) {
        wrapped -= w;
    }
    return wrapped;
}

double wrapDeltaPx(double curPx, double prevPx, int32_t canvasW) noexcept {
    if (canvasW <= 0) {
        return curPx - prevPx;
    }
    const double w = static_cast<double>(canvasW);
    const double halfW = 0.5 * w;
    double delta = std::fmod(curPx - prevPx, w);
    if (delta > halfW) {
        delta -= w;
    } else if (delta < -halfW) {
        delta += w;
    }
    return delta;
}

cv::Point2d dirToCanvas(const cv::Vec3d& dirCv, int32_t canvasW) noexcept {
    const double norm = cv::norm(dirCv);
    if (norm <= kMinDirNorm || canvasW <= 0) {
        return cv::Point2d(0.5 * static_cast<double>(canvasW), 0.25 * static_cast<double>(canvasW));
    }
    const double s = canvasScale(canvasW);
    const double halfW = 0.5 * static_cast<double>(canvasW);
    const double ny = std::clamp(dirCv[1] / norm, -1.0, 1.0);
    const double px = halfW + s * std::atan2(dirCv[0], dirCv[2]);
    const double py = s * (kEquirectPi - std::acos(ny));
    return cv::Point2d(px, py);
}

cv::Vec3d canvasToDir(double px, double py, int32_t canvasW) noexcept {
    if (canvasW <= 0) {
        return cv::Vec3d(0.0, 0.0, 1.0);
    }
    const double s = canvasScale(canvasW);
    const double halfW = 0.5 * static_cast<double>(canvasW);
    const double theta = (px - halfW) / s;
    const double phi = py / s;
    const double r = std::sin(phi);
    return cv::Vec3d(r * std::sin(theta), -std::cos(phi), r * std::cos(theta));
}

std::vector<WrappedSlice> splitRoiSlices(const FrameFootprint& fp, int32_t canvasW) {
    std::vector<WrappedSlice> slices;
    if (fp.width <= 0 || fp.height <= 0 || canvasW <= 0) {
        return slices;
    }

    if (fp.width >= canvasW) {
        // Pole frames (or full-width ROIs) map directly onto [0, canvasW).
        const int32_t clampedSrcX0 = std::clamp(-fp.x0, 0, fp.width - canvasW);
        slices.push_back(WrappedSlice{clampedSrcX0, 0, canvasW});
        return slices;
    }

    const int32_t xStart = fp.x0;
    const int32_t xEnd = fp.x0 + fp.width;
    if (xStart >= 0 && xEnd <= canvasW) {
        slices.push_back(WrappedSlice{0, xStart, fp.width});
        return slices;
    }

    if (xStart < 0) {
        const int32_t leftW = std::min(fp.width, -xStart);
        slices.push_back(WrappedSlice{0, canvasW + xStart, leftW});
        const int32_t remW = fp.width - leftW;
        if (remW > 0) {
            slices.push_back(WrappedSlice{leftW, 0, std::min(remW, canvasW)});
        }
        return slices;
    }

    // xEnd > canvasW (wraps across right edge back into [0, xEnd - canvasW)).
    const int32_t mainW = std::max(0, canvasW - xStart);
    if (mainW > 0) {
        slices.push_back(WrappedSlice{0, xStart, mainW});
    }
    const int32_t overflowW = std::min(fp.width - mainW, xEnd - canvasW);
    if (overflowW > 0) {
        slices.push_back(WrappedSlice{mainW, 0, overflowW});
    }
    return slices;
}

bool roisOverlapWrapAware(
    const FrameFootprint& a,
    const FrameFootprint& b,
    int32_t canvasW
) noexcept {
    if (a.width <= 0 || a.height <= 0 || b.width <= 0 || b.height <= 0 || canvasW <= 0) {
        return false;
    }
    const int32_t y0 = std::max(a.y0, b.y0);
    const int32_t y1 = std::min(a.y0 + a.height, b.y0 + b.height);
    if (y0 >= y1) {
        return false;
    }

    const int32_t shifts[3] = {-canvasW, 0, canvasW};
    for (int32_t shift : shifts) {
        const int32_t bx0 = b.x0 + shift;
        const int32_t bx1 = bx0 + b.width;
        if (std::max(a.x0, bx0) < std::min(a.x0 + a.width, bx1)) {
            return true;
        }
    }
    return false;
}

}  // namespace spherecam
