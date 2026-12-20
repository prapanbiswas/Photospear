#include "spherecam/seams.hpp"

#include <opencv2/stitching/detail/seam_finders.hpp>

#include <algorithm>
#include <cmath>
#include <utility>

#include "seams_helpers.hpp"
#include "spherecam/image_io.hpp"

namespace spherecam {
namespace {

// Megapixel factor.
constexpr double kBytesInMegapixel = 1'000'000.0;

}  // namespace

Result<SeamsResult> findSeamsFromWarped(
    std::vector<WarpedFrame>& warpedFrames,
    const std::vector<FrameGain>& gains,
    int32_t seamCanvasW,
    SeamFinderKind finderKind,
    double seamScale
) {
    if (seamCanvasW <= 0 || (seamCanvasW % 2) != 0) {
        return Result<SeamsResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "seamCanvasW must be an even integer > 0"
        );
    }
    if (warpedFrames.empty() || warpedFrames.size() != gains.size()) {
        return Result<SeamsResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "warpedFrames and gains must be non-empty with equal size"
        );
    }

    const int32_t nFrames = static_cast<int32_t>(warpedFrames.size());
    std::vector<FrameFootprint> rois(static_cast<std::size_t>(nFrames));
    std::vector<cv::Mat> origMasks(static_cast<std::size_t>(nFrames));
    std::vector<cv::Mat> srcFloatBgr(static_cast<std::size_t>(nFrames));
    std::vector<cv::UMat> frameSrcUMats(static_cast<std::size_t>(nFrames));

    int32_t maxNonPoleW = 0;
    int32_t maxAnyW = 0;
    for (int32_t i = 0; i < nFrames; ++i) {
        checkCancelled();
        auto& wf = warpedFrames[static_cast<std::size_t>(i)];
        if (wf.bgr8.empty() || wf.bgr8.type() != CV_8UC3 ||
            wf.mask8.empty() || wf.mask8.type() != CV_8UC1 ||
            wf.bgr8.size() != wf.mask8.size()) {
            return Result<SeamsResult>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Invalid warped frame buffer at index " + std::to_string(i)
            );
        }
        rois[static_cast<std::size_t>(i)] = wf.roi;
        origMasks[static_cast<std::size_t>(i)] = wf.mask8;
        srcFloatBgr[static_cast<std::size_t>(i)] = applyGammaGainFloat(
            wf.bgr8, wf.mask8, gains[static_cast<std::size_t>(i)].gammaBgr
        );
        // Release input BGR8 immediately so float buffers do not coexist with BGR8 in GraphCut.
        wf.bgr8.release();
        srcFloatBgr[static_cast<std::size_t>(i)].copyTo(frameSrcUMats[static_cast<std::size_t>(i)]);

        maxAnyW = std::max(maxAnyW, wf.roi.width);
        if (!wf.roi.isPoleFrame && wf.roi.width < seamCanvasW) {
            maxNonPoleW = std::max(maxNonPoleW, wf.roi.width);
        }
    }

    const int32_t extE = (maxNonPoleW > 0) ? maxNonPoleW : maxAnyW;
    const int32_t extMinX = -extE;
    const int32_t extMaxX = seamCanvasW + extE;
    const int32_t shifts[3] = {-seamCanvasW, 0, seamCanvasW};

    std::vector<detail::SeamInstanceMeta> instMeta;
    std::vector<cv::UMat> instSrcs;
    std::vector<cv::Point> instCorners;
    std::vector<cv::UMat> instMasks;

    for (int32_t i = 0; i < nFrames; ++i) {
        const auto idx = static_cast<std::size_t>(i);
        const FrameFootprint& fp = rois[idx];
        const bool fullSpan = fp.isPoleFrame || fp.width >= seamCanvasW;

        for (int32_t shift : shifts) {
            if (!fullSpan) {
                const int32_t sx0 = fp.x0 + shift;
                const int32_t sx1 = sx0 + fp.width;
                if (std::max(sx0, extMinX) >= std::min(sx1, extMaxX)) {
                    continue;
                }
                detail::SeamInstanceMeta meta;
                meta.frameId = i;
                meta.shiftPx = shift;
                meta.srcXOffset = 0;
                meta.width = fp.width;
                meta.height = fp.height;
                meta.corner = cv::Point(sx0, fp.y0);
                instMeta.push_back(meta);
                instSrcs.push_back(frameSrcUMats[idx]);
                instCorners.push_back(meta.corner);
                cv::UMat maskCopy;
                origMasks[idx].copyTo(maskCopy);
                instMasks.push_back(std::move(maskCopy));
            } else if (shift == 0) {
                detail::SeamInstanceMeta meta;
                meta.frameId = i;
                meta.shiftPx = 0;
                meta.srcXOffset = 0;
                meta.width = fp.width;
                meta.height = fp.height;
                meta.corner = cv::Point(fp.x0, fp.y0);
                instMeta.push_back(meta);
                instSrcs.push_back(frameSrcUMats[idx]);
                instCorners.push_back(meta.corner);
                cv::UMat maskCopy;
                origMasks[idx].copyTo(maskCopy);
                instMasks.push_back(std::move(maskCopy));
            } else {
                // Crop shifted pole instances strictly to the [-extE, 0) / [Wc, Wc + extE) margin.
                const int32_t sliceW = std::min(extE, fp.width);
                if (sliceW <= 0) {
                    continue;
                }
                const int32_t srcOff = (shift < 0) ? (fp.width - sliceW) : 0;
                const int32_t cornerX = (shift < 0) ? (-sliceW) : seamCanvasW;

                detail::SeamInstanceMeta meta;
                meta.frameId = i;
                meta.shiftPx = shift;
                meta.srcXOffset = srcOff;
                meta.width = sliceW;
                meta.height = fp.height;
                meta.corner = cv::Point(cornerX, fp.y0);
                instMeta.push_back(meta);
                instCorners.push_back(meta.corner);

                const cv::Rect cropRect(srcOff, 0, sliceW, fp.height);
                cv::UMat srcSlice;
                srcFloatBgr[idx](cropRect).copyTo(srcSlice);
                instSrcs.push_back(std::move(srcSlice));

                cv::UMat maskSlice;
                origMasks[idx](cropRect).copyTo(maskSlice);
                instMasks.push_back(std::move(maskSlice));
            }
        }
    }

    frameSrcUMats.clear();
    checkCancelled();

    {
        cv::Ptr<cv::detail::SeamFinder> finder;
        if (finderKind == SeamFinderKind::GRAPH_CUT) {
            finder = cv::makePtr<cv::detail::GraphCutSeamFinder>(
                cv::detail::GraphCutSeamFinderBase::COST_COLOR_GRAD
            );
        } else {
            finder = cv::makePtr<cv::detail::VoronoiSeamFinder>();
        }
        finder->find(instSrcs, instCorners, instMasks);
    }

    checkCancelled();

    // Release OpenCV UMat src references before folding so peak RAM drops immediately.
    instSrcs.clear();
    std::vector<cv::Mat> instMasksMat(instMasks.size());
    for (std::size_t k = 0; k < instMasks.size(); ++k) {
        instMasks[k].copyTo(instMasksMat[k]);
    }
    instMasks.clear();

    SeamsResult out;
    out.gains = gains;
    out.metadata.schemaVersion = kSeamsSchemaVersion;
    out.metadata.seamCanvasW = seamCanvasW;
    out.metadata.seamCanvasH = canvasHeight(seamCanvasW);
    out.metadata.seamScale = seamScale;
    out.metadata.seamFinder = seamFinderToString(finderKind);

    cv::Mat ownerMap;
    cv::Mat coveredMap;
    const Status foldSt = detail::foldAndReconcileOwnership(
        seamCanvasW, rois, origMasks, instMeta, instMasksMat,
        ownerMap, coveredMap, out.seamMasks
    );
    instMasksMat.clear();
    if (!foldSt.ok) {
        return Result<SeamsResult>::failure(foldSt.errorCode, foldSt.errorMessage);
    }

    const Status metricsSt = detail::computeSeamQualityMetrics(
        seamCanvasW, ownerMap, coveredMap, rois, origMasks, out.seamMasks,
        srcFloatBgr, out.metadata
    );
    srcFloatBgr.clear();
    if (!metricsSt.ok) {
        return Result<SeamsResult>::failure(metricsSt.errorCode, metricsSt.errorMessage);
    }

    return Result<SeamsResult>::success(std::move(out));
}

Result<SeamsResult> findSeams(
    const SessionData& /*session*/,
    const std::vector<FrameInfo>& frames,
    const AlignedCamerasFile& cameras,
    const std::string& workDir,
    const MemoryPlan& plan,
    ProgressReporter& reporter,
    CheckpointLedger& ledger
) {
    if (workDir.empty()) {
        return Result<SeamsResult>::failure(StitchErrorCode::INVALID_REQUEST, "workDir is empty");
    }
    const int32_t nFrames = static_cast<int32_t>(frames.size());
    if (nFrames <= 0 || static_cast<int32_t>(cameras.cameras.size()) != nFrames) {
        return Result<SeamsResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Frame count must match AlignedCamerasFile camera count"
        );
    }
    if (cameras.focalFull <= 0.0) {
        return Result<SeamsResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "AlignedCamerasFile focalFull must be > 0"
        );
    }

    try {
        checkCancelled();

        const int32_t seamCanvasW = plan.seamCanvasW;
        if (ledger.isDone(StageId::SEAMS)) {
            const auto cached = detail::tryLoadSeamsCheckpoint(
                workDir, seamCanvasW, plan.seamFinder, nFrames
            );
            if (cached.ok) {
                reporter.jumpCompletedStage(StageId::SEAMS);
                return cached;
            }
            const Status inv = ledger.invalidateFrom(StageId::SEAMS);
            if (!inv.ok) {
                return Result<SeamsResult>::failure(inv.errorCode, inv.errorMessage);
            }
        }

        reporter.beginStage(StageId::SEAMS);

        const int64_t totalSteps = static_cast<int64_t>(nFrames) + 3;
        int64_t stepDone = 0;

        // Decode each frame once at the resolution matching the seam canvas pixel density.
        const double sSeam = canvasScale(seamCanvasW);
        const double targetLinearScale = std::clamp(
            sSeam / cameras.focalFull,
            kMinSeamDecodeScale,
            1.0
        );

        std::vector<WarpedFrame> warpedFrames;
        warpedFrames.reserve(static_cast<std::size_t>(nFrames));

        for (int32_t i = 0; i < nFrames; ++i) {
            checkCancelled();
            const FrameInfo& f = frames[static_cast<std::size_t>(i)];
            const double fullMp =
                static_cast<double>(f.width) * static_cast<double>(f.height) / kBytesInMegapixel;
            const double targetMp = std::clamp(
                fullMp * targetLinearScale * targetLinearScale,
                kMinSeamTargetMp,
                fullMp
            );

            const auto loadRes = loadForWork(f.path, targetMp);
            if (!loadRes.ok) {
                return Result<SeamsResult>::failure(loadRes.errorCode, loadRes.errorMessage);
            }
            const LoadedImage& loaded = loadRes.value;
            const cv::detail::CameraParams cam = cameras.cameraParamAt(
                static_cast<std::size_t>(i),
                loaded.scale
            );

            const auto fpRes = computeFootprint(cam, loaded.bgr8.size(), seamCanvasW);
            if (!fpRes.ok) {
                return Result<SeamsResult>::failure(fpRes.errorCode, fpRes.errorMessage);
            }
            const auto warpRes = warpToRoi(loaded.bgr8, cam, seamCanvasW, fpRes.value);
            if (!warpRes.ok) {
                return Result<SeamsResult>::failure(warpRes.errorCode, warpRes.errorMessage);
            }
            warpedFrames.push_back(std::move(warpRes.value));
            reporter.update(++stepDone, totalSteps);
        }

        checkCancelled();
        const auto gainRes = computeGainCompensation(warpedFrames, seamCanvasW);
        if (!gainRes.ok) {
            return Result<SeamsResult>::failure(gainRes.errorCode, gainRes.errorMessage);
        }
        const Status saveGainsSt = saveGains(gainsFilePath(workDir), gainRes.value.gains);
        if (!saveGainsSt.ok) {
            return Result<SeamsResult>::failure(saveGainsSt.errorCode, saveGainsSt.errorMessage);
        }
        reporter.update(++stepDone, totalSteps);

        checkCancelled();
        auto seamsRes = findSeamsFromWarped(
            warpedFrames,
            gainRes.value.gains,
            seamCanvasW,
            plan.seamFinder,
            targetLinearScale
        );
        warpedFrames.clear();
        if (!seamsRes.ok) {
            return seamsRes;
        }
        reporter.update(++stepDone, totalSteps);

        checkCancelled();
        const Status saveOutSt = detail::saveSeamsOutputs(
            workDir, seamsRes.value.metadata, seamsRes.value.seamMasks
        );
        if (!saveOutSt.ok) {
            return Result<SeamsResult>::failure(saveOutSt.errorCode, saveOutSt.errorMessage);
        }
        const Status markSt = ledger.markDone(StageId::SEAMS);
        if (!markSt.ok) {
            return Result<SeamsResult>::failure(markSt.errorCode, markSt.errorMessage);
        }
        reporter.update(totalSteps, totalSteps);
        reporter.endStage();

        return seamsRes;
    } catch (const CancelledException&) {
        return Result<SeamsResult>::failure(
            StitchErrorCode::CANCELLED,
            "Seams stage cancelled"
        );
    }
}

}  // namespace spherecam
