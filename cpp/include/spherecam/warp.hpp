#pragma once

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/stitching/detail/camera.hpp>

#include <cstdint>

#include "spherecam/canvas.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Pixels inset from source image edges when building the valid warp mask to prevent border
// interpolation colour bleeding (Prompt 20 requirement 1).
inline constexpr double kWarpBorderInsetPx = 2.0;

// Padding added around projected border bounding boxes when computing equirectangular ROIs.
inline constexpr int32_t kFootprintPadPx = 2;

// Minimum border samples per edge when tracing a camera footprint onto the equirectangular canvas.
inline constexpr int32_t kFootprintBorderSamples = 256;

// Row block height for cv::remap inverse-map buffers to bound temporary RAM usage.
inline constexpr int32_t kWarpRowBlockHeight = 64;

struct WarpedFrame {
    cv::Mat bgr8;   // CV_8UC3 (roi.width x roi.height), zeroed outside mask8
    cv::Mat mask8;  // CV_8UC1 (roi.width x roi.height), 255 where valid else 0
    FrameFootprint roi;
};

// Computes the equirectangular footprint ROI {x0, y0, width, height} of a camera on a canvas
// of width canvasW (height canvasW / 2), detecting pole-containing frames and wrapping cleanly.
Result<FrameFootprint> computeFootprint(
    const cv::detail::CameraParams& camera,
    const cv::Size& imageSize,
    int32_t canvasW
);

// Warps source BGR8 image into its unwrapped ROI using row-blocked inverse mapping + cv::remap.
// mask8 marks rays visible (c.z > 0) and strictly inside imageSize minus kWarpBorderInsetPx.
Result<WarpedFrame> warpToRoi(
    const cv::Mat& bgr8,
    const cv::detail::CameraParams& camera,
    int32_t canvasW,
    const FrameFootprint& roi,
    int32_t interp = cv::INTER_LINEAR
);

// Warps source BGR8 image (full or cropped region at srcOffset inside scaledFullSize) into an
// arbitrary unwrapped canvas rectangle targetRect (x geometry wrapped modulo canvasW).
// If scaledFullSize is empty, treats srcBgr8 as the full image with srcOffset = (0, 0).
Result<WarpedFrame> warpToRect(
    const cv::Mat& srcBgr8,
    const cv::detail::CameraParams& camera,
    int32_t canvasW,
    const cv::Rect& targetRect,
    const cv::Size& scaledFullSize = cv::Size(),
    const cv::Point& srcOffset = cv::Point(0, 0),
    int32_t interp = cv::INTER_LINEAR
);

// Builds only the binary validity mask8 (CV_8UC1, 255/0) for roi without decoding or remapping pixels.
Result<cv::Mat> warpMaskOnly(
    const cv::Size& imageSize,
    const cv::detail::CameraParams& camera,
    int32_t canvasW,
    const FrameFootprint& roi
);

}  // namespace spherecam
