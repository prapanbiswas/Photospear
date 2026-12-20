#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/canvas.hpp"
#include "spherecam/gain.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/seams.hpp"
#include "spherecam/util.hpp"

namespace spherecam {
namespace detail {

struct SeamInstanceMeta {
    int32_t frameId = 0;
    int32_t shiftPx = 0;
    int32_t srcXOffset = 0;
    int32_t width = 0;
    int32_t height = 0;
    cv::Point corner;
};

// Builds an owner map (CV_32SC1, -1 where uncovered) and covered map (CV_8UC1, 255 where any original
// warped mask covers a pixel), resolving multi-owner collisions and assigning any unowned covered pixel
// to the frame with the largest distance-to-border in its original warped mask.
Status foldAndReconcileOwnership(
    int32_t canvasW,
    const std::vector<FrameFootprint>& rois,
    const std::vector<cv::Mat>& origMasks,
    const std::vector<SeamInstanceMeta>& instances,
    const std::vector<cv::Mat>& instMasks,
    cv::Mat& outOwnerMap,
    cv::Mat& outCoveredMap,
    std::vector<cv::Mat>& outSeamMasks
);

// Composites a gain-compensated seam-canvas BGR8 image from ownerMap + srcFloat (if non-empty),
// computes seam boundary mask, meanSeamLengthPx, seamEnergy, coveredFraction, and mostly-hidden stats.
Status computeSeamQualityMetrics(
    int32_t canvasW,
    const cv::Mat& ownerMap,
    const cv::Mat& coveredMap,
    const std::vector<FrameFootprint>& rois,
    const std::vector<cv::Mat>& origMasks,
    const std::vector<cv::Mat>& seamMasks,
    const std::vector<cv::Mat>& srcFloatBgr,
    SeamsJsonData& inOutMetadata
);

// Atomically persists work/seams/sNNN.png and work/seams.json.
Status saveSeamsOutputs(
    const std::string& workDir,
    const SeamsJsonData& metadata,
    const std::vector<cv::Mat>& seamMasks
);

// Attempts to load cached Stage 5 outputs for checkpoint resumption; validates dimensions & count.
Result<SeamsResult> tryLoadSeamsCheckpoint(
    const std::string& workDir,
    int32_t expectedCanvasW,
    SeamFinderKind expectedFinder,
    int32_t expectedFrameCount
);

}  // namespace detail
}  // namespace spherecam
