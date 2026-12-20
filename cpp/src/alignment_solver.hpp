#pragma once

#include <opencv2/core.hpp>
#include <opencv2/stitching/detail/camera.hpp>
#include <opencv2/stitching/detail/motion_estimators.hpp>

#include <cstdint>
#include <vector>

#include "spherecam/alignment.hpp"
#include "spherecam/matching.hpp"

namespace spherecam::detail {

struct SubProblem {
    std::vector<int32_t> globalIds;
    std::vector<cv::detail::ImageFeatures> features;
    std::vector<cv::detail::MatchesInfo> matches;
    std::vector<cv::detail::CameraParams> cameras;
    std::vector<int32_t> inlierWeights;
};

// Rotations-only spherical ray bundle adjuster (fixes focal, aspect, ppx, ppy per camera).
class FixedFocalRayAdjuster final : public cv::detail::BundleAdjusterBase {
public:
    FixedFocalRayAdjuster();

private:
    void setUpInitialCameraParams(const std::vector<cv::detail::CameraParams>& cameras) override;
    void obtainRefinedCameraParams(std::vector<cv::detail::CameraParams>& cameras) const override;
    void calcError(cv::Mat& err) override;
    void calcJacobian(cv::Mat& jac) override;

    std::vector<cv::Matx33d> kInvs_;
    std::vector<double> focals_;
    std::vector<double> aspects_;
    std::vector<double> ppxs_;
    std::vector<double> ppys_;
    cv::Mat err1_;
    cv::Mat err2_;
};

int32_t countActiveEdgesAndInliers(
    int32_t subN,
    const std::vector<cv::detail::MatchesInfo>& subMatches,
    int32_t& outInliers
);

bool runAdjusterSliced(
    cv::detail::BundleAdjusterBase& adjuster,
    const std::vector<cv::detail::ImageFeatures>& subFeatures,
    const std::vector<cv::detail::MatchesInfo>& subMatches,
    std::vector<cv::detail::CameraParams>& subCameras
);

SubProblem buildSubProblem(
    const std::vector<int32_t>& globalIds,
    const std::vector<cv::detail::ImageFeatures>& allFeatures,
    const MatchingResult& matching,
    const std::vector<cv::detail::CameraParams>& seedCameras
);

// Marks outlier pairs (> max(2 deg, 4 * globalMedian)) with confidence=0 and empty H.
std::vector<RemovedPairRecord> pruneOutlierPairs(SubProblem& sub);

// Splits a sub-problem into connected sub-problems (>= 2 nodes) over remaining active edges.
std::vector<SubProblem> extractActiveConnectedSubProblems(const SubProblem& sub);

// Evaluates Kabsch leveling + per-node / mean reprojection error on a connected sub-problem.
bool finalizeConnectedComponent(
    const SubProblem& sub,
    const std::vector<cv::Matx33d>& seedR,
    std::vector<cv::Matx33d>& outLeveled,
    std::vector<double>& outNodeResidualPx,
    double& outMeanReprojPx,
    double& outSumReprojPx,
    int32_t& outEdgeCount
);

}  // namespace spherecam::detail
