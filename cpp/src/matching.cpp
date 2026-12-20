#include "spherecam/matching.hpp"

#include <opencv2/calib3d.hpp>

#include <algorithm>
#include <cmath>
#include <map>
#include <utility>

#include "spherecam/feature_io.hpp"

namespace spherecam {
namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kDegToRad = kPi / 180.0;
// Minimum quaternion / determinant magnitude considered non-singular.
constexpr double kEpsilon = 1e-9;
// Minimum forward-ray depth for valid perspective division of center/endpoint rays.
constexpr double kMinForwardZ = 1e-6;
// Number of nearest neighbors per query descriptor for Lowe ratio test.
constexpr int kKnnNeighbors = 2;
// Check cancellation periodically when filtering candidate match lists.
constexpr std::size_t kCancelCheckInterval = 256;

// Number of point pairs required by 4-point planar homography estimation.
constexpr std::size_t kMinHomographyPoints = 4;

// Canonical M matrix converting IMU world W -> CV world V per CONTRACT `frames`.
cv::Matx33d mCvFromImu() noexcept {
    return cv::Matx33d(
        1.0, 0.0, 0.0,
        0.0, 0.0, -1.0,
        0.0, 1.0, 0.0
    );
}

cv::Matx33d deviceFromCamera(int32_t sensorOrientation) noexcept {
    const int32_t normDeg = ((sensorOrientation % 360) + 360) % 360;
    double c = 0.0;
    double s = 0.0;
    if (normDeg == 0) {
        c = 1.0;
        s = 0.0;
    } else if (normDeg == 90) {
        c = 0.0;
        s = 1.0;
    } else if (normDeg == 180) {
        c = -1.0;
        s = 0.0;
    } else if (normDeg == 270) {
        c = 0.0;
        s = -1.0;
    } else {
        const double rad = static_cast<double>(normDeg) * kDegToRad;
        c = std::cos(rad);
        s = std::sin(rad);
    }
    return cv::Matx33d(
        c, -s, 0.0,
        -s, -c, 0.0,
        0.0, 0.0, -1.0
    );
}

cv::Ptr<cv::DescriptorMatcher> createDescriptorMatcher(int32_t descriptorType) {
    if (descriptorType == CV_8U || descriptorType == CV_8UC1) {
        return cv::BFMatcher::create(cv::NORM_HAMMING, false);
    }
    return cv::makePtr<cv::FlannBasedMatcher>(
        cv::makePtr<cv::flann::KDTreeIndexParams>(kFlannKdTrees),
        cv::makePtr<cv::flann::SearchParams>(kFlannChecks)
    );
}

bool isFiniteMat3x3(const cv::Mat& m) noexcept {
    if (m.empty() || m.rows != 3 || m.cols != 3 || m.type() != CV_64F) {
        return false;
    }
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            if (!std::isfinite(m.at<double>(r, c))) {
                return false;
            }
        }
    }
    return true;
}

struct HomographyAttempt {
    bool accepted = false;
    bool rejectedByPlausibility = false;
    cv::detail::MatchesInfo info;
};

HomographyAttempt evaluateMatchSet(
    int32_t srcIdx,
    int32_t dstIdx,
    const std::vector<cv::KeyPoint>& kpsSrc,
    const std::vector<cv::KeyPoint>& kpsDst,
    const std::vector<cv::DMatch>& candidates,
    const cv::Matx33d& rSrc,
    const cv::Matx33d& kSrc,
    const cv::Size& sizeSrc,
    const cv::Matx33d& rDst,
    const cv::Matx33d& kDst,
    const cv::Size& sizeDst,
    bool gyroTrustworthy
) {
    HomographyAttempt out;
    if (candidates.size() < static_cast<std::size_t>(kMinInliers) ||
        candidates.size() < kMinHomographyPoints) {
        return out;
    }

    std::vector<cv::Point2f> ptsSrc;
    std::vector<cv::Point2f> ptsDst;
    ptsSrc.reserve(candidates.size());
    ptsDst.reserve(candidates.size());
    for (const cv::DMatch& m : candidates) {
        ptsSrc.push_back(kpsSrc[static_cast<std::size_t>(m.queryIdx)].pt);
        ptsDst.push_back(kpsDst[static_cast<std::size_t>(m.trainIdx)].pt);
    }

    std::vector<uchar> inliersMask;
    cv::Mat hSrcToDst = cv::findHomography(
        ptsSrc,
        ptsDst,
        cv::RANSAC,
        kRansacReprojThreshPx,
        inliersMask,
        kRansacMaxIters,
        kRansacConfidence
    );
    if (!isFiniteMat3x3(hSrcToDst)) {
        return out;
    }

    const double detH = cv::determinant(hSrcToDst);
    if (!std::isfinite(detH) || std::abs(detH) <= kEpsilon) {
        return out;
    }

    cv::Mat hDstToSrc = hSrcToDst.inv();
    if (!isFiniteMat3x3(hDstToSrc)) {
        return out;
    }

    int32_t numInliers = 0;
    for (uchar flag : inliersMask) {
        if (flag != 0) {
            ++numInliers;
        }
    }
    const double inlierRatio =
        static_cast<double>(numInliers) / static_cast<double>(candidates.size());
    if (numInliers < kMinInliers || inlierRatio < kMinInlierRatio) {
        return out;
    }

    if (!passesPlausibilityGate(
            hDstToSrc,
            rDst,
            kDst,
            sizeDst,
            rSrc,
            kSrc,
            sizeSrc,
            gyroTrustworthy,
            nullptr)) {
        out.rejectedByPlausibility = true;
        return out;
    }

    out.accepted = true;
    out.info.src_img_idx = srcIdx;
    out.info.dst_img_idx = dstIdx;
    out.info.matches = candidates;
    out.info.inliers_mask = std::move(inliersMask);
    out.info.num_inliers = numInliers;
    out.info.H = std::move(hSrcToDst);
    out.info.confidence = matchConfidence(numInliers, candidates.size());
    return out;
}

std::vector<cv::DMatch> filterMatchesByImuPrediction(
    const std::vector<cv::KeyPoint>& kpsSrc,
    const std::vector<cv::KeyPoint>& kpsDst,
    const std::vector<cv::DMatch>& candidates,
    const cv::Matx33d& hPredSrcToDst,
    int32_t dstWorkWidth
) {
    const double maxDistPx = kRetryAgreeFraction * static_cast<double>(dstWorkWidth);
    std::vector<cv::DMatch> filtered;
    filtered.reserve(candidates.size());

    for (std::size_t idx = 0; idx < candidates.size(); ++idx) {
        if ((idx % kCancelCheckInterval) == 0) {
            checkCancelled();
        }
        const cv::DMatch& m = candidates[idx];
        const cv::Point2f& ps = kpsSrc[static_cast<std::size_t>(m.queryIdx)].pt;
        const cv::Point2f& pd = kpsDst[static_cast<std::size_t>(m.trainIdx)].pt;

        const cv::Vec3d q = hPredSrcToDst * cv::Vec3d(ps.x, ps.y, 1.0);
        if (!std::isfinite(q[2]) || q[2] <= kMinForwardZ) {
            continue;
        }
        const double px = q[0] / q[2];
        const double py = q[1] / q[2];
        const double dist = std::hypot(px - static_cast<double>(pd.x), py - static_cast<double>(pd.y));
        if (dist <= maxDistPx) {
            filtered.push_back(m);
        }
    }
    return filtered;
}

}  // namespace

std::vector<NeighborPairSpec> buildSymmetrizedNeighborPairs(const SessionData& session) {
    const int32_t n = static_cast<int32_t>(session.frames.size());
    std::map<std::pair<int32_t, int32_t>, double> pairOverlaps;

    for (const SessionFrame& frame : session.frames) {
        const int32_t a = frame.id;
        if (a < 0 || a >= n) {
            continue;
        }
        for (const FrameNeighbor& nb : frame.neighbors) {
            const int32_t b = nb.id;
            if (b < 0 || b >= n || b == a) {
                continue;
            }
            const auto key = std::make_pair(std::min(a, b), std::max(a, b));
            auto it = pairOverlaps.find(key);
            if (it == pairOverlaps.end()) {
                pairOverlaps.emplace(key, nb.overlap);
            } else {
                it->second = std::max(it->second, nb.overlap);
            }
        }
    }

    std::vector<NeighborPairSpec> pairs;
    pairs.reserve(pairOverlaps.size());
    for (const auto& entry : pairOverlaps) {
        pairs.push_back(NeighborPairSpec{entry.first.first, entry.first.second, entry.second});
    }
    return pairs;
}

cv::Matx33d cameraRotationCv(const Quaternion& q, int32_t sensorOrientation) {
    const double norm = std::sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z);
    cv::Matx33d rWd = cv::Matx33d::eye();
    if (norm > kEpsilon) {
        const double w = q.w / norm;
        const double x = q.x / norm;
        const double y = q.y / norm;
        const double z = q.z / norm;
        rWd = cv::Matx33d(
            1.0 - 2.0 * (y * y + z * z), 2.0 * (x * y - z * w), 2.0 * (x * z + y * w),
            2.0 * (x * y + z * w), 1.0 - 2.0 * (x * x + z * z), 2.0 * (y * z - x * w),
            2.0 * (x * z - y * w), 2.0 * (y * z + x * w), 1.0 - 2.0 * (x * x + y * y)
        );
    }
    return mCvFromImu() * rWd * deviceFromCamera(sensorOrientation);
}

cv::Matx33d workIntrinsics(const SessionCamera& cam, const cv::Size& workSize) {
    const double sx = (cam.imageWidth > 0)
                          ? (static_cast<double>(workSize.width) / static_cast<double>(cam.imageWidth))
                          : 1.0;
    const double sy = (cam.imageHeight > 0)
                          ? (static_cast<double>(workSize.height) / static_cast<double>(cam.imageHeight))
                          : 1.0;
    return cv::Matx33d(
        cam.fxPx * sx, 0.0, cam.cxPx * sx,
        0.0, cam.fyPx * sy, cam.cyPx * sy,
        0.0, 0.0, 1.0
    );
}

cv::Matx33d predictHomography(
    const cv::Matx33d& rSrc,
    const cv::Matx33d& kSrc,
    const cv::Matx33d& rDst,
    const cv::Matx33d& kDst
) {
    return kDst * rDst.t() * rSrc * kSrc.inv();
}

double matchConfidence(int32_t numInliers, std::size_t numMatches) noexcept {
    // M. Brown & D. Lowe (2007), "Automatic Panoramic Image Stitching using Invariant Features",
    // matching OpenCV BestOf2NearestMatcher: num_inliers / (8 + 0.3 * matches.size()).
    return static_cast<double>(numInliers) /
           (kConfidenceOffset + kConfidenceSlope * static_cast<double>(numMatches));
}

bool passesPlausibilityGate(
    const cv::Mat& hJtoI,
    const cv::Matx33d& rJ,
    const cv::Matx33d& kJ,
    const cv::Size& sizeJ,
    const cv::Matx33d& rI,
    const cv::Matx33d& kI,
    const cv::Size& sizeI,
    bool gyroTrustworthy,
    double* outCenterErrorPx
) {
    if (!isFiniteMat3x3(hJtoI) || sizeI.width <= 0 || sizeJ.width <= 0) {
        return false;
    }

    const cv::Matx33d hPred = predictHomography(rJ, kJ, rI, kI);
    const cv::Vec3d centerJ(
        static_cast<double>(sizeJ.width) * 0.5,
        static_cast<double>(sizeJ.height) * 0.5,
        1.0
    );

    const cv::Vec3d qPred = hPred * centerJ;
    if (!std::isfinite(qPred[2]) || qPred[2] <= kMinForwardZ) {
        return false;
    }
    const double predX = qPred[0] / qPred[2];
    const double predY = qPred[1] / qPred[2];

    cv::Matx33d hEst;
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            hEst(r, c) = hJtoI.at<double>(r, c);
        }
    }
    const cv::Vec3d qEst = hEst * centerJ;
    if (!std::isfinite(qEst[2]) || std::abs(qEst[2]) <= kMinForwardZ) {
        return false;
    }

    // Check local Jacobian determinant sign (det(H)/w^3 > 0) so twisted/reflected Hs are rejected.
    const double detH = cv::determinant(hJtoI);
    const double w3 = qEst[2] * qEst[2] * qEst[2];
    const double jacDet = detH / w3;
    if (!std::isfinite(jacDet) || jacDet <= 0.0) {
        return false;
    }

    const double estX = qEst[0] / qEst[2];
    const double estY = qEst[1] / qEst[2];
    const double errPx = std::hypot(estX - predX, estY - predY);
    if (outCenterErrorPx != nullptr) {
        *outCenterErrorPx = errPx;
    }

    const double fraction =
        gyroTrustworthy ? kPlausibilityFraction : kPlausibilityFractionUntrusted;
    const double maxAllowedPx = fraction * static_cast<double>(sizeI.width);
    return errPx <= maxAllowedPx;
}

std::vector<cv::DMatch> mutualConsistentMatches(
    const cv::Mat& descA,
    const cv::Mat& descB,
    double ratioThresh
) {
    std::vector<cv::DMatch> mutual;
    if (descA.rows < kKnnNeighbors || descB.rows < kKnnNeighbors || descA.type() != descB.type()) {
        return mutual;
    }
    if (descA.type() != CV_32F && descA.type() != CV_8U) {
        return mutual;
    }

    const cv::Ptr<cv::DescriptorMatcher> matcher = createDescriptorMatcher(descA.type());

    std::vector<std::vector<cv::DMatch>> knnAB;
    matcher->knnMatch(descA, descB, knnAB, kKnnNeighbors);
    checkCancelled();

    std::vector<int32_t> bestBForA(static_cast<std::size_t>(descA.rows), -1);
    std::vector<cv::DMatch> candidateAB(static_cast<std::size_t>(descA.rows));
    for (std::size_t i = 0; i < knnAB.size(); ++i) {
        if ((i % kCancelCheckInterval) == 0) {
            checkCancelled();
        }
        if (knnAB[i].size() < static_cast<std::size_t>(kKnnNeighbors)) {
            continue;
        }
        const cv::DMatch& m0 = knnAB[i][0];
        const cv::DMatch& m1 = knnAB[i][1];
        if (m0.queryIdx >= 0 && m0.queryIdx < descA.rows &&
            m0.trainIdx >= 0 && m0.trainIdx < descB.rows &&
            static_cast<double>(m0.distance) < ratioThresh * static_cast<double>(m1.distance)) {
            bestBForA[static_cast<std::size_t>(m0.queryIdx)] = m0.trainIdx;
            candidateAB[static_cast<std::size_t>(m0.queryIdx)] = m0;
        }
    }

    std::vector<std::vector<cv::DMatch>> knnBA;
    matcher->knnMatch(descB, descA, knnBA, kKnnNeighbors);
    checkCancelled();

    mutual.reserve(std::min(descA.rows, descB.rows));
    for (std::size_t i = 0; i < knnBA.size(); ++i) {
        if ((i % kCancelCheckInterval) == 0) {
            checkCancelled();
        }
        if (knnBA[i].size() < static_cast<std::size_t>(kKnnNeighbors)) {
            continue;
        }
        const cv::DMatch& m0 = knnBA[i][0];
        const cv::DMatch& m1 = knnBA[i][1];
        if (m0.queryIdx < 0 || m0.queryIdx >= descB.rows ||
            m0.trainIdx < 0 || m0.trainIdx >= descA.rows) {
            continue;
        }
        if (static_cast<double>(m0.distance) >= ratioThresh * static_cast<double>(m1.distance)) {
            continue;
        }
        const int32_t aIdx = m0.trainIdx;
        const int32_t bIdx = m0.queryIdx;
        if (bestBForA[static_cast<std::size_t>(aIdx)] == bIdx) {
            mutual.push_back(candidateAB[static_cast<std::size_t>(aIdx)]);
        }
    }
    return mutual;
}

Result<MatchingResult> matchNeighbors(
    const SessionData& session,
    const FeatureSet& features,
    const std::string& workDir,
    const MemoryPlan& /*plan*/,
    ProgressReporter& reporter,
    CheckpointLedger& ledger
) {
    if (workDir.empty()) {
        return Result<MatchingResult>::failure(StitchErrorCode::INVALID_REQUEST, "workDir is empty");
    }
    const int32_t nFrames = static_cast<int32_t>(session.frames.size());
    if (nFrames <= 0 || static_cast<int32_t>(features.frames.size()) != nFrames) {
        return Result<MatchingResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "FeatureSet frame count must match SessionData frame count"
        );
    }

    std::vector<const FrameFeatureMeta*> metaById(static_cast<std::size_t>(nFrames), nullptr);
    for (const FrameFeatureMeta& meta : features.frames) {
        if (meta.frameId < 0 || meta.frameId >= nFrames || metaById[static_cast<std::size_t>(meta.frameId)] != nullptr) {
            return Result<MatchingResult>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Invalid or duplicate frameId in FeatureSet"
            );
        }
        metaById[static_cast<std::size_t>(meta.frameId)] = &meta;
    }

    try {
        checkCancelled();

        const std::string matchesPath = matchesFilePath(workDir);
        if (ledger.isDone(StageId::MATCHING)) {
            const Result<MatchesFileData> cached = loadMatches(matchesPath);
            if (cached.ok && cached.value.numFrames == nFrames) {
                MatchingResult resumed;
                resumed.numFrames = nFrames;
                resumed.pairwiseMatches = std::move(cached.value.pairwiseMatches);
                resumed.graph = buildMatchGraph(nFrames, resumed.pairwiseMatches);
                resumed.resumedFromCheckpoint = true;
                for (int32_t i = 0; i < nFrames; ++i) {
                    for (int32_t j = i + 1; j < nFrames; ++j) {
                        const auto& m = resumed.pairwiseMatches[
                            static_cast<std::size_t>(i) * static_cast<std::size_t>(nFrames) +
                            static_cast<std::size_t>(j)
                        ];
                        if (m.num_inliers > 0 && !m.H.empty()) {
                            ++resumed.pairsAccepted;
                            resumed.totalMatches += static_cast<int32_t>(m.matches.size());
                            resumed.totalInliers += m.num_inliers;
                            resumed.pairSummaries.push_back(PairMatchSummary{
                                i,
                                j,
                                0.0,
                                static_cast<int32_t>(m.matches.size()),
                                m.num_inliers,
                                m.confidence,
                                true,
                                false,
                                false,
                            });
                        }
                    }
                }
                reporter.jumpCompletedStage(StageId::MATCHING);
                return Result<MatchingResult>::success(std::move(resumed));
            }
            const Status inv = ledger.invalidateFrom(StageId::MATCHING);
            if (!inv.ok) {
                return Result<MatchingResult>::failure(inv.errorCode, inv.errorMessage);
            }
        }

        reporter.beginStage(StageId::MATCHING);

        std::vector<cv::Matx33d> rotations(static_cast<std::size_t>(nFrames));
        std::vector<cv::Matx33d> intrinsics(static_cast<std::size_t>(nFrames));
        for (int32_t i = 0; i < nFrames; ++i) {
            const SessionFrame& sf = session.frames[static_cast<std::size_t>(i)];
            const FrameFeatureMeta* meta = metaById[static_cast<std::size_t>(sf.id)];
            rotations[static_cast<std::size_t>(sf.id)] =
                cameraRotationCv(sf.quat, session.camera.sensorOrientation);
            intrinsics[static_cast<std::size_t>(sf.id)] =
                workIntrinsics(session.camera, meta->imgSize);
        }

        const std::vector<NeighborPairSpec> pairs = buildSymmetrizedNeighborPairs(session);
        MatchingResult out;
        out.numFrames = nFrames;
        out.pairwiseMatches.resize(static_cast<std::size_t>(nFrames) * static_cast<std::size_t>(nFrames));
        out.pairSummaries.reserve(pairs.size());

        const int64_t totalPairs = static_cast<int64_t>(pairs.size());
        for (std::size_t pIdx = 0; pIdx < pairs.size(); ++pIdx) {
            checkCancelled();
            const NeighborPairSpec& pair = pairs[pIdx];
            const FrameFeatureMeta& metaA = *metaById[static_cast<std::size_t>(pair.srcIdx)];
            const FrameFeatureMeta& metaB = *metaById[static_cast<std::size_t>(pair.dstIdx)];

            if (metaA.featureless || metaB.featureless ||
                metaA.keypointCount < static_cast<uint32_t>(kMinFeaturesForMatching) ||
                metaB.keypointCount < static_cast<uint32_t>(kMinFeaturesForMatching)) {
                ++out.pairsSkippedFeatureless;
                reporter.update(static_cast<int64_t>(pIdx + 1), totalPairs);
                continue;
            }

            ++out.pairsAttempted;
            const Result<FrameFeatureData> featARes = loadFeatures(metaA.featPath);
            if (!featARes.ok) {
                return Result<MatchingResult>::failure(featARes.errorCode, featARes.errorMessage);
            }
            const Result<FrameFeatureData> featBRes = loadFeatures(metaB.featPath);
            if (!featBRes.ok) {
                return Result<MatchingResult>::failure(featBRes.errorCode, featBRes.errorMessage);
            }
            const FrameFeatureData& featA = featARes.value;
            const FrameFeatureData& featB = featBRes.value;
            checkCancelled();

            const std::vector<cv::DMatch> mutual =
                mutualConsistentMatches(featA.descriptors, featB.descriptors, kLoweRatioThresh);
            checkCancelled();

            const cv::Matx33d& rA = rotations[static_cast<std::size_t>(pair.srcIdx)];
            const cv::Matx33d& kA = intrinsics[static_cast<std::size_t>(pair.srcIdx)];
            const cv::Matx33d& rB = rotations[static_cast<std::size_t>(pair.dstIdx)];
            const cv::Matx33d& kB = intrinsics[static_cast<std::size_t>(pair.dstIdx)];

            HomographyAttempt attempt = evaluateMatchSet(
                pair.srcIdx,
                pair.dstIdx,
                featA.keypoints,
                featB.keypoints,
                mutual,
                rA,
                kA,
                metaA.imgSize,
                rB,
                kB,
                metaB.imgSize,
                session.imu.gyroTrustworthy
            );

            bool retried = false;
            if (!attempt.accepted && pair.overlap >= kRetryMinOverlap &&
                mutual.size() >= static_cast<std::size_t>(kMinInliers)) {
                retried = true;
                const cv::Matx33d hPredAtoB = predictHomography(rA, kA, rB, kB);
                const std::vector<cv::DMatch> guided = filterMatchesByImuPrediction(
                    featA.keypoints,
                    featB.keypoints,
                    mutual,
                    hPredAtoB,
                    metaB.imgSize.width
                );
                attempt = evaluateMatchSet(
                    pair.srcIdx,
                    pair.dstIdx,
                    featA.keypoints,
                    featB.keypoints,
                    guided,
                    rA,
                    kA,
                    metaA.imgSize,
                    rB,
                    kB,
                    metaB.imgSize,
                    session.imu.gyroTrustworthy
                );
            }

            PairMatchSummary summary;
            summary.srcIdx = pair.srcIdx;
            summary.dstIdx = pair.dstIdx;
            summary.imuOverlap = pair.overlap;
            summary.retriedWithImu = retried;
            summary.rejectedByPlausibility = attempt.rejectedByPlausibility;

            if (attempt.accepted) {
                cv::detail::MatchesInfo rev = attempt.info;
                rev.src_img_idx = pair.dstIdx;
                rev.dst_img_idx = pair.srcIdx;
                rev.H = attempt.info.H.inv();
                for (cv::DMatch& dm : rev.matches) {
                    std::swap(dm.queryIdx, dm.trainIdx);
                }

                const std::size_t fwdSlot =
                    static_cast<std::size_t>(pair.srcIdx) * static_cast<std::size_t>(nFrames) +
                    static_cast<std::size_t>(pair.dstIdx);
                const std::size_t revSlot =
                    static_cast<std::size_t>(pair.dstIdx) * static_cast<std::size_t>(nFrames) +
                    static_cast<std::size_t>(pair.srcIdx);

                summary.accepted = true;
                summary.matchCount = static_cast<int32_t>(attempt.info.matches.size());
                summary.inlierCount = attempt.info.num_inliers;
                summary.confidence = attempt.info.confidence;

                ++out.pairsAccepted;
                out.totalMatches += summary.matchCount;
                out.totalInliers += summary.inlierCount;

                out.pairwiseMatches[fwdSlot] = std::move(attempt.info);
                out.pairwiseMatches[revSlot] = std::move(rev);
            } else {
                summary.accepted = false;
                summary.matchCount = static_cast<int32_t>(mutual.size());
                summary.inlierCount = 0;
            }
            out.pairSummaries.push_back(summary);
            reporter.update(static_cast<int64_t>(pIdx + 1), totalPairs);
        }

        checkCancelled();
        const Status saveSt = saveMatches(matchesPath, nFrames, out.pairwiseMatches);
        if (!saveSt.ok) {
            return Result<MatchingResult>::failure(saveSt.errorCode, saveSt.errorMessage);
        }

        out.graph = buildMatchGraph(nFrames, out.pairwiseMatches);

        const Status doneSt = ledger.markDone(StageId::MATCHING);
        if (!doneSt.ok) {
            return Result<MatchingResult>::failure(doneSt.errorCode, doneSt.errorMessage);
        }
        reporter.endStage();

        return Result<MatchingResult>::success(std::move(out));
    } catch (const CancelledException&) {
        return Result<MatchingResult>::failure(
            StitchErrorCode::CANCELLED,
            "Neighbor matching cancelled"
        );
    }
}

}  // namespace spherecam
