#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <string>
#include <vector>

#include "spherecam/alignment.hpp"
#include "spherecam/cancel.hpp"
#include "spherecam/canvas.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/features.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/gain.hpp"
#include "spherecam/image_io.hpp"
#include "spherecam/matching.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/report.hpp"
#include "spherecam/seams.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"
#include "spherecam/warp.hpp"

namespace {

std::string synthDirOrSkip() {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    return (env != nullptr && *env != '\0') ? std::string(env) : std::string{};
}

spherecam::CheckpointInputs makeCheckpointInputs(
    const spherecam::SessionData& session,
    const std::vector<spherecam::FrameInfo>& frames,
    const spherecam::MemoryPlan& plan
) {
    spherecam::CheckpointInputs ci;
    ci.sessionId = session.sessionId;
    ci.featureType = "SIFT";
    ci.canvasWidth = plan.effectiveCanvasW;
    ci.jpegQuality = 95;
    ci.seamFinder = spherecam::seamFinderToString(plan.seamFinder);
    ci.numBands = plan.numBands;
    ci.hdrFusion = session.capture.hdr;
    for (const auto& f : frames) {
        spherecam::CheckpointFrameInput cfi;
        cfi.file = session.frames[static_cast<std::size_t>(f.id)].file;
        cfi.width = f.width;
        cfi.height = f.height;
        ci.frames.push_back(std::move(cfi));
    }
    return ci;
}

void verifyExclusiveCoverage(
    const spherecam::SeamsResult& seams,
    const std::vector<cv::Mat>& origMasks
) {
    const int32_t w = seams.metadata.seamCanvasW;
    const int32_t h = seams.metadata.seamCanvasH;
    cv::Mat ownerCounts = cv::Mat::zeros(h, w, CV_32SC1);
    cv::Mat covered = cv::Mat::zeros(h, w, CV_8UC1);

    REQUIRE(seams.seamMasks.size() == seams.metadata.frames.size());
    for (std::size_t i = 0; i < seams.seamMasks.size(); ++i) {
        const auto& fp = seams.metadata.frames[i].roi;
        const cv::Mat& sm = seams.seamMasks[i];
        REQUIRE(!sm.empty());
        REQUIRE(sm.cols == fp.width);
        REQUIRE(sm.rows == fp.height);
        for (const auto& sl : spherecam::splitRoiSlices(fp, w)) {
            for (int32_t ly = 0; ly < fp.height; ++ly) {
                const int32_t cy = fp.y0 + ly;
                const uint8_t* sRow = sm.ptr<uint8_t>(ly) + sl.srcX0;
                const uint8_t* oRow = origMasks.empty() ? nullptr : (origMasks[i].ptr<uint8_t>(ly) + sl.srcX0);
                int32_t* cntRow = ownerCounts.ptr<int32_t>(cy) + sl.dstX0;
                uint8_t* covRow = covered.ptr<uint8_t>(cy) + sl.dstX0;
                for (int32_t dx = 0; dx < sl.width; ++dx) {
                    if (sRow[dx] != 0) {
                        cntRow[dx] += 1;
                    }
                    if (oRow != nullptr && oRow[dx] != 0) {
                        covRow[dx] = 255;
                    }
                }
            }
        }
    }

    int64_t doubleOwned = 0;
    int64_t unownedCovered = 0;
    for (int32_t cy = 0; cy < h; ++cy) {
        const int32_t* cnt = ownerCounts.ptr<int32_t>(cy);
        const uint8_t* cov = covered.ptr<uint8_t>(cy);
        for (int32_t cx = 0; cx < w; ++cx) {
            if (cnt[cx] > 1) ++doubleOwned;
            if (!origMasks.empty() && cov[cx] != 0 && cnt[cx] != 1) ++unownedCovered;
        }
    }
    CHECK(doubleOwned == 0);
    CHECK(unownedCovered == 0);
    CHECK(seams.metadata.unownedPixels == 0);
}

}  // namespace

TEST_CASE("findSeamsFromWarped cuts synthetic 2-frame wrap overlap inside overlap, not at border") {
    constexpr int32_t kCanvasW = 512;
    constexpr int32_t kCanvasH = 256;

    // Frame 0 sits on [360, 560) (wraps onto [0, 48)).
    // Frame 1 sits on [-20, 180) (wraps onto [492, 512)).
    // Overlap spans [492, 512) union [0, 48) -> 68 columns centered across the 0/Wc border!
    // Left part of overlap has a bright stripe in frame 1; middle-to-right matches cleanly so
    // GraphCut must place the cut inside the overlap rather than along x=0 or x=Wc-1.
    spherecam::WarpedFrame f0;
    f0.roi = {360, 40, 200, 160, false, false, true};
    f0.bgr8 = cv::Mat(160, 200, CV_8UC3, cv::Scalar(110, 120, 130));
    f0.mask8 = cv::Mat(160, 200, CV_8UC1, cv::Scalar(255));

    spherecam::WarpedFrame f1;
    f1.roi = {-20, 40, 200, 160, false, true, false};
    f1.bgr8 = cv::Mat(160, 200, CV_8UC3, cv::Scalar(110, 120, 130));
    f1.mask8 = cv::Mat(160, 200, CV_8UC1, cv::Scalar(255));
    // Strong color mismatch in frame 1's left half of overlap [0..35] pushes cut away from left edge.
    f1.bgr8(cv::Rect(0, 0, 35, 160)).setTo(cv::Scalar(20, 200, 220));
    // Strong color mismatch near frame 0's right end [185..200] pushes cut away from right edge.
    f0.bgr8(cv::Rect(185, 0, 15, 160)).setTo(cv::Scalar(230, 30, 40));

    std::vector<cv::Mat> origMasks = {f0.mask8.clone(), f1.mask8.clone()};
    std::vector<spherecam::WarpedFrame> warped = {std::move(f0), std::move(f1)};
    std::vector<spherecam::FrameGain> gains = {{0, {1, 1, 1}, {1, 1, 1}}, {1, {1, 1, 1}, {1, 1, 1}}};

    const auto res = spherecam::findSeamsFromWarped(
        warped, gains, kCanvasW, spherecam::SeamFinderKind::GRAPH_CUT, 1.0
    );
    REQUIRE(res.ok);
    verifyExclusiveCoverage(res.value, origMasks);

    // Check column ownership across columns [Wc-5, Wc) and [0, 5): no forced flip right at x=0/Wc-1.
    std::vector<int32_t> ownerAtRow120(kCanvasW, -1);
    for (int32_t fIdx = 0; fIdx < 2; ++fIdx) {
        const auto& fp = res.value.metadata.frames[static_cast<std::size_t>(fIdx)].roi;
        const auto& sm = res.value.seamMasks[static_cast<std::size_t>(fIdx)];
        for (const auto& sl : spherecam::splitRoiSlices(fp, kCanvasW)) {
            const int32_t ly = 120 - fp.y0;
            const uint8_t* ptr = sm.ptr<uint8_t>(ly) + sl.srcX0;
            for (int32_t dx = 0; dx < sl.width; ++dx) {
                if (ptr[dx] != 0) {
                    ownerAtRow120[static_cast<std::size_t>(sl.dstX0 + dx)] = fIdx;
                }
            }
        }
    }

    // Columns [0..15) should still be owned by frame 0 (inside the matching low-cost region),
    // confirming the cut did NOT snap to x = 0 / Wc - 1.
    CHECK(ownerAtRow120[0] == 0);
    CHECK(ownerAtRow120[static_cast<std::size_t>(kCanvasW - 1)] == 0);
    CHECK(res.value.metadata.frames[0].ownedPixels > 10000);
    CHECK(res.value.metadata.frames[1].ownedPixels > 10000);
    CHECK(kCanvasH > 0);
}

TEST_CASE("findSeamsFromWarped Voronoi fallback guarantees exclusive coverage on 3-way overlap") {
    constexpr int32_t kCanvasW = 512;
    std::vector<spherecam::WarpedFrame> warped(3);
    warped[0].roi = {40, 20, 140, 140, false, false, false};
    warped[1].roi = {100, 20, 140, 140, false, false, false};
    warped[2].roi = {70, 80, 140, 140, false, false, false};
    for (int i = 0; i < 3; ++i) {
        warped[static_cast<std::size_t>(i)].bgr8 = cv::Mat(140, 140, CV_8UC3, cv::Scalar(120, 120, 120));
        warped[static_cast<std::size_t>(i)].mask8 = cv::Mat(140, 140, CV_8UC1, cv::Scalar(255));
    }
    std::vector<cv::Mat> origMasks = {
        warped[0].mask8.clone(), warped[1].mask8.clone(), warped[2].mask8.clone()
    };
    std::vector<spherecam::FrameGain> gains = {
        {0, {1, 1, 1}, {1, 1, 1}},
        {1, {1, 1, 1}, {1, 1, 1}},
        {2, {1, 1, 1}, {1, 1, 1}},
    };

    const auto res = spherecam::findSeamsFromWarped(
        warped, gains, kCanvasW, spherecam::SeamFinderKind::VORONOI, 1.0
    );
    REQUIRE(res.ok);
    verifyExclusiveCoverage(res.value, origMasks);
}

TEST_CASE("findSeams end-to-end on SPHERECAM_SYNTH_DIR clean and exposure sessions") {
    const std::string synthRoot = synthDirOrSkip();
    if (synthRoot.empty()) {
        MESSAGE("Skipping SPHERECAM_SYNTH_DIR seam tests (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    // 1. Clean fixture: GraphCut, full/exclusive coverage, wrap continuity, RSS < plan, checkpoint & Voronoi.
    {
        const std::filesystem::path sessionDir = std::filesystem::path(synthRoot) / "clean";
        const auto workDir = std::filesystem::temp_directory_path() / "spherecam_test_seams_clean_work";
        spherecam::removeDirectoryRecursive(workDir.string());
        REQUIRE(spherecam::ensureDirectory(workDir.string()).ok);

        const auto sessionRes = spherecam::loadSession(sessionDir.string(), true);
        REQUIRE(sessionRes.ok);
        const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, sessionDir.string());
        REQUIRE(framesRes.ok);

        const auto planRes = spherecam::planMemory(
            4096,
            static_cast<int32_t>(framesRes.value.size()),
            sessionRes.value.camera.imageWidth,
            sessionRes.value.camera.imageHeight,
            500, 0, false, 4
        );
        REQUIRE(planRes.ok);

        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir.string(),
            makeCheckpointInputs(sessionRes.value, framesRes.value, planRes.value)
        );
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);

        const auto featRes = spherecam::extractFeatures(
            framesRes.value, workDir.string(), planRes.value, spherecam::FeatureKind::SIFT, rep, ledgerRes.value
        );
        REQUIRE(featRes.ok);
        const auto matchRes = spherecam::matchNeighbors(
            sessionRes.value, featRes.value, workDir.string(), planRes.value, rep, ledgerRes.value
        );
        REQUIRE(matchRes.ok);
        const auto alignRes = spherecam::alignCameras(
            sessionRes.value, featRes.value, matchRes.value, workDir.string(), planRes.value, rep, ledgerRes.value
        );
        REQUIRE(alignRes.ok);

        const auto seamsRes = spherecam::findSeams(
            sessionRes.value, framesRes.value, alignRes.value.camerasFile,
            workDir.string(), planRes.value, rep, ledgerRes.value
        );
        REQUIRE(seamsRes.ok);
        CHECK(!seamsRes.value.resumedFromCheckpoint);
        CHECK(seamsRes.value.metadata.unownedPixels == 0);
        CHECK(seamsRes.value.metadata.coveredFraction > 0.90);
        CHECK(std::filesystem::exists(spherecam::gainsFilePath(workDir.string())));
        CHECK(std::filesystem::exists(spherecam::seamsJsonPath(workDir.string())));

        verifyExclusiveCoverage(seamsRes.value, {});

        // Check wrap columns [0, 5) vs [Wc - 5, Wc): no spurious uniform border cut at x=0/Wc-1.
        const int32_t w = seamsRes.value.metadata.seamCanvasW;
        const int32_t h = seamsRes.value.metadata.seamCanvasH;
        cv::Mat ownerMap(h, w, CV_32SC1, cv::Scalar(-1));
        for (std::size_t i = 0; i < seamsRes.value.seamMasks.size(); ++i) {
            const auto& fp = seamsRes.value.metadata.frames[i].roi;
            const auto& sm = seamsRes.value.seamMasks[i];
            for (const auto& sl : spherecam::splitRoiSlices(fp, w)) {
                for (int32_t ly = 0; ly < fp.height; ++ly) {
                    const uint8_t* sRow = sm.ptr<uint8_t>(ly) + sl.srcX0;
                    int32_t* oRow = ownerMap.ptr<int32_t>(fp.y0 + ly) + sl.dstX0;
                    for (int32_t dx = 0; dx < sl.width; ++dx) {
                        if (sRow[dx] != 0) oRow[dx] = static_cast<int32_t>(i);
                    }
                }
            }
        }
        int32_t wrapSameOwner = 0;
        int32_t wrapActive = 0;
        for (int32_t cy = 0; cy < h; ++cy) {
            const int32_t leftO = ownerMap.at<int32_t>(cy, 0);
            const int32_t rightO = ownerMap.at<int32_t>(cy, w - 1);
            if (leftO >= 0 && rightO >= 0) {
                ++wrapActive;
                if (leftO == rightO) ++wrapSameOwner;
            }
        }
        // Almost all active rows across 0/Wc-1 share the same owner continuously.
        CHECK(wrapActive > h / 2);
        CHECK(static_cast<double>(wrapSameOwner) / static_cast<double>(wrapActive) > 0.90);

        const std::string previewPng = (workDir / "seams_preview.png").string();
        REQUIRE(spherecam::renderSeamsPreview(seamsRes.value, previewPng).ok);
        CHECK(std::filesystem::exists(previewPng));

        const double peakRss = spherecam::readPeakRssMb();
        MESSAGE("Clean seams: covered=" << seamsRes.value.metadata.coveredFraction
                << ", meanSeamLen=" << seamsRes.value.metadata.meanSeamLengthPx
                << " px, seamEnergy=" << seamsRes.value.metadata.seamEnergy
                << ", RSS=" << peakRss << " MiB vs plan=" << planRes.value.estimatedPeakMb.seams << " MiB");
        CHECK(peakRss < static_cast<double>(planRes.value.estimatedPeakMb.seams));

        // Checkpoint resume path.
        const auto seamsResumed = spherecam::findSeams(
            sessionRes.value, framesRes.value, alignRes.value.camerasFile,
            workDir.string(), planRes.value, rep, ledgerRes.value
        );
        REQUIRE(seamsResumed.ok);
        CHECK(seamsResumed.value.resumedFromCheckpoint);

        // Voronoi path (degrade level 2) must also produce 0 unowned & exclusive ownership.
        const auto planVoronoi = spherecam::planMemory(
            4096,
            static_cast<int32_t>(framesRes.value.size()),
            sessionRes.value.camera.imageWidth,
            sessionRes.value.camera.imageHeight,
            500, 2, false, 2
        );
        REQUIRE(planVoronoi.ok);
        REQUIRE(planVoronoi.value.seamFinder == spherecam::SeamFinderKind::VORONOI);
        auto ledgerVoronoi = spherecam::CheckpointLedger::loadOrRecover(
            workDir.string(),
            makeCheckpointInputs(sessionRes.value, framesRes.value, planVoronoi.value)
        );
        REQUIRE(ledgerVoronoi.ok);
        const auto seamsVoronoi = spherecam::findSeams(
            sessionRes.value, framesRes.value, alignRes.value.camerasFile,
            workDir.string(), planVoronoi.value, rep, ledgerVoronoi.value
        );
        REQUIRE(seamsVoronoi.ok);
        CHECK(seamsVoronoi.value.metadata.unownedPixels == 0);
        verifyExclusiveCoverage(seamsVoronoi.value, {});

        // Cancellation test.
        REQUIRE(ledgerVoronoi.value.invalidateFrom(spherecam::StageId::SEAMS).ok);
        spherecam::requestCancel();
        const auto cancelledRes = spherecam::findSeams(
            sessionRes.value, framesRes.value, alignRes.value.camerasFile,
            workDir.string(), planVoronoi.value, rep, ledgerVoronoi.value
        );
        spherecam::resetCancel();
        CHECK(!cancelledRes.ok);
        CHECK(cancelledRes.errorCode == spherecam::StitchErrorCode::CANCELLED);

        spherecam::removeDirectoryRecursive(workDir.string());
    }

    // 2. Exposure fixture: verify mean absolute color step across seams after gains < 4/255.
    {
        const std::filesystem::path sessionDir = std::filesystem::path(synthRoot) / "exposure";
        const auto workDir = std::filesystem::temp_directory_path() / "spherecam_test_seams_exposure_work";
        spherecam::removeDirectoryRecursive(workDir.string());
        REQUIRE(spherecam::ensureDirectory(workDir.string()).ok);

        const auto sessionRes = spherecam::loadSession(sessionDir.string(), true);
        REQUIRE(sessionRes.ok);
        const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, sessionDir.string());
        REQUIRE(framesRes.ok);

        const auto planRes = spherecam::planMemory(
            4096,
            static_cast<int32_t>(framesRes.value.size()),
            sessionRes.value.camera.imageWidth,
            sessionRes.value.camera.imageHeight,
            500, 0, false, 4
        );
        REQUIRE(planRes.ok);
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir.string(),
            makeCheckpointInputs(sessionRes.value, framesRes.value, planRes.value)
        );
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);

        const auto featRes = spherecam::extractFeatures(
            framesRes.value, workDir.string(), planRes.value, spherecam::FeatureKind::SIFT, rep, ledgerRes.value
        );
        REQUIRE(featRes.ok);
        const auto matchRes = spherecam::matchNeighbors(
            sessionRes.value, featRes.value, workDir.string(), planRes.value, rep, ledgerRes.value
        );
        REQUIRE(matchRes.ok);
        const auto alignRes = spherecam::alignCameras(
            sessionRes.value, featRes.value, matchRes.value, workDir.string(), planRes.value, rep, ledgerRes.value
        );
        REQUIRE(alignRes.ok);
        const auto seamsRes = spherecam::findSeams(
            sessionRes.value, framesRes.value, alignRes.value.camerasFile,
            workDir.string(), planRes.value, rep, ledgerRes.value
        );
        REQUIRE(seamsRes.ok);
        CHECK(seamsRes.value.metadata.unownedPixels == 0);

        // Composite gain-compensated frames onto seam canvas and measure cross-seam step.
        const int32_t w = seamsRes.value.metadata.seamCanvasW;
        const int32_t h = seamsRes.value.metadata.seamCanvasH;
        const double sSeam = spherecam::canvasScale(w);
        const double targetScale = std::clamp(sSeam / alignRes.value.camerasFile.focalFull, 0.05, 1.0);

        cv::Mat ownerMap(h, w, CV_32SC1, cv::Scalar(-1));
        cv::Mat gainComposite = cv::Mat::zeros(h, w, CV_32FC3);
        for (std::size_t i = 0; i < framesRes.value.size(); ++i) {
            const auto& f = framesRes.value[i];
            const double fullMp = static_cast<double>(f.width * f.height) / 1e6;
            const auto loaded = spherecam::loadForWork(f.path, std::max(0.02, fullMp * targetScale * targetScale));
            REQUIRE(loaded.ok);
            const auto cam = alignRes.value.camerasFile.cameraParamAt(i, loaded.value.scale);
            const auto& fp = seamsRes.value.metadata.frames[i].roi;
            const auto wf = spherecam::warpToRoi(loaded.value.bgr8, cam, w, fp);
            REQUIRE(wf.ok);
            const cv::Mat gFloat = spherecam::applyGammaGainFloat(
                wf.value.bgr8, wf.value.mask8, seamsRes.value.gains[i].gammaBgr
            );
            const cv::Mat& sm = seamsRes.value.seamMasks[i];
            for (const auto& sl : spherecam::splitRoiSlices(fp, w)) {
                for (int32_t ly = 0; ly < fp.height; ++ly) {
                    const uint8_t* sPtr = sm.ptr<uint8_t>(ly) + sl.srcX0;
                    const cv::Vec3f* gPtr = gFloat.ptr<cv::Vec3f>(ly) + sl.srcX0;
                    int32_t* oPtr = ownerMap.ptr<int32_t>(fp.y0 + ly) + sl.dstX0;
                    cv::Vec3f* cPtr = gainComposite.ptr<cv::Vec3f>(fp.y0 + ly) + sl.dstX0;
                    for (int32_t dx = 0; dx < sl.width; ++dx) {
                        if (sPtr[dx] != 0) {
                            oPtr[dx] = static_cast<int32_t>(i);
                            cPtr[dx] = gPtr[dx];
                        }
                    }
                }
            }
        }

        double sumStep = 0.0;
        int64_t stepCount = 0;
        for (int32_t cy = 0; cy < h; ++cy) {
            for (int32_t cx = 0; cx < w; ++cx) {
                const int32_t o = ownerMap.at<int32_t>(cy, cx);
                if (o < 0) continue;
                const int32_t right = (cx + 1 < w) ? (cx + 1) : 0;
                const int32_t oR = ownerMap.at<int32_t>(cy, right);
                if (oR >= 0 && oR != o) {
                    const cv::Vec3f p0 = gainComposite.at<cv::Vec3f>(cy, cx);
                    const cv::Vec3f p1 = gainComposite.at<cv::Vec3f>(cy, right);
                    for (int c = 0; c < 3; ++c) {
                        sumStep += std::abs(p0[c] - p1[c]);
                    }
                    stepCount += 3;
                }
                if (cy + 1 < h) {
                    const int32_t oD = ownerMap.at<int32_t>(cy + 1, cx);
                    if (oD >= 0 && oD != o) {
                        const cv::Vec3f p0 = gainComposite.at<cv::Vec3f>(cy, cx);
                        const cv::Vec3f p1 = gainComposite.at<cv::Vec3f>(cy + 1, cx);
                        for (int c = 0; c < 3; ++c) {
                            sumStep += std::abs(p0[c] - p1[c]);
                        }
                        stepCount += 3;
                    }
                }
            }
        }
        REQUIRE(stepCount > 0);
        const double meanStepU8 = sumStep / static_cast<double>(stepCount);
        MESSAGE("Synthetic exposure mean abs color step across seams: " << meanStepU8 << " / 255");
        CHECK(meanStepU8 < 4.0);

        spherecam::removeDirectoryRecursive(workDir.string());
    }
}
