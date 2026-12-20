#pragma once

#include <opencv2/core.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/stitching/detail/matchers.hpp>

#include <cstddef>
#include <cstdint>
#include <vector>

#include "spherecam/checkpoint.hpp"
#include "spherecam/features.hpp"
#include "spherecam/match_graph.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Lowe second-nearest-neighbor distance ratio threshold (Lowe 2004 / Prompt 18).
inline constexpr double kLoweRatioThresh = 0.75;
// FLANN KD-tree forest size and search leaf-check budget for CV_32F descriptors (Prompt 18).
inline constexpr int32_t kFlannKdTrees = 4;
inline constexpr int32_t kFlannChecks = 32;
// RANSAC homography parameters at feature working resolution (Prompt 18).
inline constexpr double kRansacReprojThreshPx = 3.0;
inline constexpr int32_t kRansacMaxIters = 2000;
inline constexpr double kRansacConfidence = 0.995;
// Pair acceptance thresholds (Prompt 18).
inline constexpr int32_t kMinInliers = 12;
inline constexpr double kMinInlierRatio = 0.25;
// IMU plausibility center-displacement thresholds relative to work image width (Prompt 18).
inline constexpr double kPlausibilityFraction = 0.35;
inline constexpr double kPlausibilityFractionUntrusted = 0.60;
// Guided retry ladder parameters for high-overlap weak/ambiguous pairs (Prompt 18).
inline constexpr double kRetryMinOverlap = 0.25;
inline constexpr double kRetryAgreeFraction = 0.12;
// OpenCV Brown & Lowe match confidence coefficients: num_inliers / (8 + 0.3 * matches.size()).
inline constexpr double kConfidenceOffset = 8.0;
inline constexpr double kConfidenceSlope = 0.3;

struct NeighborPairSpec {
    int32_t srcIdx = 0;
    int32_t dstIdx = 0;
    double overlap = 0.0;
};

struct PairMatchSummary {
    int32_t srcIdx = 0;
    int32_t dstIdx = 0;
    double imuOverlap = 0.0;
    int32_t matchCount = 0;
    int32_t inlierCount = 0;
    double confidence = 0.0;
    bool accepted = false;
    bool retriedWithImu = false;
    bool rejectedByPlausibility = false;
};

struct MatchingResult {
    int32_t numFrames = 0;
    std::vector<cv::detail::MatchesInfo> pairwiseMatches;
    MatchGraph graph;
    int32_t pairsAttempted = 0;
    int32_t pairsAccepted = 0;
    int32_t pairsSkippedFeatureless = 0;
    int32_t totalMatches = 0;
    int32_t totalInliers = 0;
    bool resumedFromCheckpoint = false;
    std::vector<PairMatchSummary> pairSummaries;
};

// Extracts unordered neighbor pairs (srcIdx < dstIdx) from session.frames without mutating session.
std::vector<NeighborPairSpec> buildSymmetrizedNeighborPairs(const SessionData& session);

// Computes CV-world camera rotation R_V_from_C = M * R_W_from_D(q) * R_D_from_C(sensorOrientation)
// matching CONTRACT `frames` and eval.hpp.
cv::Matx33d cameraRotationCv(const Quaternion& q, int32_t sensorOrientation);

// Scales session full-resolution camera intrinsics to the given feature working resolution.
cv::Matx33d workIntrinsics(const SessionCamera& cam, const cv::Size& workSize);

// Computes predicted homography mapping src pixel coordinates into dst pixel coordinates:
// H_pred(src -> dst) = K_dst * R_dst^T * R_src * K_src^-1.
cv::Matx33d predictHomography(
    const cv::Matx33d& rSrc,
    const cv::Matx33d& kSrc,
    const cv::Matx33d& rDst,
    const cv::Matx33d& kDst
);

// Brown & Lowe / OpenCV match confidence: num_inliers / (8.0 + 0.3 * num_matches).
double matchConfidence(int32_t numInliers, std::size_t numMatches) noexcept;

// Checks whether RANSAC homography H(j -> i) maps frame j's center near the IMU prediction
// H_pred(j -> i) * center_j within PLAUSIBILITY_FRACTION (0.35 or 0.60 if !gyroTrustworthy)
// of frame i's work width, and verifies orientation-preserving positive Jacobian determinant.
bool passesPlausibilityGate(
    const cv::Mat& hJtoI,
    const cv::Matx33d& rJ,
    const cv::Matx33d& kJ,
    const cv::Size& sizeJ,
    const cv::Matx33d& rI,
    const cv::Matx33d& kI,
    const cv::Size& sizeI,
    bool gyroTrustworthy,
    double* outCenterErrorPx = nullptr
);

// Runs knnMatch(k=2) in both directions (FLANN KD-tree for CV_32F, BFMatcher NORM_HAMMING for
// CV_8U), applies Lowe's ratio test (< 0.75), and keeps strictly mutual-consistent (A->B & B->A) pairs.
std::vector<cv::DMatch> mutualConsistentMatches(
    const cv::Mat& descA,
    const cv::Mat& descB,
    double ratioThresh = kLoweRatioThresh
);

// Runs stage 3 (MATCHING): matches symmetrized session neighbors, applies RANSAC + IMU plausibility
// gate + guided retry ladder, saves work/matches.bin atomically, builds MatchGraph, and checkpoints.
Result<MatchingResult> matchNeighbors(
    const SessionData& session,
    const FeatureSet& features,
    const std::string& workDir,
    const MemoryPlan& plan,
    ProgressReporter& reporter,
    CheckpointLedger& ledger
);

}  // namespace spherecam
