#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <string>

#include "spherecam/util.hpp"

namespace spherecam {

// Minimum source angular resolution multiplier over canvas angular resolution (Requirement 2).
inline constexpr double kMinSourceResolutionRatio = 1.2;

// Supported libjpeg-turbo IDCT scale denominators (scale_num = 1).
inline constexpr int32_t kMaxJpegScaleDenom = 8;

struct DecodedJpegRegion {
    cv::Mat bgr8;          // CV_8UC3 decoded crop
    cv::Rect scaledRect;   // Exact rectangle inside scaledFullSize (scaledFullW x scaledFullH)
    cv::Size fullSize;     // Full-resolution JPEG dimensions
    cv::Size scaledFullSize; // Full-frame dimensions at 1/scaleDenom
    int32_t scaleDenom = 1;
    double linearScaleX = 1.0;
    double linearScaleY = 1.0;
};

// Selects the largest JPEG IDCT scale denominator in {8, 4, 2, 1} such that the decoded
// source angular resolution (px/deg) remains >= 1.2x the equirectangular canvas resolution.
int32_t chooseScaleDenom(
    int32_t canvasWidth,
    int32_t frameWidthPx,
    double frameHFovDeg
) noexcept;

// Computes horizontal field of view in degrees from image width and focal length in pixels.
double computeHFovDeg(int32_t frameWidthPx, double focalFullPx) noexcept;

// Decodes rectFullRes from path at scaleDenom in {1, 2, 4, 8} directly via libjpeg-turbo,
// using DCT scaling plus jpeg_crop_scanline / jpeg_skip_scanlines so only the requested
// region is held in RAM. Returns IO_ERROR on corrupt or unreadable JPEGs.
Result<cv::Mat> decodeRegion(
    const std::string& path,
    const cv::Rect& rectFullRes,
    int32_t scaleDenom = 1
);

// Same as decodeRegion, also returning the exact scaled crop coordinates and scaled dimensions.
Result<DecodedJpegRegion> decodeRegionWithMeta(
    const std::string& path,
    const cv::Rect& rectFullRes,
    int32_t scaleDenom = 1
);

}  // namespace spherecam
