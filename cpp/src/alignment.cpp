#include "spherecam/alignment.hpp"

#include <opencv2/stitching/detail/motion_estimators.hpp>

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <utility>

#include "alignment_solver.hpp"
#include "spherecam/feature_io.hpp"
#include "spherecam/kabsch.hpp"

namespace spherecam {
namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kRadToDeg = 180.0 / kPi;

// Minimum horizontal vector length of frame 0 forward ray needed to define azimuth.
constexpr double kMinHorizNorm = 1e-6;
// Minimum angular distance clamp (radians) for inverse-angle interpolation weights.
constexpr double kMinInterpAngleRad = 1e-4;

void interpolateUnsolvedFrames(
    int32_t nFrames,
    const std::vector<cv::Matx33d>& seedR,
    std::vector<cv::Matx33d>& solvedR,
    std::vector<std::string>& sources,
    std::vector<double>& residualPx,
    std::vector<std::string>& warnings
) {
    std::vector<int32_t> solvedIds;
    std::vector<cv::Matx33d> solvedCorrs(static_cast<std::size_t>(nFrames));
    for (int32_t i = 0; i < nFrames; ++i) {
        if (sources[static_cast<std::size_t>(i)] == "BA") {
            solvedIds.push_back(i);
            solvedCorrs[static_cast<std::size_t>(i)] =
                solvedR[static_cast<std::size_t>(i)] * seedR[static_cast<std::size_t>(i)].t();
        }
    }

    if (solvedIds.empty()) {
        warnings.push_back("IMU_ONLY_ALIGNMENT");
        for (int32_t i = 0; i < nFrames; ++i) {
            solvedR[static_cast<std::size_t>(i)] = seedR[static_cast<std::size_t>(i)];
            sources[static_cast<std::size_t>(i)] = "IMU";
            residualPx[static_cast<std::size_t>(i)] = 0.0;
        }
        return;
    }

    for (int32_t u = 0; u < nFrames; ++u) {
        if (sources[static_cast<std::size_t>(u)] == "BA") continue;
        const cv::Vec3d fwdU(
            seedR[static_cast<std::size_t>(u)](0, 2),
            seedR[static_cast<std::size_t>(u)](1, 2),
            seedR[static_cast<std::size_t>(u)](2, 2)
        );

        std::vector<std::pair<double, int32_t>> dists;
        dists.reserve(solvedIds.size());
        for (int32_t sId : solvedIds) {
            const cv::Vec3d fwdS(
                seedR[static_cast<std::size_t>(sId)](0, 2),
                seedR[static_cast<std::size_t>(sId)](1, 2),
                seedR[static_cast<std::size_t>(sId)](2, 2)
            );
            const double ang = std::acos(std::clamp(fwdU.dot(fwdS), -1.0, 1.0));
            dists.emplace_back(ang, sId);
        }

        const std::size_t kTake = std::min(kInterpNearestSolvedCount, dists.size());
        std::partial_sort(
            dists.begin(),
            dists.begin() + static_cast<std::ptrdiff_t>(kTake),
            dists.end(),
            [](const auto& a, const auto& b) { return a.first < b.first; }
        );

        std::vector<cv::Matx33d> nearestCorrs;
        std::vector<double> nearestWeights;
        nearestCorrs.reserve(kTake);
        nearestWeights.reserve(kTake);
        for (std::size_t k = 0; k < kTake; ++k) {
            nearestCorrs.push_back(solvedCorrs[static_cast<std::size_t>(dists[k].second)]);
            nearestWeights.push_back(1.0 / std::max(dists[k].first, kMinInterpAngleRad));
        }

        const auto avgCorr = averageRotationsWeighted(nearestCorrs, nearestWeights);
        if (avgCorr.ok) {
            const auto interpR = orthonormalizeSo3(avgCorr.value * seedR[static_cast<std::size_t>(u)]);
            if (interpR.ok) {
                solvedR[static_cast<std::size_t>(u)] = interpR.value;
                sources[static_cast<std::size_t>(u)] = "INTERP";
            }
        }
    }
}

}  // namespace

double weightedMedianFocal(const std::vector<std::pair<double, int32_t>>& focalWeights) {
    std::vector<std::pair<double, int64_t>> valid;
    valid.reserve(focalWeights.size());
    int64_t totalW = 0;
    for (const auto& fw : focalWeights) {
        if (std::isfinite(fw.first) && fw.first > 0.0) {
            const int64_t w = std::max<int32_t>(1, fw.second);
            valid.emplace_back(fw.first, w);
            totalW += w;
        }
    }
    if (valid.empty() || totalW <= 0) {
        return 0.0;
    }
    std::sort(valid.begin(), valid.end(), [](const auto& a, const auto& b) {
        return a.first < b.first;
    });
    // Weighted median: first focal value whose cumulative integer inlier weight reaches >= 50%.
    const double halfW = 0.5 * static_cast<double>(totalW);
    int64_t cumW = 0;
    for (std::size_t i = 0; i < valid.size(); ++i) {
        cumW += valid[i].second;
        if (static_cast<double>(cumW) > halfW || i + 1 == valid.size()) {
            return valid[i].first;
        }
        if (static_cast<double>(cumW) == halfW) {
            return 0.5 * (valid[i].first + valid[i + 1].first);
        }
    }
    return valid.back().first;
}

double centerPanoramaAboutY(std::vector<cv::Matx33d>& rotations) {
    if (rotations.empty()) {
        return 0.0;
    }
    const double fx = rotations[0](0, 2);
    const double fz = rotations[0](2, 2);
    if (std::hypot(fx, fz) < kMinHorizNorm) {
        return 0.0;
    }
    // Azimuth of frame 0 forward axis in CV XZ plane; rotate all frames by -azimuth about +y_V.
    const double yawOffsetDeg = -std::atan2(fx, fz) * kRadToDeg;
    const cv::Matx33d rCenter = rotationAboutCvYDeg(yawOffsetDeg);
    for (cv::Matx33d& r : rotations) {
        r = rCenter * r;
    }
    return yawOffsetDeg;
}

Result<AlignmentResult> alignCameras(
    const SessionData& session,
    const FeatureSet& features,
    const MatchingResult& matching,
    const std::string& workDir,
    const MemoryPlan& /*plan*/,
    ProgressReporter& reporter,
    CheckpointLedger& ledger
) {
    if (workDir.empty()) {
        return Result<AlignmentResult>::failure(StitchErrorCode::INVALID_REQUEST, "workDir is empty");
    }
    const int32_t nFrames = static_cast<int32_t>(session.frames.size());
    if (nFrames < kMinAlignmentFrames) {
        return Result<AlignmentResult>::failure(
            StitchErrorCode::ALIGNMENT_FAILED,
            "Alignment requires at least 3 frames in session"
        );
    }
    if (static_cast<int32_t>(features.frames.size()) != nFrames || matching.numFrames != nFrames) {
        return Result<AlignmentResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "FeatureSet and MatchingResult frame counts must match SessionData"
        );
    }

    try {
        checkCancelled();

        std::vector<const FrameFeatureMeta*> metaById(static_cast<std::size_t>(nFrames), nullptr);
        for (const FrameFeatureMeta& m : features.frames) {
            if (m.frameId < 0 || m.frameId >= nFrames || metaById[static_cast<std::size_t>(m.frameId)] != nullptr) {
                return Result<AlignmentResult>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Invalid or duplicate frameId in FeatureSet"
                );
            }
            metaById[static_cast<std::size_t>(m.frameId)] = &m;
        }

        std::vector<cv::Matx33d> seedR(static_cast<std::size_t>(nFrames));
        for (int32_t i = 0; i < nFrames; ++i) {
            const auto& sf = session.frames[static_cast<std::size_t>(i)];
            seedR[static_cast<std::size_t>(sf.id)] =
                cameraRotationCv(sf.quat, session.camera.sensorOrientation);
        }

        const double workScale = (session.camera.imageWidth > 0 && metaById[0]->imgSize.width > 0)
                                     ? (static_cast<double>(metaById[0]->imgSize.width) /
                                        static_cast<double>(session.camera.imageWidth))
                                     : (1.0 / metaById[0]->scaleToFull);
        const double seedFocalWork = session.camera.fxPx * workScale;
        const double aspect = (session.camera.fxPx > 0.0) ? (session.camera.fyPx / session.camera.fxPx) : 1.0;

        const std::string camPath = camerasFilePath(workDir);
        if (ledger.isDone(StageId::ALIGNMENT)) {
            const Result<AlignedCamerasFile> cached = loadCameras(camPath);
            if (cached.ok && static_cast<int32_t>(cached.value.cameras.size()) == nFrames) {
                AlignmentResult resumed;
                resumed.camerasFile = std::move(cached.value);
                resumed.seedRotations = std::move(seedR);
                resumed.seedFocalWork = seedFocalWork;
                resumed.componentCount = matching.graph.componentCount();
                resumed.resumedFromCheckpoint = true;
                for (const auto& c : resumed.camerasFile.cameras) {
                    if (c.source == "BA") ++resumed.baFrameCount;
                    else if (c.source == "INTERP") ++resumed.interpFrameCount;
                    else ++resumed.imuFrameCount;
                }
                reporter.jumpCompletedStage(StageId::ALIGNMENT);
                return Result<AlignmentResult>::success(std::move(resumed));
            }
            const Status inv = ledger.invalidateFrom(StageId::ALIGNMENT);
            if (!inv.ok) {
                return Result<AlignmentResult>::failure(inv.errorCode, inv.errorMessage);
            }
        }

        reporter.beginStage(StageId::ALIGNMENT);

        std::vector<cv::detail::ImageFeatures> allFeatures(static_cast<std::size_t>(nFrames));
        std::vector<cv::detail::CameraParams> seedCameras(static_cast<std::size_t>(nFrames));
        for (int32_t i = 0; i < nFrames; ++i) {
            checkCancelled();
            const FrameFeatureMeta* meta = metaById[static_cast<std::size_t>(i)];
            const cv::Matx33d kWork = workIntrinsics(session.camera, meta->imgSize);
            seedCameras[static_cast<std::size_t>(i)].focal = kWork(0, 0);
            seedCameras[static_cast<std::size_t>(i)].aspect = aspect;
            seedCameras[static_cast<std::size_t>(i)].ppx = kWork(0, 2);
            seedCameras[static_cast<std::size_t>(i)].ppy = kWork(1, 2);
            seedCameras[static_cast<std::size_t>(i)].R = matx33dToMat32f(seedR[static_cast<std::size_t>(i)]);
            seedCameras[static_cast<std::size_t>(i)].t = cv::Mat::zeros(3, 1, CV_32F);

            allFeatures[static_cast<std::size_t>(i)].img_idx = i;
            allFeatures[static_cast<std::size_t>(i)].img_size = meta->imgSize;
            if (!meta->featureless && meta->keypointCount >= static_cast<uint32_t>(kMinFeaturesForMatching)) {
                const Result<FrameFeatureData> fdRes = loadFeatures(meta->featPath);
                if (!fdRes.ok) {
                    return Result<AlignmentResult>::failure(fdRes.errorCode, fdRes.errorMessage);
                }
                allFeatures[static_cast<std::size_t>(i)].keypoints = fdRes.value.keypoints;
            }
        }

        std::vector<detail::SubProblem> subProblems;
        for (const auto& comp : matching.graph.components) {
            if (comp.size() >= 2) {
                const detail::SubProblem rawSub =
                    detail::buildSubProblem(comp, allFeatures, matching, seedCameras);
                auto activeParts = detail::extractActiveConnectedSubProblems(rawSub);
                for (auto& part : activeParts) {
                    subProblems.push_back(std::move(part));
                }
            }
        }

        const int64_t totalSteps = std::max<int64_t>(1, static_cast<int64_t>(subProblems.size()) * 2 + 1);
        int64_t stepDone = 0;

        // Pass 1: estimate per-camera focals + rotations per component via BundleAdjusterRay.
        std::vector<std::pair<double, int32_t>> focalWeights;
        for (auto& sub : subProblems) {
            checkCancelled();
            cv::detail::BundleAdjusterRay rayAdjuster;
            cv::Mat mask = cv::Mat::zeros(3, 3, CV_8U);
            mask.at<uchar>(0, 0) = 1;
            rayAdjuster.setRefinementMask(mask);

            if (detail::runAdjusterSliced(rayAdjuster, sub.features, sub.matches, sub.cameras)) {
                for (std::size_t k = 0; k < sub.cameras.size(); ++k) {
                    focalWeights.emplace_back(sub.cameras[k].focal, sub.inlierWeights[k]);
                }
            } else {
                for (std::size_t k = 0; k < sub.globalIds.size(); ++k) {
                    sub.cameras[k] = seedCameras[static_cast<std::size_t>(sub.globalIds[k])];
                }
            }
            reporter.update(++stepDone, totalSteps);
        }

        std::vector<std::string> warnings;
        double fShared = weightedMedianFocal(focalWeights);
        if (fShared <= 0.0) {
            fShared = seedFocalWork;
        } else if (seedFocalWork > 0.0 &&
                   std::abs(fShared - seedFocalWork) / seedFocalWork > kMaxFocalDeviationFraction) {
            warnings.push_back("FOCAL_CLAMPED_TO_SEED");
            fShared = seedFocalWork;
        }

        // Pass 2: fix fShared, refine rotations only, prune outliers, re-run, level via Kabsch.
        std::vector<cv::Matx33d> solvedR = seedR;
        std::vector<std::string> sources(static_cast<std::size_t>(nFrames), "IMU");
        std::vector<double> residualPx(static_cast<std::size_t>(nFrames), 0.0);
        std::vector<RemovedPairRecord> allRemoved;
        double sumEdgeReproj = 0.0;
        int32_t countEdgeReproj = 0;

        for (auto& sub : subProblems) {
            checkCancelled();
            for (auto& cam : sub.cameras) cam.focal = fShared;

            detail::FixedFocalRayAdjuster rotAdjuster;
            bool pass2Ok = detail::runAdjusterSliced(rotAdjuster, sub.features, sub.matches, sub.cameras);
            std::vector<detail::SubProblem> finalParts;
            if (pass2Ok) {
                const auto removed = detail::pruneOutlierPairs(sub);
                if (!removed.empty()) {
                    allRemoved.insert(allRemoved.end(), removed.begin(), removed.end());
                    finalParts = detail::extractActiveConnectedSubProblems(sub);
                    for (auto& part : finalParts) {
                        detail::FixedFocalRayAdjuster rerunAdjuster;
                        if (!detail::runAdjusterSliced(rerunAdjuster, part.features, part.matches, part.cameras)) {
                            part.matches.clear();
                        }
                    }
                } else {
                    finalParts.push_back(std::move(sub));
                }
            }

            if (finalParts.empty()) {
                warnings.push_back("COMPONENT_FALLBACK_IMU");
            } else {
                for (const auto& part : finalParts) {
                    std::vector<cv::Matx33d> leveledComp;
                    std::vector<double> nodeRes;
                    double meanReproj = 0.0;
                    double sumReproj = 0.0;
                    int32_t edgeCount = 0;
                    const bool ok = !part.matches.empty() &&
                        detail::finalizeConnectedComponent(
                            part, seedR, leveledComp, nodeRes, meanReproj, sumReproj, edgeCount);
                    if (!ok || meanReproj > kMaxComponentReprojPx) {
                        warnings.push_back("COMPONENT_FALLBACK_IMU");
                        continue;
                    }
                    sumEdgeReproj += sumReproj;
                    countEdgeReproj += edgeCount;
                    for (std::size_t k = 0; k < part.globalIds.size(); ++k) {
                        const int32_t gid = part.globalIds[k];
                        solvedR[static_cast<std::size_t>(gid)] = leveledComp[k];
                        sources[static_cast<std::size_t>(gid)] = "BA";
                        residualPx[static_cast<std::size_t>(gid)] = nodeRes[k];
                    }
                }
            }
            reporter.update(++stepDone, totalSteps);
        }

        interpolateUnsolvedFrames(nFrames, seedR, solvedR, sources, residualPx, warnings);

        double sumDelta = 0.0;
        double maxDelta = 0.0;
        for (int32_t i = 0; i < nFrames; ++i) {
            const double d = rotationAngleDeg(solvedR[static_cast<std::size_t>(i)], seedR[static_cast<std::size_t>(i)]);
            sumDelta += d;
            maxDelta = std::max(maxDelta, d);
        }

        const double yawOffsetDeg = centerPanoramaAboutY(solvedR);
        for (cv::Matx33d& r : solvedR) {
            const auto clean = orthonormalizeSo3(r);
            if (!clean.ok) return Result<AlignmentResult>::failure(clean.errorCode, clean.errorMessage);
            r = clean.value;
        }

        AlignmentResult out;
        out.seedRotations = std::move(seedR);
        out.seedFocalWork = seedFocalWork;
        out.meanReprojErrorPx = (countEdgeReproj > 0) ? (sumEdgeReproj / static_cast<double>(countEdgeReproj)) : 0.0;
        out.meanSeedDeltaDeg = sumDelta / static_cast<double>(nFrames);
        out.maxSeedDeltaDeg = maxDelta;
        out.componentCount = matching.graph.componentCount();
        out.removedPairs = std::move(allRemoved);

        out.camerasFile.schemaVersion = kCamerasSchemaVersion;
        out.camerasFile.workScale = workScale;
        out.camerasFile.focalWork = fShared;
        out.camerasFile.focalFull = fShared / workScale;
        out.camerasFile.aspect = aspect;
        out.camerasFile.ppxFull = session.camera.cxPx;
        out.camerasFile.ppyFull = session.camera.cyPx;
        out.camerasFile.yawOffsetDeg = yawOffsetDeg;
        out.camerasFile.warnings = std::move(warnings);
        out.camerasFile.cameras.reserve(static_cast<std::size_t>(nFrames));

        for (int32_t i = 0; i < nFrames; ++i) {
            AlignedCamera ac;
            ac.id = i;
            ac.R = solvedR[static_cast<std::size_t>(i)];
            ac.source = sources[static_cast<std::size_t>(i)];
            ac.residualPx = residualPx[static_cast<std::size_t>(i)];
            if (ac.source == "BA") ++out.baFrameCount;
            else if (ac.source == "INTERP") ++out.interpFrameCount;
            else ++out.imuFrameCount;
            out.camerasFile.cameras.push_back(std::move(ac));
        }

        const Status saveSt = saveCameras(camPath, out.camerasFile);
        if (!saveSt.ok) return Result<AlignmentResult>::failure(saveSt.errorCode, saveSt.errorMessage);

        const Status doneSt = ledger.markDone(StageId::ALIGNMENT);
        if (!doneSt.ok) return Result<AlignmentResult>::failure(doneSt.errorCode, doneSt.errorMessage);
        reporter.update(totalSteps, totalSteps);
        reporter.endStage();

        return Result<AlignmentResult>::success(std::move(out));
    } catch (const CancelledException&) {
        return Result<AlignmentResult>::failure(
            StitchErrorCode::CANCELLED,
            "Alignment stage cancelled"
        );
    }
}

}  // namespace spherecam
