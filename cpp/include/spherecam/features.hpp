#pragma once

#include <opencv2/core.hpp>
#include <opencv2/features2d.hpp>

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "spherecam/checkpoint.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Maximum keypoints retained per frame after spatial grid bucketing (Prompt 18).
inline constexpr int32_t kMaxFeaturesPerFrame = 2500;
// Frames with fewer keypoints than this threshold are flagged featureless and skipped in matching.
inline constexpr int32_t kMinFeaturesForMatching = 40;
// Spatial bucketing grid dimensions dividing each frame cleanly across its width and height.
inline constexpr int32_t kFeatureGridCols = 8;
inline constexpr int32_t kFeatureGridRows = 6;

enum class FeatureKind : int32_t {
    SIFT = 0,
    AKAZE = 1,
};

struct FrameFeatureMeta {
    int32_t frameId = 0;
    std::string featPath;
    cv::Size imgSize;
    double scaleToFull = 1.0;
    uint32_t keypointCount = 0;
    bool featureless = false;
    int32_t descriptorType = CV_32F;
    int32_t descriptorCols = 0;
};

struct FeatureSet {
    FeatureKind featureKind = FeatureKind::SIFT;
    std::vector<FrameFeatureMeta> frames;
    int64_t totalKeypoints = 0;
    int32_t featurelessCount = 0;
    bool resumedFromCheckpoint = false;
    int32_t detectorCalls = 0;
};

struct BucketedFeatures {
    std::vector<cv::KeyPoint> keypoints;
    cv::Mat descriptors;
};

using DetectorCallHook = std::function<void(int32_t frameId)>;

// Parses "SIFT" or "AKAZE" (case-insensitive). Returns INVALID_REQUEST otherwise.
Result<FeatureKind> parseFeatureKind(const std::string& name);
std::string featureKindToString(FeatureKind kind);

// Spatially buckets keypoints across a gridCols x gridRows grid, filling an equal response-sorted
// quota per cell first and filling any remaining budget up to maxFeatures globally by response.
BucketedFeatures bucketKeypointsGrid(
    const std::vector<cv::KeyPoint>& keypoints,
    const cv::Mat& descriptors,
    const cv::Size& imageSize,
    int32_t gridCols = kFeatureGridCols,
    int32_t gridRows = kFeatureGridRows,
    int32_t maxFeatures = kMaxFeaturesPerFrame
);

// Runs stage 2 (FEATURES): decodes one frame at a time via loadForWork(path, plan.featureMp),
// detects SIFT or AKAZE features without CLAHE, applies grid bucketing, writes fNNN.feat atomically,
// releases pixel/descriptor buffers immediately, and checkpoints StageId::FEATURES.
Result<FeatureSet> extractFeatures(
    const std::vector<FrameInfo>& frames,
    const std::string& workDir,
    const MemoryPlan& plan,
    FeatureKind featureKind,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const DetectorCallHook& onDetectorCall = nullptr
);

// Convenience overload accepting SessionData + sessionDir (builds FrameInfo vector first).
Result<FeatureSet> extractFeatures(
    const SessionData& session,
    const std::string& sessionDir,
    const std::string& workDir,
    const MemoryPlan& plan,
    FeatureKind featureKind,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const DetectorCallHook& onDetectorCall = nullptr
);

}  // namespace spherecam
