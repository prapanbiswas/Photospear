#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>

#include "spherecam/alignment.hpp"
#include "spherecam/cancel.hpp"
#include "spherecam/canvas.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/compose.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/features.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/gain.hpp"
#include "spherecam/kabsch.hpp"
#include "spherecam/matching.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/report.hpp"
#include "spherecam/seams.hpp"
#include "spherecam/session.hpp"
#include "spherecam/tiles.hpp"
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

cv::Mat assembleTilesToBgr(const std::string& workDir, const spherecam::TileGridSpec& grid) {
    cv::Mat canvas(grid.canvasH, grid.canvasW, CV_8UC3, cv::Scalar(0, 0, 0));
    std::vector<uint8_t> tileBytes;
    for (const spherecam::BlendTile& tile : grid.tiles) {
        const std::string path = spherecam::tileFilePath(workDir, tile);
        const std::size_t expected =
            static_cast<std::size_t>(tile.core.width) *
            static_cast<std::size_t>(tile.core.height) * 3;
        tileBytes.resize(expected);
        std::ifstream ifs(path, std::ios::binary);
        REQUIRE(ifs.is_open());
        REQUIRE(static_cast<bool>(ifs.read(
            reinterpret_cast<char*>(tileBytes.data()),
            static_cast<std::streamsize>(expected))));
        for (int32_t y = 0; y < tile.core.height; ++y) {
            uint8_t* dst = canvas.ptr<uint8_t>(tile.core.y + y) + tile.core.x * 3;
            const uint8_t* src = tileBytes.data() + static_cast<std::size_t>(y) * tile.core.width * 3;
            for (int32_t x = 0; x < tile.core.width; ++x) {
                dst[x * 3 + 0] = src[x * 3 + 2];
                dst[x * 3 + 1] = src[x * 3 + 1];
                dst[x * 3 + 2] = src[x * 3 + 0];
            }
        }
    }
    return canvas;
}

cv::Mat buildCoverageMask(
    const spherecam::SeamsResult& seams,
    int32_t canvasW,
    int32_t canvasH
) {
    cv::Mat seamCov = cv::Mat::zeros(seams.metadata.seamCanvasH, seams.metadata.seamCanvasW, CV_8UC1);
    for (std::size_t i = 0; i < seams.seamMasks.size(); ++i) {
        const auto& fp = seams.metadata.frames[i].roi;
        const cv::Mat& sm = seams.seamMasks[i];
        for (const auto& sl : spherecam::splitRoiSlices(fp, seams.metadata.seamCanvasW)) {
            for (int32_t ly = 0; ly < fp.height; ++ly) {
                const uint8_t* src = sm.ptr<uint8_t>(ly) + sl.srcX0;
                uint8_t* dst = seamCov.ptr<uint8_t>(fp.y0 + ly) + sl.dstX0;
                for (int32_t dx = 0; dx < sl.width; ++dx) {
                    if (src[dx] != 0) {
                        dst[dx] = 255;
                    }
                }
            }
        }
    }
    cv::Mat cov;
    cv::resize(seamCov, cov, cv::Size(canvasW, canvasH), 0.0, 0.0, cv::INTER_NEAREST);
    return cov;
}

struct PipelineFixture {
    spherecam::SessionData session;
    std::vector<spherecam::FrameInfo> frames;
    spherecam::MemoryPlan plan;
    spherecam::AlignedCamerasFile cameras;
    spherecam::SeamsResult seams;
};

PipelineFixture runThroughSeams(
    const std::filesystem::path& sessionDir,
    const std::filesystem::path& workDir,
    int32_t canvasW,
    int32_t degradeLevel
) {
    spherecam::removeDirectoryRecursive(workDir.string());
    REQUIRE(spherecam::ensureDirectory(workDir.string()).ok);

    const auto sessionRes = spherecam::loadSession(sessionDir.string(), true);
    REQUIRE(sessionRes.ok);
    const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, sessionDir.string());
    REQUIRE(framesRes.ok);

    const auto planRes = spherecam::planMemory(
        canvasW,
        static_cast<int32_t>(framesRes.value.size()),
        sessionRes.value.camera.imageWidth,
        sessionRes.value.camera.imageHeight,
        500, degradeLevel, false, 4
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

    return PipelineFixture{
        sessionRes.value,
        framesRes.value,
        planRes.value,
        alignRes.value.camerasFile,
        seamsRes.value
    };
}

}  // namespace

TEST_CASE("computeGainsHash is deterministic and sensitive to gain edits") {
    std::vector<spherecam::FrameGain> gains = {
        {0, {1.0, 1.0, 1.0}, {1.0, 1.0, 1.0}},
        {1, {1.02, 0.99, 1.01}, {1.01, 0.995, 1.005}},
    };
    const std::string h0 = spherecam::computeGainsHash(gains);
    CHECK(h0.size() == 16);
    CHECK(h0 == spherecam::computeGainsHash(gains));
    gains[1].gammaBgr[0] = 1.03;
    CHECK(h0 != spherecam::computeGainsHash(gains));
}

TEST_CASE("warpToRect matches warpToRoi and supports cropped source offset") {
    constexpr int32_t kCanvasW = 1024;
    constexpr int32_t kW = 320;
    constexpr int32_t kH = 240;

    cv::Mat src(kH, kW, CV_8UC3);
    for (int32_t y = 0; y < kH; ++y) {
        for (int32_t x = 0; x < kW; ++x) {
            src.at<cv::Vec3b>(y, x) = cv::Vec3b(
                static_cast<uint8_t>((x * 3 + y) % 255),
                static_cast<uint8_t>((y * 5 + 29) % 255),
                static_cast<uint8_t>(((x ^ y) * 11) % 255)
            );
        }
    }

    cv::detail::CameraParams cam;
    cam.focal = 260.0;
    cam.aspect = 1.0;
    cam.ppx = 160.0;
    cam.ppy = 120.0;
    const cv::Matx33d r = spherecam::rotationAboutCvYDeg(178.0);
    cam.R = cv::Mat(3, 3, CV_32F);
    for (int i = 0; i < 3; ++i) {
        for (int j = 0; j < 3; ++j) {
            cam.R.at<float>(i, j) = static_cast<float>(r(i, j));
        }
    }
    cam.t = cv::Mat::zeros(3, 1, CV_32F);

    const auto fp = spherecam::computeFootprint(cam, src.size(), kCanvasW);
    REQUIRE(fp.ok);
    const auto fullWarp = spherecam::warpToRoi(src, cam, kCanvasW, fp.value);
    REQUIRE(fullWarp.ok);

    // Target a wrapped sub-rect starting inside negative unwrapped coordinates.
    const cv::Rect subRect(fp.value.x0 + 12 - kCanvasW, fp.value.y0 + 10, fp.value.width - 24, fp.value.height - 20);
    const cv::Point subOffset(40, 30);
    const cv::Mat subSrc = src(cv::Rect(subOffset.x, subOffset.y, 240, 180)).clone();

    const auto shiftedWarp = spherecam::warpToRect(
        subSrc, cam, kCanvasW, subRect, src.size(), subOffset
    );
    REQUIRE(shiftedWarp.ok);

    const cv::Rect inFull(12, 10, subRect.width, subRect.height);
    const cv::Mat expectedBgr = fullWarp.value.bgr8(inFull);
    const cv::Mat expectedMask = fullWarp.value.mask8(inFull);

    // Every pixel active inside the cropped buffer matches fullWarp identically.
    int32_t matched = 0;
    for (int32_t y = 0; y < subRect.height; ++y) {
        for (int32_t x = 0; x < subRect.width; ++x) {
            if (shiftedWarp.value.mask8.at<uint8_t>(y, x) != 0) {
                CHECK(expectedMask.at<uint8_t>(y, x) != 0);
                CHECK(shiftedWarp.value.bgr8.at<cv::Vec3b>(y, x) == expectedBgr.at<cv::Vec3b>(y, x));
                ++matched;
            }
        }
    }
    CHECK(matched > 5000);
}

TEST_CASE("composeTiles FeatherBlender fallback (numBands=1) and assembleBlendPreview") {
    const auto tmpDir = std::filesystem::temp_directory_path() / "spherecam_test_feather";
    spherecam::removeDirectoryRecursive(tmpDir.string());
    const auto framesDir = tmpDir / "frames";
    const auto workDir = tmpDir / "work";
    REQUIRE(spherecam::ensureDirectory(framesDir.string()).ok);
    REQUIRE(spherecam::ensureDirectory(workDir.string()).ok);

    // Two 400x300 frames at 0 deg and 30 deg yaw on a 512x256 canvas with numBands = 1 (FeatherBlender).
    std::vector<spherecam::FrameInfo> frames(2);
    spherecam::SessionData session;
    session.sessionId = "feather_unit";
    session.camera.imageWidth = 400;
    session.camera.imageHeight = 300;
    session.camera.hfovDeg = 60.0;

    spherecam::AlignedCamerasFile camFile;
    camFile.focalFull = 200.0 / std::tan(30.0 * 3.141592653589793 / 180.0);
    camFile.ppxFull = 200.0;
    camFile.ppyFull = 150.0;

    spherecam::SeamsResult seams;
    seams.metadata.seamCanvasW = 256;
    seams.metadata.seamCanvasH = 128;

    for (int32_t i = 0; i < 2; ++i) {
        const std::string fname = "f00" + std::to_string(i) + ".jpg";
        const std::string fpath = (framesDir / fname).string();
        cv::Mat img(300, 400, CV_8UC3, (i == 0) ? cv::Scalar(180, 120, 60) : cv::Scalar(60, 140, 200));
        REQUIRE(cv::imwrite(fpath, img, {cv::IMWRITE_JPEG_QUALITY, 95}));

        auto& fi = frames[static_cast<std::size_t>(i)];
        fi.id = i;
        fi.path = fpath;
        fi.width = 400;
        fi.height = 300;
        spherecam::SessionFrame sf;
        sf.id = i;
        sf.file = "frames/" + fname;
        session.frames.push_back(sf);

        spherecam::AlignedCamera ac;
        ac.id = i;
        ac.R = spherecam::rotationAboutCvYDeg(i == 0 ? 0.0 : 30.0);
        camFile.cameras.push_back(ac);

        const auto seamFp = spherecam::computeFootprint(
            camFile.cameraParamAt(static_cast<std::size_t>(i), 0.5),
            cv::Size(200, 150),
            256
        );
        REQUIRE(seamFp.ok);
        spherecam::SeamFrameInfo sfi;
        sfi.frameId = i;
        sfi.roi = seamFp.value;
        sfi.footprintPixels = static_cast<int64_t>(seamFp.value.width) * seamFp.value.height;
        sfi.ownedPixels = sfi.footprintPixels;
        sfi.maskFile = spherecam::seamMaskFileName(i);
        seams.metadata.frames.push_back(std::move(sfi));
        seams.seamMasks.push_back(cv::Mat(seamFp.value.height, seamFp.value.width, CV_8UC1, cv::Scalar(255)));
        seams.gains.push_back({i, {1.0, 1.0, 1.0}, {1.0, 1.0, 1.0}});
    }

    spherecam::MemoryPlan plan;
    plan.requestedCanvasW = 512;
    plan.effectiveCanvasW = 512;
    plan.effectiveCanvasH = 256;
    plan.tileCoreW = 256;
    plan.tileCoreH = 256;
    plan.tileRows = 1;
    plan.tileCols = 2;
    plan.margin = 16;
    plan.numBands = 1;
    plan.seamFinder = spherecam::SeamFinderKind::VORONOI;

    spherecam::CheckpointInputs ci;
    ci.sessionId = session.sessionId;
    ci.featureType = "SIFT";
    ci.canvasWidth = 512;
    ci.seamFinder = "VORONOI";
    ci.numBands = 1;
    for (int32_t i = 0; i < 2; ++i) {
        ci.frames.push_back({session.frames[static_cast<std::size_t>(i)].file, 400, 300, {}});
    }
    auto ledger = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), ci);
    REQUIRE(ledger.ok);

    spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);
    spherecam::ComposeOptions opts;
    opts.verifyNoCoveredUnowned = true;
    const auto blendRes = spherecam::composeTiles(
        session, frames, camFile, seams, workDir.string(), plan, rep, ledger.value, opts
    );
    REQUIRE(blendRes.ok);
    CHECK(blendRes.value.tilesTotal == 2);
    CHECK(blendRes.value.tilesComputed == 2);
    CHECK(blendRes.value.unownedCoveredCheckPixels == 0);
    CHECK(ledger.value.isDone(spherecam::StageId::BLEND));

    const std::string previewPath = (workDir / "blend_preview.png").string();
    REQUIRE(spherecam::assembleBlendPreview(workDir.string(), previewPath, 256).ok);
    const cv::Mat previewImg = cv::imread(previewPath, cv::IMREAD_COLOR);
    REQUIRE(!previewImg.empty());
    CHECK(previewImg.cols == 256);
    CHECK(previewImg.rows == 128);

    // Truncating one tile causes assembleBlendPreview to fail with IO_ERROR.
    const std::string tile0 = spherecam::tileFilePath(workDir.string(), blendRes.value.grid.tiles[0]);
    REQUIRE(spherecam::writeFileAtomic(tile0, "short").ok);
    const auto badPreview = spherecam::assembleBlendPreview(workDir.string(), previewPath, 256);
    CHECK(!badPreview.ok);
    CHECK(badPreview.errorCode == spherecam::StitchErrorCode::IO_ERROR);

    spherecam::removeDirectoryRecursive(tmpDir.string());
}

TEST_CASE("composeTiles end-to-end equivalence, wrap, PSNR, exposure, RSS, resume, and corrupt JPEG") {
    const std::string synthRoot = synthDirOrSkip();
    if (synthRoot.empty()) {
        MESSAGE("Skipping SPHERECAM_SYNTH_DIR compose tests (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    constexpr int32_t kCanvasW = 2048;
    constexpr int32_t kCanvasH = 1024;
    const std::filesystem::path cleanSession = std::filesystem::path(synthRoot) / "clean";
    const auto workTiled = std::filesystem::temp_directory_path() / "spherecam_test_compose_tiled";
    const auto workSingle = std::filesystem::temp_directory_path() / "spherecam_test_compose_single";

    const PipelineFixture cleanFix = runThroughSeams(cleanSession, workTiled, kCanvasW, 0);

    // (a) Multi-tile blend (512x512 cores = 8 tiles) vs single-tile reference (2048x1024).
    spherecam::ProgressReporter repTiled(spherecam::defaultStageWeights(false), nullptr);
    auto ledgerTiled = spherecam::CheckpointLedger::loadOrRecover(
        workTiled.string(),
        makeCheckpointInputs(cleanFix.session, cleanFix.frames, cleanFix.plan)
    );
    REQUIRE(ledgerTiled.ok);

    spherecam::ComposeOptions optsTiled;
    optsTiled.overrideCoreW = 512;
    optsTiled.overrideCoreH = 512;
    optsTiled.verifyNoCoveredUnowned = true;
    const auto tiledRes = spherecam::composeTiles(
        cleanFix.session, cleanFix.frames, cleanFix.cameras, cleanFix.seams,
        workTiled.string(), cleanFix.plan, repTiled, ledgerTiled.value, optsTiled
    );
    REQUIRE(tiledRes.ok);
    CHECK(tiledRes.value.tilesTotal == 8);
    CHECK(tiledRes.value.unownedCoveredCheckPixels == 0);
    CHECK(tiledRes.value.uncoveredFraction < 0.10);

    // Print RSS vs planner estimate (e).
    const double peakRssMb = spherecam::readPeakRssMb();
    MESSAGE("Clean blend 2048x1024: RSS=" << peakRssMb
            << " MiB vs plan.blend=" << cleanFix.plan.estimatedPeakMb.blend << " MiB");
    CHECK(peakRssMb <= static_cast<double>(cleanFix.plan.estimatedPeakMb.blend));

    // Single-tile reference run.
    const PipelineFixture singleFix = runThroughSeams(cleanSession, workSingle, kCanvasW, 0);
    spherecam::ProgressReporter repSingle(spherecam::defaultStageWeights(false), nullptr);
    auto ledgerSingle = spherecam::CheckpointLedger::loadOrRecover(
        workSingle.string(),
        makeCheckpointInputs(singleFix.session, singleFix.frames, singleFix.plan)
    );
    REQUIRE(ledgerSingle.ok);

    spherecam::ComposeOptions optsSingle;
    optsSingle.overrideCoreW = kCanvasW;
    optsSingle.overrideCoreH = kCanvasH;
    const auto singleRes = spherecam::composeTiles(
        singleFix.session, singleFix.frames, singleFix.cameras, singleFix.seams,
        workSingle.string(), singleFix.plan, repSingle, ledgerSingle.value, optsSingle
    );
    REQUIRE(singleRes.ok);
    CHECK(singleRes.value.tilesTotal == 1);

    const cv::Mat tiledPano = assembleTilesToBgr(workTiled.string(), tiledRes.value.grid);
    const cv::Mat singlePano = assembleTilesToBgr(workSingle.string(), singleRes.value.grid);
    cv::Mat absDiff;
    cv::absdiff(tiledPano, singlePano, absDiff);
    const cv::Scalar meanCh = cv::mean(absDiff);
    const double meanAbsDiff = (meanCh[0] + meanCh[1] + meanCh[2]) / 3.0;
    double maxAbsDiff = 0.0;
    cv::minMaxLoc(absDiff.reshape(1), nullptr, &maxAbsDiff);
    MESSAGE("512px-tiled vs 1-tile reference: meanAbsDiff=" << meanAbsDiff
            << "/255, maxAbsDiff=" << maxAbsDiff << "/255");
    CHECK(meanAbsDiff <= 1.0);
    CHECK(maxAbsDiff <= 4.0);

    // (b) Wrap continuity across column 0 and column Wc-1.
    std::vector<double> colDiffs;
    colDiffs.reserve(static_cast<std::size_t>(kCanvasW - 1));
    auto colMeanDiff = [&](int32_t xA, int32_t xB) {
        double sum = 0.0;
        for (int32_t y = 0; y < kCanvasH; ++y) {
            const cv::Vec3b a = tiledPano.at<cv::Vec3b>(y, xA);
            const cv::Vec3b b = tiledPano.at<cv::Vec3b>(y, xB);
            sum += std::abs(static_cast<int>(a[0]) - static_cast<int>(b[0]));
            sum += std::abs(static_cast<int>(a[1]) - static_cast<int>(b[1]));
            sum += std::abs(static_cast<int>(a[2]) - static_cast<int>(b[2]));
        }
        return sum / static_cast<double>(kCanvasH * 3);
    };
    for (int32_t x = 0; x < kCanvasW - 1; ++x) {
        colDiffs.push_back(colMeanDiff(x, x + 1));
    }
    std::nth_element(colDiffs.begin(), colDiffs.begin() + colDiffs.size() / 2, colDiffs.end());
    const double medianColDiff = colDiffs[colDiffs.size() / 2];
    const double wrapDiff = colMeanDiff(0, kCanvasW - 1);
    MESSAGE("Wrap column diff=" << wrapDiff << "/255 vs median adjacent col diff=" << medianColDiff << "/255");
    CHECK(wrapDiff <= 1.5 * medianColDiff);

    // (c) compareToWorld PSNR >= 25 dB on covered pixels.
    const auto gtRes = spherecam::loadGroundTruth((cleanSession / "ground_truth.json").string());
    REQUIRE(gtRes.ok);
    const cv::Mat worldImg = cv::imread(
        gtRes.value.worldImagePath, cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION
    );
    REQUIRE(!worldImg.empty());
    const cv::Mat covMask = buildCoverageMask(cleanFix.seams, kCanvasW, kCanvasH);
    const auto cmpRes = spherecam::compareToWorld(tiledPano, worldImg, covMask);
    REQUIRE(cmpRes.ok);
    MESSAGE("Clean 2048 blend PSNR vs GT world: " << cmpRes.value.psnrDb << " dB (evalPx="
            << cmpRes.value.evaluatedPixels << ")");
    CHECK(cmpRes.value.psnrDb >= 25.0);

    // Preview PNG generation from assembled tiles.
    const std::string prevPath = (workTiled / "blend_preview.png").string();
    REQUIRE(spherecam::assembleBlendPreview(workTiled.string(), prevPath, 1024).ok);
    const cv::Mat prevImg = cv::imread(prevPath, cv::IMREAD_COLOR);
    REQUIRE(!prevImg.empty());
    CHECK(prevImg.cols == 1024);
    CHECK(prevImg.rows == 512);

    // (f) Resume after simulated cancellation after tile 2 (no partial .tmp files).
    REQUIRE(ledgerTiled.value.invalidateFrom(spherecam::StageId::BLEND).ok);
    spherecam::removeDirectoryRecursive(spherecam::tilesDirPath(workTiled.string()));

    bool cancelRequested = false;
    spherecam::ProgressReporter repCancel(
        spherecam::defaultStageWeights(false),
        [&](int32_t stageId, int32_t stageTenths, int32_t) {
            if (!cancelRequested &&
                stageId == static_cast<int32_t>(spherecam::StageId::BLEND) &&
                stageTenths >= 250) {
                cancelRequested = true;
                spherecam::requestCancel();
            }
        }
    );
    const auto cancelledRes = spherecam::composeTiles(
        cleanFix.session, cleanFix.frames, cleanFix.cameras, cleanFix.seams,
        workTiled.string(), cleanFix.plan, repCancel, ledgerTiled.value, optsTiled
    );
    spherecam::resetCancel();
    CHECK(!cancelledRes.ok);
    CHECK(cancelledRes.errorCode == spherecam::StitchErrorCode::CANCELLED);

    int32_t doneBeforeResume = 0;
    int32_t tempCount = 0;
    for (const auto& entry : std::filesystem::directory_iterator(spherecam::tilesDirPath(workTiled.string()))) {
        const std::string name = entry.path().filename().string();
        if (name.find(".tmp.") != std::string::npos) ++tempCount;
        if (entry.path().extension() == ".rgb") ++doneBeforeResume;
    }
    CHECK(tempCount == 0);
    CHECK(doneBeforeResume >= 1);
    CHECK(doneBeforeResume < 8);

    const std::string preservedTile = spherecam::tileFilePath(workTiled.string(), tiledRes.value.grid.tiles[0]);
    const auto mtimeBefore = std::filesystem::last_write_time(preservedTile);

    const auto resumedRes = spherecam::composeTiles(
        cleanFix.session, cleanFix.frames, cleanFix.cameras, cleanFix.seams,
        workTiled.string(), cleanFix.plan, repTiled, ledgerTiled.value, optsTiled
    );
    REQUIRE(resumedRes.ok);
    CHECK(resumedRes.value.tilesResumed == doneBeforeResume);
    CHECK(resumedRes.value.tilesComputed == 8 - doneBeforeResume);
    CHECK(std::filesystem::last_write_time(preservedTile) == mtimeBefore);

    // Changing BLEND key (degradeLevel=2 -> 3 bands) wipes work/tiles/ cleanly.
    const auto plan3Bands = spherecam::planMemory(
        kCanvasW, static_cast<int32_t>(cleanFix.frames.size()),
        cleanFix.session.camera.imageWidth, cleanFix.session.camera.imageHeight,
        500, 2, false, 2
    );
    REQUIRE(plan3Bands.ok);
    auto ledger3Bands = spherecam::CheckpointLedger::loadOrRecover(
        workTiled.string(),
        makeCheckpointInputs(cleanFix.session, cleanFix.frames, plan3Bands.value)
    );
    REQUIRE(ledger3Bands.ok);
    const auto wipedRes = spherecam::composeTiles(
        cleanFix.session, cleanFix.frames, cleanFix.cameras, cleanFix.seams,
        workTiled.string(), plan3Bands.value, repTiled, ledger3Bands.value, optsTiled
    );
    REQUIRE(wipedRes.ok);
    CHECK(wipedRes.value.tilesResumed == 0);
    CHECK(wipedRes.value.tilesComputed == 8);

    // (g) Corrupt frame JPEG during blend fails with IO_ERROR and leaves earlier tiles intact.
    {
        REQUIRE(ledgerTiled.value.invalidateFrom(spherecam::StageId::BLEND).ok);
        spherecam::removeDirectoryRecursive(spherecam::tilesDirPath(workTiled.string()));

        // Pick a frame that does NOT intersect tile 0 so tile 0 completes before failing on that frame.
        std::vector<spherecam::FrameInfo> badFrames = cleanFix.frames;
        const std::string badJpg = (workTiled / "corrupt_frame.jpg").string();
        REQUIRE(spherecam::writeFileAtomic(badJpg, "corrupt_not_jpeg").ok);
        int32_t corruptIdx = -1;
        const cv::Rect tile0Work = tiledRes.value.grid.tiles[0].work;
        for (std::size_t i = 0; i < badFrames.size(); ++i) {
            const auto& roi = cleanFix.seams.metadata.frames[i].roi;
            const double scaleUp = static_cast<double>(kCanvasW) /
                static_cast<double>(cleanFix.seams.metadata.seamCanvasW);
            const cv::Rect approx(
                static_cast<int32_t>(roi.x0 * scaleUp) - 64,
                static_cast<int32_t>(roi.y0 * scaleUp) - 64,
                static_cast<int32_t>(roi.width * scaleUp) + 128,
                static_cast<int32_t>(roi.height * scaleUp) + 128
            );
            if ((approx & tile0Work).empty() &&
                ((cv::Rect(approx.x - kCanvasW, approx.y, approx.width, approx.height) & tile0Work).empty()) &&
                ((cv::Rect(approx.x + kCanvasW, approx.y, approx.width, approx.height) & tile0Work).empty())) {
                corruptIdx = static_cast<int32_t>(i);
                break;
            }
        }
        REQUIRE(corruptIdx >= 0);
        badFrames[static_cast<std::size_t>(corruptIdx)].path = badJpg;

        const auto failRes = spherecam::composeTiles(
            cleanFix.session, badFrames, cleanFix.cameras, cleanFix.seams,
            workTiled.string(), cleanFix.plan, repTiled, ledgerTiled.value, optsTiled
        );
        CHECK(!failRes.ok);
        CHECK(failRes.errorCode == spherecam::StitchErrorCode::IO_ERROR);
        CHECK(std::filesystem::exists(
            spherecam::tileFilePath(workTiled.string(), tiledRes.value.grid.tiles[0])));
    }

    // (d) Exposure scenario: mean color step across former seam lines <= 4/255.
    {
        const std::filesystem::path expSession = std::filesystem::path(synthRoot) / "exposure";
        const auto workExp = std::filesystem::temp_directory_path() / "spherecam_test_compose_exposure";
        const PipelineFixture expFix = runThroughSeams(expSession, workExp, kCanvasW, 0);

        auto ledgerExp = spherecam::CheckpointLedger::loadOrRecover(
            workExp.string(),
            makeCheckpointInputs(expFix.session, expFix.frames, expFix.plan)
        );
        REQUIRE(ledgerExp.ok);
        spherecam::ProgressReporter repExp(spherecam::defaultStageWeights(false), nullptr);
        spherecam::ComposeOptions optsExp;
        optsExp.overrideCoreW = 512;
        optsExp.overrideCoreH = 512;
        const auto expBlend = spherecam::composeTiles(
            expFix.session, expFix.frames, expFix.cameras, expFix.seams,
            workExp.string(), expFix.plan, repExp, ledgerExp.value, optsExp
        );
        REQUIRE(expBlend.ok);

        const cv::Mat expPano = assembleTilesToBgr(workExp.string(), expBlend.value.grid);
        cv::Mat seamOwner(expFix.seams.metadata.seamCanvasH, expFix.seams.metadata.seamCanvasW,
                          CV_32SC1, cv::Scalar(-1));
        for (std::size_t i = 0; i < expFix.seams.seamMasks.size(); ++i) {
            const auto& fp = expFix.seams.metadata.frames[i].roi;
            const cv::Mat& sm = expFix.seams.seamMasks[i];
            for (const auto& sl : spherecam::splitRoiSlices(fp, expFix.seams.metadata.seamCanvasW)) {
                for (int32_t ly = 0; ly < fp.height; ++ly) {
                    const uint8_t* sPtr = sm.ptr<uint8_t>(ly) + sl.srcX0;
                    int32_t* oPtr = seamOwner.ptr<int32_t>(fp.y0 + ly) + sl.dstX0;
                    for (int32_t dx = 0; dx < sl.width; ++dx) {
                        if (sPtr[dx] != 0) oPtr[dx] = static_cast<int32_t>(i);
                    }
                }
            }
        }
        cv::Mat ownerFull;
        cv::resize(seamOwner, ownerFull, cv::Size(kCanvasW, kCanvasH), 0.0, 0.0, cv::INTER_NEAREST);

        double sumStep = 0.0;
        int64_t stepCount = 0;
        for (int32_t y = 0; y < kCanvasH; ++y) {
            for (int32_t x = 0; x < kCanvasW; ++x) {
                const int32_t o = ownerFull.at<int32_t>(y, x);
                if (o < 0) continue;
                const int32_t xR = (x + 1 < kCanvasW) ? (x + 1) : 0;
                const int32_t oR = ownerFull.at<int32_t>(y, xR);
                if (oR >= 0 && oR != o) {
                    const cv::Vec3b p0 = expPano.at<cv::Vec3b>(y, x);
                    const cv::Vec3b p1 = expPano.at<cv::Vec3b>(y, xR);
                    for (int c = 0; c < 3; ++c) {
                        sumStep += std::abs(static_cast<int>(p0[c]) - static_cast<int>(p1[c]));
                    }
                    stepCount += 3;
                }
                if (y + 1 < kCanvasH) {
                    const int32_t oD = ownerFull.at<int32_t>(y + 1, x);
                    if (oD >= 0 && oD != o) {
                        const cv::Vec3b p0 = expPano.at<cv::Vec3b>(y, x);
                        const cv::Vec3b p1 = expPano.at<cv::Vec3b>(y + 1, x);
                        for (int c = 0; c < 3; ++c) {
                            sumStep += std::abs(static_cast<int>(p0[c]) - static_cast<int>(p1[c]));
                        }
                        stepCount += 3;
                    }
                }
            }
        }
        REQUIRE(stepCount > 0);
        const double meanStepU8 = sumStep / static_cast<double>(stepCount);
        MESSAGE("Exposure blended pano mean abs color step across seam lines: " << meanStepU8 << "/255");
        CHECK(meanStepU8 <= 4.0);

        spherecam::removeDirectoryRecursive(workExp.string());
    }

    spherecam::removeDirectoryRecursive(workTiled.string());
    spherecam::removeDirectoryRecursive(workSingle.string());
}
