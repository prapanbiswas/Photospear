#include <doctest/doctest.h>

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <string>
#include <vector>

#include "spherecam/camera_io.hpp"
#include "spherecam/canvas.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/gain.hpp"
#include "spherecam/image_io.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"
#include "spherecam/warp.hpp"

namespace {

std::string synthDirOrSkip() {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    return (env != nullptr && *env != '\0') ? std::string(env) : std::string{};
}

spherecam::WarpedFrame makeFlatWarpedFrame(
    int32_t x0,
    int32_t y0,
    int32_t w,
    int32_t h,
    const cv::Scalar& bgrValue
) {
    spherecam::WarpedFrame wf;
    wf.roi.x0 = x0;
    wf.roi.y0 = y0;
    wf.roi.width = w;
    wf.roi.height = h;
    wf.bgr8 = cv::Mat(h, w, CV_8UC3, bgrValue);
    wf.mask8 = cv::Mat(h, w, CV_8UC1, cv::Scalar(255));
    return wf;
}

uint8_t linearToGammaU8(double linearVal) {
    const double v = 255.0 * std::pow(std::clamp(linearVal / 255.0, 0.0, 1.0), 1.0 / spherecam::kGainGamma);
    return static_cast<uint8_t>(std::clamp(std::round(v), 0.0, 255.0));
}

}  // namespace

TEST_CASE("computeGainCompensation recovers two-frame 0.8 linear ratio within 1%") {
    constexpr int32_t kCanvasW = 1024;
    // Frame 0 linear = 150, Frame 1 linear = 120 => ratio I_1 / I_0 = 0.8 -> g_0 / g_1 = 0.8.
    const uint8_t v0 = linearToGammaU8(150.0);
    const uint8_t v1 = linearToGammaU8(120.0);

    std::vector<spherecam::WarpedFrame> frames = {
        makeFlatWarpedFrame(100, 100, 120, 80, cv::Scalar(v0, v0, v0)),
        makeFlatWarpedFrame(140, 100, 120, 80, cv::Scalar(v1, v1, v1)),
    };

    const auto res = spherecam::computeGainCompensation(frames, kCanvasW);
    REQUIRE(res.ok);
    REQUIRE(res.value.gains.size() == 2);
    CHECK(res.value.componentCount == 1);
    CHECK(res.value.isolatedFrameCount == 0);

    for (int c = 0; c < 3; ++c) {
        const double g0 = res.value.gains[0].linearBgr[static_cast<std::size_t>(c)];
        const double g1 = res.value.gains[1].linearBgr[static_cast<std::size_t>(c)];
        const double ratio = g0 / g1;
        CHECK(std::abs(ratio - 0.8) / 0.8 < 0.01);
        CHECK(g0 * g1 == doctest::Approx(1.0).epsilon(1e-4));
        CHECK(res.value.gains[0].gammaBgr[static_cast<std::size_t>(c)] ==
              doctest::Approx(std::pow(g0, 1.0 / spherecam::kGainGamma)).epsilon(1e-6));
    }
}

TEST_CASE("computeGainCompensation handles 3-frame chain, isolated frame, clamping, and components") {
    constexpr int32_t kCanvasW = 1024;

    // Component 0: 3-frame chain (0--1--2) with relative exposures 1.0, 0.85, 0.7225
    // Component 1: isolated frame 3 (gain must remain 1.0)
    // Component 2: extreme pair (4--5) triggering [0.5, 2.0] clamp
    const uint8_t c0 = linearToGammaU8(160.0);
    const uint8_t c1 = linearToGammaU8(136.0);
    const uint8_t c2 = linearToGammaU8(115.6);
    const uint8_t iso = linearToGammaU8(200.0);
    const uint8_t hi = linearToGammaU8(220.0);
    const uint8_t lo = linearToGammaU8(20.0);

    std::vector<spherecam::WarpedFrame> frames = {
        makeFlatWarpedFrame(20, 40, 80, 60, cv::Scalar(c0, c0, c0)),
        makeFlatWarpedFrame(50, 40, 80, 60, cv::Scalar(c1, c1, c1)),
        makeFlatWarpedFrame(80, 40, 80, 60, cv::Scalar(c2, c2, c2)),
        makeFlatWarpedFrame(300, 40, 80, 60, cv::Scalar(iso, iso, iso)),
        makeFlatWarpedFrame(500, 40, 80, 60, cv::Scalar(hi, hi, hi)),
        makeFlatWarpedFrame(520, 40, 80, 60, cv::Scalar(lo, lo, lo)),
    };

    const auto res = spherecam::computeGainCompensation(frames, kCanvasW);
    REQUIRE(res.ok);
    CHECK(res.value.componentCount == 3);
    CHECK(res.value.isolatedFrameCount == 1);
    CHECK(res.value.clampedChannelCount > 0);

    // 3-frame chain geometric mean == 1 and ratios preserved.
    const double g0 = res.value.gains[0].linearBgr[0];
    const double g1 = res.value.gains[1].linearBgr[0];
    const double g2 = res.value.gains[2].linearBgr[0];
    CHECK(std::cbrt(g0 * g1 * g2) == doctest::Approx(1.0).epsilon(1e-3));
    CHECK(std::abs((g0 / g1) - 0.85) / 0.85 < 0.02);
    CHECK(std::abs((g1 / g2) - 0.85) / 0.85 < 0.02);

    // Isolated frame keeps exact 1.0 gain.
    for (int c = 0; c < 3; ++c) {
        CHECK(res.value.gains[3].linearBgr[static_cast<std::size_t>(c)] == doctest::Approx(1.0));
        CHECK(res.value.gains[3].gammaBgr[static_cast<std::size_t>(c)] == doctest::Approx(1.0));
    }

    // Clamped component hits bounds [0.5, 2.0].
    CHECK(res.value.gains[4].linearBgr[0] == doctest::Approx(spherecam::kGainMin));
    CHECK(res.value.gains[5].linearBgr[0] == doctest::Approx(spherecam::kGainMax));
}

TEST_CASE("saveGains and loadGains binary round-trip") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_gains_bin";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    std::vector<spherecam::FrameGain> src = {
        {0, {0.82, 0.91, 1.04}, {std::pow(0.82, 1.0 / 2.2), std::pow(0.91, 1.0 / 2.2), std::pow(1.04, 1.0 / 2.2)}},
        {1, {1.21, 1.10, 0.96}, {std::pow(1.21, 1.0 / 2.2), std::pow(1.10, 1.0 / 2.2), std::pow(0.96, 1.0 / 2.2)}},
    };
    const std::string path = spherecam::gainsFilePath(dir.string());
    REQUIRE(spherecam::saveGains(path, src).ok);

    const auto loaded = spherecam::loadGains(path);
    REQUIRE(loaded.ok);
    REQUIRE(loaded.value.size() == 2);
    CHECK(loaded.value[0].frameId == 0);
    CHECK(loaded.value[1].frameId == 1);
    for (int i = 0; i < 2; ++i) {
        for (int c = 0; c < 3; ++c) {
            CHECK(loaded.value[static_cast<std::size_t>(i)].linearBgr[static_cast<std::size_t>(c)] ==
                  doctest::Approx(src[static_cast<std::size_t>(i)].linearBgr[static_cast<std::size_t>(c)]));
            CHECK(loaded.value[static_cast<std::size_t>(i)].gammaBgr[static_cast<std::size_t>(c)] ==
                  doctest::Approx(src[static_cast<std::size_t>(i)].gammaBgr[static_cast<std::size_t>(c)]));
        }
    }

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("computeGainCompensation on SPHERECAM_SYNTH_DIR exposure brings overlap ratios within 3%") {
    const std::string synthRoot = synthDirOrSkip();
    if (synthRoot.empty()) {
        MESSAGE("Skipping SPHERECAM_SYNTH_DIR exposure gain test (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    const std::filesystem::path sessionDir = std::filesystem::path(synthRoot) / "exposure";
    const auto sessionRes = spherecam::loadSession(sessionDir.string(), true);
    REQUIRE(sessionRes.ok);
    const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, sessionDir.string());
    REQUIRE(framesRes.ok);
    const auto gtRes = spherecam::loadGroundTruth((sessionDir / "ground_truth.json").string());
    REQUIRE(gtRes.ok);

    constexpr int32_t kSeamCanvasW = 2048;
    const double sSeam = spherecam::canvasScale(kSeamCanvasW);
    const double targetScale = std::clamp(sSeam / gtRes.value.trueFxPx, 0.05, 1.0);

    std::vector<spherecam::WarpedFrame> warped;
    warped.reserve(framesRes.value.size());
    for (std::size_t i = 0; i < framesRes.value.size(); ++i) {
        const auto& f = framesRes.value[i];
        const double fullMp = static_cast<double>(f.width * f.height) / 1e6;
        const auto loaded = spherecam::loadForWork(f.path, std::max(0.02, fullMp * targetScale * targetScale));
        REQUIRE(loaded.ok);

        const auto& gtf = gtRes.value.frames[i];
        cv::detail::CameraParams cam;
        cam.focal = gtRes.value.trueFxPx * loaded.value.scale;
        cam.aspect = gtRes.value.trueFyPx / gtRes.value.trueFxPx;
        cam.ppx = gtRes.value.trueCxPx * loaded.value.scale;
        cam.ppy = gtRes.value.trueCyPx * loaded.value.scale;
        cam.R = cv::Mat(gtf.trueRCv);
        cam.R.convertTo(cam.R, CV_32F);
        cam.t = cv::Mat::zeros(3, 1, CV_32F);

        const auto fp = spherecam::computeFootprint(cam, loaded.value.bgr8.size(), kSeamCanvasW);
        REQUIRE(fp.ok);
        const auto wf = spherecam::warpToRoi(loaded.value.bgr8, cam, kSeamCanvasW, fp.value);
        REQUIRE(wf.ok);
        warped.push_back(std::move(wf.value));
    }

    const auto gainRes = spherecam::computeGainCompensation(warped, kSeamCanvasW);
    REQUIRE(gainRes.ok);
    REQUIRE(!gainRes.value.edges.empty());

    double maxErrPct = 0.0;
    double meanErrPct = 0.0;
    int64_t count = 0;
    for (const auto& e : gainRes.value.edges) {
        const auto& gA = gainRes.value.gains[static_cast<std::size_t>(e.frameA)].linearBgr;
        const auto& gB = gainRes.value.gains[static_cast<std::size_t>(e.frameB)].linearBgr;
        for (int c = 0; c < 3; ++c) {
            const double corrA = gA[static_cast<std::size_t>(c)] * e.meanLinearA[static_cast<std::size_t>(c)];
            const double corrB = gB[static_cast<std::size_t>(c)] * e.meanLinearB[static_cast<std::size_t>(c)];
            const double ratio = corrA / std::max(1e-6, corrB);
            const double errPct = 100.0 * std::abs(ratio - 1.0);
            maxErrPct = std::max(maxErrPct, errPct);
            meanErrPct += errPct;
            ++count;
        }
    }
    meanErrPct /= static_cast<double>(count);
    MESSAGE("Synthetic exposure overlap corrected ratio error: mean=" << meanErrPct
            << "%, max=" << maxErrPct << "%");
    CHECK(meanErrPct < 3.0);
    CHECK(maxErrPct < 3.0);
}
