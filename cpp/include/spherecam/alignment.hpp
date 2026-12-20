#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <string>
#include <utility>
#include <vector>

#include "spherecam/camera_io.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/features.hpp"
#include "spherecam/matching.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Minimum number of usable frames required to align a panorama (Prompt 19).
inline constexpr int32_t kMinAlignmentFrames = 3;
// Bundle adjuster confidence threshold; matches use Brown-Lowe scores typically in [0.1, 2.0].
inline constexpr double kBundleConfThresh = 0.1;
// Maximum Levenberg-Marquardt iterations per bundle-adjustment pass and per cancellation slice.
inline constexpr int32_t kBundleMaxIters = 200;
inline constexpr int32_t kBundleSliceIters = 50;
// Clamp refined shared focal to seed when relative deviation exceeds 25% (Prompt 19).
inline constexpr double kMaxFocalDeviationFraction = 0.25;
// Outlier pair pruning cutoffs: drop pairs with median angular error > max(2 deg, 4 * globalMedian).
inline constexpr double kPruneMinDeg = 2.0;
inline constexpr double kPruneMedianMultiplier = 4.0;
// Component reprojection sanity limit in working-scale pixels before falling back to IMU seeds.
inline constexpr double kMaxComponentReprojPx = 6.0;
// Number of nearest solved frames averaged when interpolating unsolved/featureless frames.
inline constexpr std::size_t kInterpNearestSolvedCount = 3;

struct RemovedPairRecord {
    int32_t srcIdx = 0;
    int32_t dstIdx = 0;
    double medianRayErrorDeg = 0.0;
};

struct AlignmentResult {
    AlignedCamerasFile camerasFile;
    std::vector<cv::Matx33d> seedRotations;
    double seedFocalWork = 0.0;
    double meanReprojErrorPx = 0.0;
    double meanSeedDeltaDeg = 0.0;
    double maxSeedDeltaDeg = 0.0;
    int32_t baFrameCount = 0;
    int32_t interpFrameCount = 0;
    int32_t imuFrameCount = 0;
    int32_t componentCount = 0;
    std::vector<RemovedPairRecord> removedPairs;
    bool resumedFromCheckpoint = false;
};

// Computes the weighted median of (focal, weight) samples; weights <= 0 are clamped to 1.
double weightedMedianFocal(const std::vector<std::pair<double, int32_t>>& focalWeights);

// Rotates all camera rotations about CV vertical (+y_V) so frame 0's forward ray lies at
// azimuth atan2(x, z) = 0. Returns the applied yaw offset in degrees.
double centerPanoramaAboutY(std::vector<cv::Matx33d>& rotations);

// Runs stage 4 (ALIGNMENT): IMU-seeded two-pass bundle adjustment (Pass 1 focal+rotations via
// cv::detail::BundleAdjusterRay; Pass 2 rotations-only with shared focal + outlier pruning),
// Kabsch leveling to gravity per component, inverse-angle quaternion interpolation for unsolved
// frames, frame-0 centering, and atomic persistence to work/cameras.json.
Result<AlignmentResult> alignCameras(
    const SessionData& session,
    const FeatureSet& features,
    const MatchingResult& matching,
    const std::string& workDir,
    const MemoryPlan& plan,
    ProgressReporter& reporter,
    CheckpointLedger& ledger
);

}  // namespace spherecam
