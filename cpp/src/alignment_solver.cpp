#include "alignment_solver.hpp"

#include <opencv2/calib3d.hpp>

#include <algorithm>
#include <cfloat>
#include <cmath>
#include <utility>

#include "spherecam/cancel.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/kabsch.hpp"
#include "spherecam/match_graph.hpp"

namespace spherecam::detail {
namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kRadToDeg = 180.0 / kPi;
// Early-stop thresholds between sliced Levenberg-Marquardt chunks.
constexpr double kSliceStopFocalDeltaPx = 1e-3;
constexpr double kSliceStopAngleDeltaDeg = 1e-4;
// Central finite-difference step for FixedFocalRayAdjuster rotation Jacobian (radians).
constexpr double kJacobianStepRad = 1e-4;

double computeMedian(std::vector<double>& vals) {
    if (vals.empty()) {
        return 0.0;
    }
    const std::size_t mid = vals.size() / 2;
    std::nth_element(vals.begin(), vals.begin() + static_cast<std::ptrdiff_t>(mid), vals.end());
    const double upper = vals[mid];
    if ((vals.size() % 2) == 1) {
        return upper;
    }
    const auto maxLow = std::max_element(vals.begin(), vals.begin() + static_cast<std::ptrdiff_t>(mid));
    return 0.5 * (*maxLow + upper);
}

}  // namespace

FixedFocalRayAdjuster::FixedFocalRayAdjuster() : BundleAdjusterBase(3, 3) {
    setConfThresh(kBundleConfThresh);
}

void FixedFocalRayAdjuster::setUpInitialCameraParams(
    const std::vector<cv::detail::CameraParams>& cameras
) {
    cam_params_.create(num_images_ * 3, 1, CV_64F);
    kInvs_.resize(static_cast<std::size_t>(num_images_));
    focals_.resize(static_cast<std::size_t>(num_images_));
    aspects_.resize(static_cast<std::size_t>(num_images_));
    ppxs_.resize(static_cast<std::size_t>(num_images_));
    ppys_.resize(static_cast<std::size_t>(num_images_));

    cv::SVD svd;
    for (int i = 0; i < num_images_; ++i) {
        const std::size_t idx = static_cast<std::size_t>(i);
        focals_[idx] = cameras[idx].focal;
        aspects_[idx] = cameras[idx].aspect;
        ppxs_[idx] = cameras[idx].ppx;
        ppys_[idx] = cameras[idx].ppy;

        const cv::Matx33d kMat(
            focals_[idx], 0.0, ppxs_[idx],
            0.0, focals_[idx] * aspects_[idx], ppys_[idx],
            0.0, 0.0, 1.0
        );
        kInvs_[idx] = kMat.inv();

        svd(cameras[idx].R, cv::SVD::FULL_UV);
        cv::Mat rClean = svd.u * svd.vt;
        if (cv::determinant(rClean) < 0.0) {
            rClean *= -1.0;
        }
        cv::Mat rvec;
        cv::Rodrigues(rClean, rvec);
        cv::Mat rvec64;
        rvec.convertTo(rvec64, CV_64F);
        cam_params_.at<double>(i * 3 + 0, 0) = rvec64.at<double>(0, 0);
        cam_params_.at<double>(i * 3 + 1, 0) = rvec64.at<double>(1, 0);
        cam_params_.at<double>(i * 3 + 2, 0) = rvec64.at<double>(2, 0);
    }
}

void FixedFocalRayAdjuster::obtainRefinedCameraParams(
    std::vector<cv::detail::CameraParams>& cameras
) const {
    for (int i = 0; i < num_images_; ++i) {
        const std::size_t idx = static_cast<std::size_t>(i);
        cameras[idx].focal = focals_[idx];
        cameras[idx].aspect = aspects_[idx];
        cameras[idx].ppx = ppxs_[idx];
        cameras[idx].ppy = ppys_[idx];

        cv::Mat rvec(3, 1, CV_64F);
        rvec.at<double>(0, 0) = cam_params_.at<double>(i * 3 + 0, 0);
        rvec.at<double>(1, 0) = cam_params_.at<double>(i * 3 + 1, 0);
        rvec.at<double>(2, 0) = cam_params_.at<double>(i * 3 + 2, 0);
        cv::Mat r64;
        cv::Rodrigues(rvec, r64);
        r64.convertTo(cameras[idx].R, CV_32F);
    }
}

void FixedFocalRayAdjuster::calcError(cv::Mat& err) {
    err.create(total_num_matches_ * 3, 1, CV_64F);

    std::vector<cv::Matx33d> rotMats(static_cast<std::size_t>(num_images_));
    cv::Mat rvec(3, 1, CV_64F);
    cv::Mat r64(3, 3, CV_64F);
    for (int i = 0; i < num_images_; ++i) {
        rvec.at<double>(0, 0) = cam_params_.at<double>(i * 3 + 0, 0);
        rvec.at<double>(1, 0) = cam_params_.at<double>(i * 3 + 1, 0);
        rvec.at<double>(2, 0) = cam_params_.at<double>(i * 3 + 2, 0);
        cv::Rodrigues(rvec, r64);
        cv::Matx33d& dst = rotMats[static_cast<std::size_t>(i)];
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 3; ++c) {
                dst(r, c) = r64.at<double>(r, c);
            }
        }
    }

    int matchIdx = 0;
    for (const auto& edge : edges_) {
        const std::size_t si = static_cast<std::size_t>(edge.first);
        const std::size_t sj = static_cast<std::size_t>(edge.second);
        const cv::detail::ImageFeatures& feat1 = features_[si];
        const cv::detail::ImageFeatures& feat2 = features_[sj];
        const cv::detail::MatchesInfo& mi =
            pairwise_matches_[si * static_cast<std::size_t>(num_images_) + sj];

        const cv::Matx33d h1 = rotMats[si] * kInvs_[si];
        const cv::Matx33d h2 = rotMats[sj] * kInvs_[sj];
        const double mult = std::sqrt(focals_[si] * focals_[sj]);

        for (std::size_t k = 0; k < mi.matches.size() && matchIdx < total_num_matches_; ++k) {
            if (mi.inliers_mask[k] == 0) continue;
            const cv::DMatch& dm = mi.matches[k];
            const cv::Point2f& p1 = feat1.keypoints[static_cast<std::size_t>(dm.queryIdx)].pt;
            const cv::Point2f& p2 = feat2.keypoints[static_cast<std::size_t>(dm.trainIdx)].pt;

            cv::Vec3d ray1 = h1 * cv::Vec3d(p1.x, p1.y, 1.0);
            const double len1 = cv::norm(ray1);
            if (len1 > 0.0) ray1 /= len1;

            cv::Vec3d ray2 = h2 * cv::Vec3d(p2.x, p2.y, 1.0);
            const double len2 = cv::norm(ray2);
            if (len2 > 0.0) ray2 /= len2;

            err.at<double>(3 * matchIdx + 0, 0) = mult * (ray1[0] - ray2[0]);
            err.at<double>(3 * matchIdx + 1, 0) = mult * (ray1[1] - ray2[1]);
            err.at<double>(3 * matchIdx + 2, 0) = mult * (ray1[2] - ray2[2]);
            ++matchIdx;
        }
    }
    if (matchIdx < total_num_matches_) {
        err.rowRange(matchIdx * 3, total_num_matches_ * 3).setTo(0.0);
    }
}

void FixedFocalRayAdjuster::calcJacobian(cv::Mat& jac) {
    jac.create(total_num_matches_ * 3, num_images_ * 3, CV_64F);
    for (int i = 0; i < num_images_; ++i) {
        for (int j = 0; j < 3; ++j) {
            const int col = i * 3 + j;
            const double val = cam_params_.at<double>(col, 0);
            cam_params_.at<double>(col, 0) = val - kJacobianStepRad;
            calcError(err1_);
            cam_params_.at<double>(col, 0) = val + kJacobianStepRad;
            calcError(err2_);
            cv::Mat dstCol = jac.col(col);
            cv::subtract(err2_, err1_, dstCol);
            dstCol *= (0.5 / kJacobianStepRad);
            cam_params_.at<double>(col, 0) = val;
        }
    }
}

int32_t countActiveEdgesAndInliers(
    int32_t subN,
    const std::vector<cv::detail::MatchesInfo>& subMatches,
    int32_t& outInliers
) {
    int32_t edgeCount = 0;
    outInliers = 0;
    for (int32_t i = 0; i < subN; ++i) {
        for (int32_t j = i + 1; j < subN; ++j) {
            const auto& m = subMatches[static_cast<std::size_t>(i * subN + j)];
            if (m.confidence > kBundleConfThresh && m.num_inliers > 0 && !m.H.empty()) {
                ++edgeCount;
                outInliers += m.num_inliers;
            }
        }
    }
    return edgeCount;
}

bool runAdjusterSliced(
    cv::detail::BundleAdjusterBase& adjuster,
    const std::vector<cv::detail::ImageFeatures>& subFeatures,
    const std::vector<cv::detail::MatchesInfo>& subMatches,
    std::vector<cv::detail::CameraParams>& subCameras
) {
    int32_t dummyInliers = 0;
    if (subFeatures.size() < 2 ||
        countActiveEdgesAndInliers(static_cast<int32_t>(subFeatures.size()), subMatches, dummyInliers) <= 0 ||
        dummyInliers <= 0) {
        return false;
    }

    adjuster.setConfThresh(kBundleConfThresh);
    const int32_t numSlices = std::max<int32_t>(1, kBundleMaxIters / kBundleSliceIters);

    for (int32_t slice = 0; slice < numSlices; ++slice) {
        checkCancelled();
        const std::vector<cv::detail::CameraParams> prev = subCameras;
        adjuster.setTermCriteria(cv::TermCriteria(
            cv::TermCriteria::COUNT + cv::TermCriteria::EPS,
            kBundleSliceIters,
            DBL_EPSILON
        ));
        if (!adjuster(subFeatures, subMatches, subCameras)) {
            return false;
        }
        checkCancelled();

        double maxFocalDiff = 0.0;
        std::vector<cv::Matx33d> curR(subCameras.size());
        std::vector<cv::Matx33d> prevR(prev.size());
        for (std::size_t i = 0; i < subCameras.size(); ++i) {
            maxFocalDiff = std::max(maxFocalDiff, std::abs(subCameras[i].focal - prev[i].focal));
            const auto rc = matToMatx33d(subCameras[i].R);
            const auto rp = matToMatx33d(prev[i].R);
            if (!rc.ok || !rp.ok) return false;
            curR[i] = rc.value;
            prevR[i] = rp.value;
        }
        const auto alignCheck = alignmentErrorDeg(curR, prevR);
        const double maxRotDiff = alignCheck.ok ? alignCheck.value.maxDeg : 180.0;
        if (maxFocalDiff < kSliceStopFocalDeltaPx && maxRotDiff < kSliceStopAngleDeltaDeg) {
            break;
        }
    }
    return true;
}

SubProblem buildSubProblem(
    const std::vector<int32_t>& globalIds,
    const std::vector<cv::detail::ImageFeatures>& allFeatures,
    const MatchingResult& matching,
    const std::vector<cv::detail::CameraParams>& seedCameras
) {
    SubProblem sub;
    sub.globalIds = globalIds;
    const int32_t subN = static_cast<int32_t>(globalIds.size());
    sub.features.reserve(static_cast<std::size_t>(subN));
    sub.cameras.reserve(static_cast<std::size_t>(subN));
    sub.inlierWeights.assign(static_cast<std::size_t>(subN), 0);

    for (int32_t k = 0; k < subN; ++k) {
        const int32_t gid = globalIds[static_cast<std::size_t>(k)];
        cv::detail::ImageFeatures f = allFeatures[static_cast<std::size_t>(gid)];
        f.img_idx = k;
        sub.features.push_back(std::move(f));
        sub.cameras.push_back(seedCameras[static_cast<std::size_t>(gid)]);
    }

    const int32_t nGlobal = matching.numFrames;
    sub.matches.resize(static_cast<std::size_t>(subN * subN));
    for (int32_t si = 0; si < subN; ++si) {
        for (int32_t sj = 0; sj < subN; ++sj) {
            if (si == sj) continue;
            const int32_t gi = globalIds[static_cast<std::size_t>(si)];
            const int32_t gj = globalIds[static_cast<std::size_t>(sj)];
            const cv::detail::MatchesInfo& src =
                matching.pairwiseMatches[static_cast<std::size_t>(gi * nGlobal + gj)];
            if (src.num_inliers <= 0 || src.confidence <= kBundleConfThresh || src.H.empty()) {
                continue;
            }
            cv::detail::MatchesInfo remapped = src;
            remapped.src_img_idx = si;
            remapped.dst_img_idx = sj;
            sub.matches[static_cast<std::size_t>(si * subN + sj)] = std::move(remapped);
            if (si < sj) {
                sub.inlierWeights[static_cast<std::size_t>(si)] += src.num_inliers;
                sub.inlierWeights[static_cast<std::size_t>(sj)] += src.num_inliers;
            }
        }
    }
    return sub;
}

std::vector<RemovedPairRecord> pruneOutlierPairs(SubProblem& sub) {
    const int32_t subN = static_cast<int32_t>(sub.globalIds.size());
    struct PairMedian {
        int32_t si;
        int32_t sj;
        double medianDeg;
    };
    std::vector<PairMedian> pairErrors;
    std::vector<double> allMedians;

    std::vector<cv::Matx33d> kInvs(static_cast<std::size_t>(subN));
    std::vector<cv::Matx33d> rMats(static_cast<std::size_t>(subN));
    for (int32_t i = 0; i < subN; ++i) {
        const auto& cam = sub.cameras[static_cast<std::size_t>(i)];
        const cv::Matx33d kMat(cam.focal, 0.0, cam.ppx, 0.0, cam.focal * cam.aspect, cam.ppy, 0.0, 0.0, 1.0);
        kInvs[static_cast<std::size_t>(i)] = kMat.inv();
        const auto rRes = matToMatx33d(cam.R);
        rMats[static_cast<std::size_t>(i)] = rRes.ok ? rRes.value : cv::Matx33d::eye();
    }

    for (int32_t si = 0; si < subN; ++si) {
        for (int32_t sj = si + 1; sj < subN; ++sj) {
            const auto& mi = sub.matches[static_cast<std::size_t>(si * subN + sj)];
            if (mi.confidence <= kBundleConfThresh || mi.num_inliers <= 0 || mi.H.empty()) continue;
            const auto& kpsA = sub.features[static_cast<std::size_t>(si)].keypoints;
            const auto& kpsB = sub.features[static_cast<std::size_t>(sj)].keypoints;
            const cv::Matx33d hA = rMats[static_cast<std::size_t>(si)] * kInvs[static_cast<std::size_t>(si)];
            const cv::Matx33d hB = rMats[static_cast<std::size_t>(sj)] * kInvs[static_cast<std::size_t>(sj)];

            std::vector<double> angs;
            angs.reserve(static_cast<std::size_t>(mi.num_inliers));
            for (std::size_t k = 0; k < mi.matches.size(); ++k) {
                if (mi.inliers_mask[k] == 0) continue;
                const auto& dm = mi.matches[k];
                const cv::Point2f& pA = kpsA[static_cast<std::size_t>(dm.queryIdx)].pt;
                const cv::Point2f& pB = kpsB[static_cast<std::size_t>(dm.trainIdx)].pt;
                cv::Vec3d rayA = hA * cv::Vec3d(pA.x, pA.y, 1.0);
                cv::Vec3d rayB = hB * cv::Vec3d(pB.x, pB.y, 1.0);
                const double nA = cv::norm(rayA);
                const double nB = cv::norm(rayB);
                if (nA > 0.0 && nB > 0.0) {
                    const double cosVal = std::clamp((rayA / nA).dot(rayB / nB), -1.0, 1.0);
                    angs.push_back(std::acos(cosVal) * kRadToDeg);
                }
            }
            if (!angs.empty()) {
                const double med = computeMedian(angs);
                pairErrors.push_back(PairMedian{si, sj, med});
                allMedians.push_back(med);
            }
        }
    }

    std::vector<RemovedPairRecord> removed;
    if (pairErrors.empty()) return removed;

    const double globalMed = computeMedian(allMedians);
    const double cutoff = std::max(kPruneMinDeg, kPruneMedianMultiplier * globalMed);

    for (const auto& pe : pairErrors) {
        if (pe.medianDeg > cutoff) {
            auto& fwd = sub.matches[static_cast<std::size_t>(pe.si * subN + pe.sj)];
            auto& rev = sub.matches[static_cast<std::size_t>(pe.sj * subN + pe.si)];
            fwd.confidence = 0.0;
            fwd.num_inliers = 0;
            fwd.H = cv::Mat();
            rev.confidence = 0.0;
            rev.num_inliers = 0;
            rev.H = cv::Mat();
            removed.push_back(RemovedPairRecord{
                sub.globalIds[static_cast<std::size_t>(pe.si)],
                sub.globalIds[static_cast<std::size_t>(pe.sj)],
                pe.medianDeg
            });
        }
    }
    return removed;
}

std::vector<SubProblem> extractActiveConnectedSubProblems(const SubProblem& sub) {
    const int32_t subN = static_cast<int32_t>(sub.globalIds.size());
    const MatchGraph g = buildMatchGraph(subN, sub.matches);
    std::vector<SubProblem> parts;
    for (const auto& comp : g.components) {
        if (comp.size() < 2) continue;
        SubProblem part;
        const int32_t pN = static_cast<int32_t>(comp.size());
        part.globalIds.reserve(comp.size());
        part.features.reserve(comp.size());
        part.cameras.reserve(comp.size());
        part.inlierWeights.assign(comp.size(), 0);
        for (int32_t k = 0; k < pN; ++k) {
            const int32_t srcIdx = comp[static_cast<std::size_t>(k)];
            part.globalIds.push_back(sub.globalIds[static_cast<std::size_t>(srcIdx)]);
            cv::detail::ImageFeatures f = sub.features[static_cast<std::size_t>(srcIdx)];
            f.img_idx = k;
            part.features.push_back(std::move(f));
            part.cameras.push_back(sub.cameras[static_cast<std::size_t>(srcIdx)]);
        }
        part.matches.resize(static_cast<std::size_t>(pN * pN));
        for (int32_t i = 0; i < pN; ++i) {
            for (int32_t j = 0; j < pN; ++j) {
                if (i == j) continue;
                const auto& m = sub.matches[static_cast<std::size_t>(
                    comp[static_cast<std::size_t>(i)] * subN + comp[static_cast<std::size_t>(j)])];
                if (m.confidence <= kBundleConfThresh || m.num_inliers <= 0 || m.H.empty()) continue;
                cv::detail::MatchesInfo rm = m;
                rm.src_img_idx = i;
                rm.dst_img_idx = j;
                if (i < j) {
                    part.inlierWeights[static_cast<std::size_t>(i)] += m.num_inliers;
                    part.inlierWeights[static_cast<std::size_t>(j)] += m.num_inliers;
                }
                part.matches[static_cast<std::size_t>(i * pN + j)] = std::move(rm);
            }
        }
        parts.push_back(std::move(part));
    }
    return parts;
}

bool finalizeConnectedComponent(
    const SubProblem& sub,
    const std::vector<cv::Matx33d>& seedR,
    std::vector<cv::Matx33d>& outLeveled,
    std::vector<double>& outNodeResidualPx,
    double& outMeanReprojPx,
    double& outSumReprojPx,
    int32_t& outEdgeCount
) {
    const int32_t subN = static_cast<int32_t>(sub.globalIds.size());
    std::vector<cv::Matx33d> baR(static_cast<std::size_t>(subN));
    std::vector<cv::Matx33d> compSeedR(static_cast<std::size_t>(subN));
    std::vector<cv::Matx33d> kMats(static_cast<std::size_t>(subN));

    for (int32_t k = 0; k < subN; ++k) {
        const auto ortho = orthonormalizeSo3(sub.cameras[static_cast<std::size_t>(k)].R);
        if (!ortho.ok || !isValidSo3(ortho.value)) return false;
        baR[static_cast<std::size_t>(k)] = ortho.value;
        compSeedR[static_cast<std::size_t>(k)] =
            seedR[static_cast<std::size_t>(sub.globalIds[static_cast<std::size_t>(k)])];
        const auto& c = sub.cameras[static_cast<std::size_t>(k)];
        kMats[static_cast<std::size_t>(k)] =
            cv::Matx33d(c.focal, 0.0, c.ppx, 0.0, c.focal * c.aspect, c.ppy, 0.0, 0.0, 1.0);
    }

    const auto kabschRes = solveKabschRotation(baR, compSeedR);
    if (!kabschRes.ok) return false;
    const cv::Matx33d gcT = kabschRes.value.t();

    outLeveled.resize(static_cast<std::size_t>(subN));
    for (int32_t k = 0; k < subN; ++k) {
        const auto lvl = orthonormalizeSo3(gcT * baR[static_cast<std::size_t>(k)]);
        if (!lvl.ok || !isValidSo3(lvl.value)) return false;
        outLeveled[static_cast<std::size_t>(k)] = lvl.value;
    }

    outNodeResidualPx.assign(static_cast<std::size_t>(subN), 0.0);
    std::vector<int32_t> counts(static_cast<std::size_t>(subN), 0);
    outSumReprojPx = 0.0;
    outEdgeCount = 0;

    for (int32_t si = 0; si < subN; ++si) {
        for (int32_t sj = si + 1; sj < subN; ++sj) {
            const auto& mi = sub.matches[static_cast<std::size_t>(si * subN + sj)];
            if (mi.confidence <= kBundleConfThresh || mi.num_inliers <= 0 || mi.H.empty()) continue;
            std::vector<cv::Point2d> ptsA;
            std::vector<cv::Point2d> ptsB;
            ptsA.reserve(static_cast<std::size_t>(mi.num_inliers));
            ptsB.reserve(static_cast<std::size_t>(mi.num_inliers));
            for (std::size_t mk = 0; mk < mi.matches.size(); ++mk) {
                if (mi.inliers_mask[mk] == 0) continue;
                const auto& dm = mi.matches[mk];
                const auto& p1 = sub.features[static_cast<std::size_t>(si)].keypoints[static_cast<std::size_t>(dm.queryIdx)].pt;
                const auto& p2 = sub.features[static_cast<std::size_t>(sj)].keypoints[static_cast<std::size_t>(dm.trainIdx)].pt;
                ptsA.emplace_back(p1.x, p1.y);
                ptsB.emplace_back(p2.x, p2.y);
            }
            const auto errRes = reprojectionErrorPx(
                outLeveled[static_cast<std::size_t>(si)],
                kMats[static_cast<std::size_t>(si)],
                outLeveled[static_cast<std::size_t>(sj)],
                kMats[static_cast<std::size_t>(sj)],
                ptsA,
                ptsB
            );
            if (!errRes.ok || !std::isfinite(errRes.value)) return false;
            outSumReprojPx += errRes.value;
            ++outEdgeCount;
            outNodeResidualPx[static_cast<std::size_t>(si)] += errRes.value;
            counts[static_cast<std::size_t>(si)] += 1;
            outNodeResidualPx[static_cast<std::size_t>(sj)] += errRes.value;
            counts[static_cast<std::size_t>(sj)] += 1;
        }
    }

    for (int32_t k = 0; k < subN; ++k) {
        if (counts[static_cast<std::size_t>(k)] > 0) {
            outNodeResidualPx[static_cast<std::size_t>(k)] /= static_cast<double>(counts[static_cast<std::size_t>(k)]);
        }
    }
    outMeanReprojPx = (outEdgeCount > 0) ? (outSumReprojPx / static_cast<double>(outEdgeCount)) : 0.0;
    return outEdgeCount > 0;
}

}  // namespace spherecam::detail
