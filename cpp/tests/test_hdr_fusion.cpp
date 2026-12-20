#include <doctest/doctest.h>

#include <nlohmann/json.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <string>
#include <vector>

#include "spherecam/camera_io.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/hdr_fusion.hpp"
#include "spherecam/jpeg_writer.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/pipeline.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/report.hpp"
#include "spherecam/request.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace {

constexpr int32_t kHdrTestJpegQuality = 96;

cv::Mat renderSyntheticHdrBracketFromLinear(const cv::Mat& linear32fBgr, float gain) {
    cv::Mat scaled = linear32fBgr * gain;
    cv::min(scaled, 255.0, scaled);
    cv::max(scaled, 0.0, scaled);
    cv::Mat out8u;
    scaled.convertTo(out8u, CV_8UC3);
    return out8u;
}

cv::Mat buildHighDynamicTexturedScene(int32_t width, int32_t height, bool withBrightSun) {
    cv::Mat scene(height, width, CV_32FC3);
    const float sunCx = static_cast<float>(width) * 0.55f;
    const float sunCy = static_cast<float>(height) * 0.40f;
    const float sunRadius = static_cast<float>(std::min(width, height)) * 0.24f;

    for (int32_t y = 0; y < height; ++y) {
        auto* row = scene.ptr<cv::Vec3f>(y);
        for (int32_t x = 0; x < width; ++x) {
            const float fx = static_cast<float>(x) * 0.045f;
            const float fy = static_cast<float>(y) * 0.045f;
            const float checker = 0.5f + 0.5f * std::sin(fx) * std::cos(fy);
            const float baseR = 36.0f + 110.0f * checker + 35.0f * std::sin(fx * 0.27f);
            const float baseG = 42.0f + 95.0f * checker + 28.0f * std::cos(fy * 0.31f);
            const float baseB = 48.0f + 85.0f * (1.0f - checker);

            float r = baseR;
            float g = baseG;
            float b = baseB;

            if (withBrightSun) {
                const float dx = static_cast<float>(x) - sunCx;
                const float dy = static_cast<float>(y) - sunCy;
                const float dist = std::sqrt(dx * dx + dy * dy);
                if (dist <= sunRadius) {
                    const float theta = std::atan2(dy, dx);
                    const float rays = 1.0f + 0.22f * std::cos(10.0f * theta);
                    const float ring = 1.0f - 0.28f * (dist / sunRadius);
                    // 6 EV above dark ~11 baseline -> ~500..820 in [0, 255] units.
                    const float sunVal = 700.0f * std::max(0.68f, ring * rays);
                    r = sunVal * 1.02f;
                    g = sunVal * 0.96f;
                    b = sunVal * 0.88f;
                } else if (y > (height * 2) / 3) {
                    // Shadow band that -2 EV crushes while +2 EV lifts.
                    r *= 0.22f;
                    g *= 0.22f;
                    b *= 0.22f;
                }
            }

            row[x] = cv::Vec3f(b, g, r);
        }
    }
    return scene;
}

double clippedFraction8U(const cv::Mat& bgr8) {
    int64_t clipped = 0;
    const int64_t total = static_cast<int64_t>(bgr8.rows) * static_cast<int64_t>(bgr8.cols);
    for (int32_t y = 0; y < bgr8.rows; ++y) {
        const auto* row = bgr8.ptr<cv::Vec3b>(y);
        for (int32_t x = 0; x < bgr8.cols; ++x) {
            const uint8_t m = std::max({row[x][0], row[x][1], row[x][2]});
            if (m >= 254) {
                ++clipped;
            }
        }
    }
    return total > 0 ? (static_cast<double>(clipped) / static_cast<double>(total)) : 0.0;
}

void writeMinimalHdrSession(
    const std::filesystem::path& sessDir,
    int32_t frameCount,
    int32_t mixedUnbracketedIndex
) {
    REQUIRE(spherecam::ensureDirectory((sessDir / "frames").string()).ok);
    const int32_t w = 320;
    const int32_t h = 240;
    const cv::Mat scene = buildHighDynamicTexturedScene(w, h, true);
    const cv::Mat m2 = renderSyntheticHdrBracketFromLinear(scene, 0.25f);
    const cv::Mat zero = renderSyntheticHdrBracketFromLinear(scene, 1.0f);
    const cv::Mat p2 = renderSyntheticHdrBracketFromLinear(scene, 4.0f);

    nlohmann::json framesArr = nlohmann::json::array();
    for (int32_t i = 0; i < frameCount; ++i) {
        char buf[32];
        std::snprintf(buf, sizeof(buf), "frames/f%03d.jpg", i);
        const std::string fRel(buf);
        REQUIRE(spherecam::encodeImageToJpeg(zero, true, (sessDir / fRel).string(), 95).ok);

        nlohmann::json expJson = nullptr;
        if (i != mixedUnbracketedIndex) {
            char bufM2[32], bufP2[32];
            std::snprintf(bufM2, sizeof(bufM2), "frames/f%03d_m2.jpg", i);
            std::snprintf(bufP2, sizeof(bufP2), "frames/f%03d_p2.jpg", i);
            const std::string m2Rel(bufM2);
            const std::string p2Rel(bufP2);
            REQUIRE(spherecam::encodeImageToJpeg(m2, true, (sessDir / m2Rel).string(), 95).ok);
            REQUIRE(spherecam::encodeImageToJpeg(p2, true, (sessDir / p2Rel).string(), 95).ok);
            expJson = nlohmann::json::array({m2Rel, p2Rel});
        }

        framesArr.push_back({
            {"id", i},
            {"nodeId", "r0c" + std::to_string(i)},
            {"ring", 0},
            {"index", i},
            {"plannedYawDeg", i * 30.0},
            {"plannedPitchDeg", 0.0},
            {"file", fRel},
            {"exposureFiles", expJson},
            {"quat", {{"w", 1.0}, {"x", 0.0}, {"y", 0.0}, {"z", 0.0}}},
            {"capturedAtElapsedNs", 100000000LL + i * 1000000000LL},
            {"exposureTimeNs", 8000000},
            {"iso", 100},
            {"focusDistanceDiopters", 0.0},
            {"neighbors", nlohmann::json::array()},
        });
    }

    const nlohmann::json sessionJson = {
        {"schemaVersion", 1},
        {"sessionId", "hdr_unit_test"},
        {"createdAtEpochMs", 1795000000000LL},
        {"appVersion", "1.0.0"},
        {"status", "CAPTURED"},
        {"camera", {
            {"cameraId", "0"},
            {"sensorOrientation", 90},
            {"imageWidth", w},
            {"imageHeight", h},
            {"fxPx", 300.0},
            {"fyPx", 300.0},
            {"cxPx", w * 0.5},
            {"cyPx", h * 0.5},
            {"intrinsicsSource", "LENS_INTRINSIC_CALIBRATION"},
        }},
        {"imu", {
            {"sensorType", "GAME_ROTATION_VECTOR"},
            {"worldFrame", "GAME"},
            {"gyroTrustworthy", true},
        }},
        {"capture", {
            {"awbLocked", true},
            {"hdr", true},
            {"jpegQuality", 95},
            {"keepRawFrames", true},
            {"overlapTarget", 0.3},
            {"gridVersion", 1},
        }},
        {"frames", framesArr},
    };
    REQUIRE(spherecam::writeFileAtomic((sessDir / "session.json").string(), sessionJson.dump(2)).ok);
}

}  // namespace

TEST_CASE("HDR fusion recovers bright-sun clipped highlights cleanly (<=1% vs >=8% 0 EV)") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_hdr_bright_sun";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const cv::Mat linear = buildHighDynamicTexturedScene(800, 600, true);
    const cv::Mat m2 = renderSyntheticHdrBracketFromLinear(linear, 0.25f);
    const cv::Mat zero = renderSyntheticHdrBracketFromLinear(linear, 1.0f);
    const cv::Mat p2 = renderSyntheticHdrBracketFromLinear(linear, 4.0f);

    const std::string pM2 = (dir / "f_m2.jpg").string();
    const std::string p0 = (dir / "f_0.jpg").string();
    const std::string pP2 = (dir / "f_p2.jpg").string();
    const std::string pOut = (dir / "fused.jpg").string();

    REQUIRE(spherecam::encodeImageToJpeg(m2, true, pM2, kHdrTestJpegQuality).ok);
    REQUIRE(spherecam::encodeImageToJpeg(zero, true, p0, kHdrTestJpegQuality).ok);
    REQUIRE(spherecam::encodeImageToJpeg(p2, true, pP2, kHdrTestJpegQuality).ok);

    REQUIRE(spherecam::fuseBracketedFrameTiled({pM2, p0, pP2}, 800, 600, pOut).ok);

    const cv::Mat decoded0 = cv::imread(p0, cv::IMREAD_COLOR);
    const cv::Mat decodedFused = cv::imread(pOut, cv::IMREAD_COLOR);
    REQUIRE(!decoded0.empty());
    REQUIRE(!decodedFused.empty());
    CHECK(decodedFused.cols == 800);
    CHECK(decodedFused.rows == 600);

    const double zeroClipped = clippedFraction8U(decoded0);
    const double fusedClipped = clippedFraction8U(decodedFused);
    CHECK(zeroClipped >= 0.08);
    CHECK(fusedClipped <= 0.01);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("computeBracketGlobalShifts recovers +-3 px translation shifts between brackets") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_hdr_mtb";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const int32_t w = 800;
    const int32_t h = 600;
    const cv::Mat linear = buildHighDynamicTexturedScene(w, h, false);
    const cv::Mat m2Base = renderSyntheticHdrBracketFromLinear(linear, 0.25f);
    const cv::Mat zero = renderSyntheticHdrBracketFromLinear(linear, 1.0f);
    const cv::Mat p2Base = renderSyntheticHdrBracketFromLinear(linear, 4.0f);

    // Shift _m2 by (+3, -2) in content (pixel at (x,y) in ref moves to (x+3, y-2) in _m2),
    // and shift _p2 by (-3, +2) in content. AlignMTB shift restoring ref must be (-3, +2) and (+3, -2).
    cv::Mat m2Shifted, p2Shifted;
    const cv::Mat warpM2 = (cv::Mat_<double>(2, 3) << 1.0, 0.0, 3.0, 0.0, 1.0, -2.0);
    const cv::Mat warpP2 = (cv::Mat_<double>(2, 3) << 1.0, 0.0, -3.0, 0.0, 1.0, 2.0);
    cv::warpAffine(m2Base, m2Shifted, warpM2, cv::Size(w, h), cv::INTER_NEAREST, cv::BORDER_REPLICATE);
    cv::warpAffine(p2Base, p2Shifted, warpP2, cv::Size(w, h), cv::INTER_NEAREST, cv::BORDER_REPLICATE);

    const std::string pM2 = (dir / "shift_m2.jpg").string();
    const std::string p0 = (dir / "shift_0.jpg").string();
    const std::string pP2 = (dir / "shift_p2.jpg").string();
    REQUIRE(spherecam::encodeImageToJpeg(m2Shifted, true, pM2, kHdrTestJpegQuality).ok);
    REQUIRE(spherecam::encodeImageToJpeg(zero, true, p0, kHdrTestJpegQuality).ok);
    REQUIRE(spherecam::encodeImageToJpeg(p2Shifted, true, pP2, kHdrTestJpegQuality).ok);

    const auto shifts = spherecam::computeBracketGlobalShifts({pM2, p0, pP2}, w, h);
    REQUIRE(shifts.ok);
    CHECK(shifts.value[0] == cv::Point(-3, 2));
    CHECK(shifts.value[1] == cv::Point(0, 0));
    CHECK(shifts.value[2] == cv::Point(3, -2));

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("Tiled HDR fusion matches whole-image Mertens within mean 1/255 and max 6/255") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_hdr_tiling_eq";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    // 2400x1400 exercises 3x2 = 6 tiles of 1024x1024 core with 192 px margins.
    const int32_t w = 2400;
    const int32_t h = 1400;
    const cv::Mat linear = buildHighDynamicTexturedScene(w, h, true);
    const cv::Mat m2 = renderSyntheticHdrBracketFromLinear(linear, 0.25f);
    const cv::Mat zero = renderSyntheticHdrBracketFromLinear(linear, 1.0f);
    const cv::Mat p2 = renderSyntheticHdrBracketFromLinear(linear, 4.0f);

    const std::string pM2 = (dir / "big_m2.jpg").string();
    const std::string p0 = (dir / "big_0.jpg").string();
    const std::string pP2 = (dir / "big_p2.jpg").string();
    const std::string pTiled = (dir / "tiled.jpg").string();
    const std::string pWhole = (dir / "whole.jpg").string();

    REQUIRE(spherecam::encodeImageToJpeg(m2, true, pM2, kHdrTestJpegQuality).ok);
    REQUIRE(spherecam::encodeImageToJpeg(zero, true, p0, kHdrTestJpegQuality).ok);
    REQUIRE(spherecam::encodeImageToJpeg(p2, true, pP2, kHdrTestJpegQuality).ok);

    REQUIRE(spherecam::fuseBracketedFrameTiled({pM2, p0, pP2}, w, h, pTiled).ok);

    // Reference whole-image Mertens over identical decoded JPEG brackets encoded with q95.
    const std::vector<cv::Mat> wholeInputs = {
        cv::imread(pM2, cv::IMREAD_COLOR),
        cv::imread(p0, cv::IMREAD_COLOR),
        cv::imread(pP2, cv::IMREAD_COLOR),
    };
    cv::Mat whole32f;
    cv::createMergeMertens(1.0f, 1.0f, 1.0f)->process(wholeInputs, whole32f);
    cv::min(whole32f, 1.0, whole32f);
    cv::max(whole32f, 0.0, whole32f);
    cv::Mat whole8u;
    whole32f.convertTo(whole8u, CV_8UC3, 255.0);
    REQUIRE(spherecam::encodeImageToJpeg(whole8u, true, pWhole, spherecam::kHdrFusedJpegQuality).ok);

    const cv::Mat tiledDecoded = cv::imread(pTiled, cv::IMREAD_COLOR);
    const cv::Mat wholeDecoded = cv::imread(pWhole, cv::IMREAD_COLOR);
    REQUIRE(tiledDecoded.size() == wholeDecoded.size());

    cv::Mat diff;
    cv::absdiff(tiledDecoded, wholeDecoded, diff);
    const cv::Scalar meanDiff = cv::mean(diff);
    double maxVal = 0.0;
    cv::minMaxLoc(diff.reshape(1), nullptr, &maxVal);

    const double overallMeanDiff = (meanDiff[0] + meanDiff[1] + meanDiff[2]) / 3.0;
    CHECK(overallMeanDiff <= 1.0);
    CHECK(maxVal <= 6.0);

    // Check RSS against bounded 300 MB memory plan when running on Linux (/proc/self/status).
    const auto plan = spherecam::planMemory(8192, 28, 4000, 3000, 300, 0, true, 4);
    REQUIRE(plan.ok);
    const double peakRssMb = spherecam::readPeakRssMb();
    if (peakRssMb > 0.0) {
        CHECK(peakRssMb <= 300.0);
    }

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("runHdrFusion resumes mid-stage after cancel and warns on mixed sessions") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_hdr_resume_mixed";
    spherecam::removeDirectoryRecursive(dir.string());
    const auto sessDir = dir / "sess";
    const auto workDir = dir / "work";
    // Frame 2 is unbracketed (mixed session), frames 0, 1, 3 are bracketed.
    writeMinimalHdrSession(sessDir, 4, 2);

    const auto sessionRes = spherecam::loadSession(sessDir.string(), true);
    REQUIRE(sessionRes.ok);
    const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, sessDir.string());
    REQUIRE(framesRes.ok);
    const auto planRes = spherecam::planMemory(2048, 4, 320, 240, 300, 0, true, 2);
    REQUIRE(planRes.ok);

    spherecam::CheckpointInputs ckIn;
    ckIn.sessionId = sessionRes.value.sessionId;
    ckIn.featureType = "SIFT";
    ckIn.canvasWidth = planRes.value.effectiveCanvasW;
    ckIn.jpegQuality = 95;
    ckIn.seamFinder = "GRAPH_CUT";
    ckIn.numBands = planRes.value.numBands;
    ckIn.hdrFusion = true;
    for (const auto& f : sessionRes.value.frames) {
        ckIn.frames.push_back({f.file, 320, 240, f.exposureFiles});
    }

    // 1. Cancel after first bracketed frame completes -> f000.jpg saved, stage still PENDING.
    {
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), ckIn);
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter rep(spherecam::defaultStageWeights(true), nullptr);
        const std::string f0Out = spherecam::fusedFramePath(workDir.string(), 0);
        const auto res1 = spherecam::runHdrFusion(
            framesRes.value,
            workDir.string(),
            rep,
            ledgerRes.value,
            [&f0Out]() { return std::filesystem::exists(f0Out); }
        );
        CHECK_FALSE(res1.ok);
        CHECK(res1.errorCode == spherecam::StitchErrorCode::CANCELLED);
        CHECK(std::filesystem::exists(f0Out));
        CHECK_FALSE(ledgerRes.value.isDone(spherecam::StageId::HDR_FUSE));
    }

    // 2. Resume -> skips frame 0 cleanly, fuses frames 1 and 3, falls back on frame 2 with warning.
    {
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), ckIn);
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter rep(spherecam::defaultStageWeights(true), nullptr);
        const auto res2 = spherecam::runHdrFusion(
            framesRes.value,
            workDir.string(),
            rep,
            ledgerRes.value
        );
        REQUIRE(res2.ok);
        CHECK(res2.value.skippedCachedCount == 1);
        CHECK(res2.value.fusedCount == 2);
        CHECK(res2.value.fallbackCount == 1);
        CHECK(ledgerRes.value.isDone(spherecam::StageId::HDR_FUSE));
        REQUIRE(res2.value.warnings.size() == 1);
        CHECK(res2.value.warnings[0] == spherecam::kMixedHdrSessionWarning);
        CHECK(res2.value.frames[0].path == spherecam::fusedFramePath(workDir.string(), 0));
        CHECK(res2.value.frames[2].path == framesRes.value[2].path);
    }

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("Full HDR vs non-HDR pipeline agrees on alignment within 0.1 deg (SPHERECAM_SYNTH_DIR)") {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    if (env == nullptr || *env == '\0') {
        MESSAGE("Skipping synthetic HDR e2e test (SPHERECAM_SYNTH_DIR not set)");
        return;
    }
    const auto brightSunSrc = std::filesystem::path(env) / "bright-sun";
    if (!std::filesystem::exists(brightSunSrc / "session.json")) {
        MESSAGE("Skipping bright-sun HDR e2e test (bright-sun folder not found)");
        return;
    }

    const auto baseWork = std::filesystem::temp_directory_path() / "spherecam_test_hdr_vs_nonhdr_e2e";
    spherecam::removeDirectoryRecursive(baseWork.string());
    REQUIRE(spherecam::ensureDirectory(baseWork.string()).ok);

    auto runVariant = [&](const std::string& name, bool hdrFlag) -> double {
        const auto sessDir = baseWork / (name + "_sess");
        const auto outDir = baseWork / (name + "_out");
        std::filesystem::copy(brightSunSrc, sessDir, std::filesystem::copy_options::recursive);

        spherecam::StitchRequest req;
        req.schemaVersion = 1;
        req.sessionDir = sessDir.string();
        req.outputJpegPath = (outDir / "pano.jpg").string();
        req.viewerProxyPath = (outDir / "pano_view.jpg").string();
        req.thumbPath = (outDir / "pano_thumb.jpg").string();
        req.reportPath = (outDir / "stitch_report.json").string();
        req.canvasWidth = 2048;
        req.canvasHeight = 1024;
        req.jpegQuality = 92;
        req.featureType = "SIFT";
        req.memoryBudgetMb = 600;
        req.maxThreads = 2;
        req.degradeLevel = 0;
        req.hdrFusion = hdrFlag;
        req.software = "SphereCam 1.0.0";
        req.exif.make = "SphereCam";
        req.exif.model = "TestRig";
        req.exif.dateTimeOriginal = "2026:11:22 10:15:30";

        spherecam::NoOpProgressListener listener;
        spherecam::CancelFlag cancel;
        REQUIRE(spherecam::runPipeline(req, listener, cancel) == spherecam::StitchErrorCode::OK);

        const auto gtRes = spherecam::loadGroundTruth((sessDir / "ground_truth.json").string());
        REQUIRE(gtRes.ok);
        const auto camRes = spherecam::loadCameras((sessDir / "work" / "cameras.json").string());
        REQUIRE(camRes.ok);

        std::vector<cv::Matx33d> estR, trueR;
        for (std::size_t i = 0; i < camRes.value.cameras.size(); ++i) {
            estR.push_back(camRes.value.cameras[i].R);
            trueR.push_back(gtRes.value.frames[i].trueRCv);
        }
        const auto errRes = spherecam::alignmentErrorDeg(estR, trueR);
        REQUIRE(errRes.ok);
        return errRes.value.meanDeg;
    };

    const double errNonHdr = runVariant("nonhdr", false);
    const double errHdr = runVariant("hdr", true);
    CHECK(std::abs(errHdr - errNonHdr) <= 0.1);

    spherecam::removeDirectoryRecursive(baseWork.string());
}
