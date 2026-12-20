#pragma once

#include <opencv2/core.hpp>
#include <opencv2/stitching/detail/camera.hpp>

#include <array>
#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/canvas.hpp"
#include "spherecam/compose.hpp"
#include "spherecam/gain.hpp"
#include "spherecam/tiles.hpp"
#include "spherecam/util.hpp"

namespace spherecam {
namespace detail {

// Full-res padding (pixels) added around projected tile-frame intersection bounding boxes.
inline constexpr int32_t kSourceBboxBasePadPx = 4;

// Sampling grid counts when projecting an unwrapped canvas intersection rect to source pixels.
inline constexpr int32_t kSourceBboxEdgeSamples = 128;
inline constexpr int32_t kSourceBboxInteriorGrid = 24;

// Minimum valid byte size check for a completed raw RGB8 tile file.
int64_t expectedTileByteSize(const BlendTile& tile) noexcept;
bool isTileFileComplete(const std::string& path, const BlendTile& tile) noexcept;

// Removes leftover temporary tile files (*.tmp.*) without deleting valid completed tiles.
void cleanupStaleTileTemps(const std::string& tilesDir) noexcept;

// Returns <workDir>/blend.json.
std::string blendSummaryPath(const std::string& workDir);

// Atomically writes and loads <workDir>/blend.json summary metrics.
Status saveBlendSummary(const std::string& workDir, const BlendResult& result);
Result<BlendResult> loadBlendSummary(const std::string& path);

// Computes full-resolution source bounding box covering interRect, padded by padPx and clamped
// to fullImgSize. Returns empty cv::Rect if no sample projects near the valid sensor area.
cv::Rect computeSourceBoundingBox(
    const cv::detail::CameraParams& fullCam,
    const cv::Size& fullImgSize,
    int32_t canvasW,
    const cv::Rect& interRect,
    int32_t padPx = kSourceBboxBasePadPx
);

// Dilates a seam-scale ownership mask by 3x3 (wrapping horizontally for full-width pole masks).
cv::Mat dilateSeamMask3x3(
    const cv::Mat& seamMask,
    const FrameFootprint& seamRoi,
    int32_t seamCanvasW
);

// Upsamples a dilated seam-scale ownership mask to targetRect at canvas scale with exact
// bilinear coordinate alignment, thresholds at 128, dilates >= 1 px at canvas scale, and ANDs
// with warpedValidMask so neighboring owners never leave unowned covered holes.
cv::Mat buildUpsampledBlendMask(
    const cv::Mat& dilatedSeamMask,
    const FrameFootprint& seamRoi,
    int32_t seamCanvasW,
    int32_t seamCanvasH,
    int32_t canvasW,
    int32_t canvasH,
    const cv::Rect& targetRect,
    int32_t shiftWc,
    const cv::Mat& warpedValidMask
);

// Converts BGR8 to CV_16SC3 scaled by gammaBgr without 8-bit clipping, zeroed outside mask8.
cv::Mat convertBgr8WithGainTo16S(
    const cv::Mat& bgr8,
    const cv::Mat& mask8,
    const std::array<double, 3>& gammaBgr
);

}  // namespace detail
}  // namespace spherecam
