#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <string>
#include <vector>

#include "spherecam/canvas.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/kabsch.hpp"
#include "spherecam/session.hpp"
#include "spherecam/warp.hpp"

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kDegToRad = kPi / 180.0;
constexpr double kRadToDeg = 180.0 / kPi;

std::string synthDirOrSkip() {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    return (env != nullptr && *env != '\0') ? std::string(env) : std::string{};
}

cv::detail::CameraParams makeCamera(
    const cv::Matx33d& rCv,
    double focal,
    int32_t w,
    int32_t h
) {
    cv::detail::CameraParams cam;
    cam.focal = focal;
    cam.aspect = 1.0;
    cam.ppx = 0.5 * static_cast<double>(w);
    cam.ppy = 0.5 * static_cast<double>(h);
    cam.R = cv::Mat(3, 3, CV_32F);
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            cam.R.at<float>(r, c) = static_cast<float>(rCv(r, c));
        }
    }
    cam.t = cv::Mat::zeros(3, 1, CV_32F);
    return cam;
}

cv::Matx33d rotXDeg(double deg) {
    const double rad = deg * kDegToRad;
    const double c = std::cos(rad);
    const double s = std::sin(rad);
    return cv::Matx33d(1.0, 0.0, 0.0, 0.0, c, -s, 0.0, s, c);
}

}  // namespace

TEST_CASE("canvas dirToCanvas / canvasToDir roundtrip and contract directions") {
    constexpr int32_t kCanvasW = 2048;
    constexpr int32_t kCanvasH = 1024;

    const cv::Point2d center = spherecam::dirToCanvas(cv::Vec3d(0.0, 0.0, 1.0), kCanvasW);
    CHECK(center.x == doctest::Approx(1024.0).epsilon(1e-9));
    CHECK(center.y == doctest::Approx(512.0).epsilon(1e-9));

    const cv::Point2d east = spherecam::dirToCanvas(cv::Vec3d(1.0, 0.0, 0.0), kCanvasW);
    CHECK(east.x == doctest::Approx(1536.0).epsilon(1e-9));
    CHECK(east.y == doctest::Approx(512.0).epsilon(1e-9));

    const cv::Point2d zenith = spherecam::dirToCanvas(cv::Vec3d(0.0, -1.0, 0.0), kCanvasW);
    CHECK(zenith.y == doctest::Approx(0.0).epsilon(1e-9));

    const cv::Point2d nadir = spherecam::dirToCanvas(cv::Vec3d(0.0, 1.0, 0.0), kCanvasW);
    CHECK(nadir.y == doctest::Approx(static_cast<double>(kCanvasH)).epsilon(1e-9));

    const cv::Vec3d sampleDir = cv::normalize(cv::Vec3d(0.37, -0.52, 0.77));
    const cv::Point2d px = spherecam::dirToCanvas(sampleDir, kCanvasW);
    const cv::Vec3d back = spherecam::canvasToDir(px.x, px.y, kCanvasW);
    CHECK(cv::norm(sampleDir - back) < 1e-11);
}

TEST_CASE("computeFootprint center symmetry, 180-deg wrap, and zenith/nadir pole ROIs") {
    constexpr int32_t kCanvasW = 2048;
    constexpr int32_t kImgW = 600;
    constexpr int32_t kImgH = 800;
    constexpr double kFocal = 616.0;
    const cv::Size imgSize(kImgW, kImgH);

    // 1. Center frame: optical axis along +z_V (eye matrix).
    const auto camCenter = makeCamera(cv::Matx33d::eye(), kFocal, kImgW, kImgH);
    const auto fpCenterRes = spherecam::computeFootprint(camCenter, imgSize, kCanvasW);
    REQUIRE(fpCenterRes.ok);
    const auto& fpCenter = fpCenterRes.value;
    CHECK(!fpCenter.isPoleFrame);
    CHECK(!fpCenter.wrapsLeft);
    CHECK(!fpCenter.wrapsRight);

    const double pxPerDeg = static_cast<double>(kCanvasW) / 360.0;
    const double roiMidX = static_cast<double>(fpCenter.x0) + 0.5 * static_cast<double>(fpCenter.width - 1);
    const double roiMidY = static_cast<double>(fpCenter.y0) + 0.5 * static_cast<double>(fpCenter.height - 1);
    CHECK(std::abs(roiMidX - 0.5 * static_cast<double>(kCanvasW)) / pxPerDeg < 0.3);
    CHECK(std::abs(roiMidY - 0.5 * static_cast<double>(spherecam::canvasHeight(kCanvasW))) / pxPerDeg < 0.3);

    // Analytic corner extents match ROI width/height minus 2*pad within +/- 0.3 deg.
    const double hfovDeg = 2.0 * std::atan((static_cast<double>(kImgW - 1) * 0.5) / kFocal) * kRadToDeg;
    const double cornerY =
        std::atan2((static_cast<double>(kImgH - 1) * 0.5) / kFocal, 1.0) * kRadToDeg;
    const double vfovExtentDeg = 2.0 * cornerY;
    const double measuredWdeg =
        static_cast<double>(fpCenter.width - 1 - 2 * spherecam::kFootprintPadPx) / pxPerDeg;
    const double measuredHdeg =
        static_cast<double>(fpCenter.height - 1 - 2 * spherecam::kFootprintPadPx) / pxPerDeg;
    CHECK(std::abs(measuredWdeg - hfovDeg) < 0.3);
    CHECK(std::abs(measuredHdeg - vfovExtentDeg) < 0.3);

    // 2. Azimuth 180 deg (exact and slightly either side of 180 deg): x0 < 0 or x0 + w > Wc.
    for (double yawDeg : {180.0, 179.5, -179.5}) {
        const auto camBack = makeCamera(spherecam::rotationAboutCvYDeg(yawDeg), kFocal, kImgW, kImgH);
        const auto fpBack = spherecam::computeFootprint(camBack, imgSize, kCanvasW);
        REQUIRE(fpBack.ok);
        CHECK(!fpBack.value.isPoleFrame);
        CHECK((fpBack.value.x0 < 0 || fpBack.value.x0 + fpBack.value.width > kCanvasW));
    }

    // 3. Zenith frame (-90 deg pitch around X rotates forward +z_V to zenith -y_V): w == Wc, y0 == 0.
    const auto camZenith = makeCamera(rotXDeg(90.0), kFocal, kImgW, kImgH);
    const auto fpZenith = spherecam::computeFootprint(camZenith, imgSize, kCanvasW);
    REQUIRE(fpZenith.ok);
    CHECK(fpZenith.value.isPoleFrame);
    CHECK(fpZenith.value.width == kCanvasW);
    CHECK(fpZenith.value.y0 == 0);

    // 4. Nadir frame (+90 deg pitch around X rotates forward +z_V to nadir +y_V): w == Wc, ends at Hc.
    const auto camNadir = makeCamera(rotXDeg(-90.0), kFocal, kImgW, kImgH);
    const auto fpNadir = spherecam::computeFootprint(camNadir, imgSize, kCanvasW);
    REQUIRE(fpNadir.ok);
    CHECK(fpNadir.value.isPoleFrame);
    CHECK(fpNadir.value.width == kCanvasW);
    CHECK(fpNadir.value.y0 + fpNadir.value.height == spherecam::canvasHeight(kCanvasW));
}

TEST_CASE("warpToRoi yaw shift by Wc pixels produces identical pixels and matches warpMaskOnly") {
    constexpr int32_t kCanvasW = 1024;
    constexpr int32_t kW = 320;
    constexpr int32_t kH = 240;

    cv::Mat src(kH, kW, CV_8UC3);
    for (int y = 0; y < kH; ++y) {
        for (int x = 0; x < kW; ++x) {
            src.at<cv::Vec3b>(y, x) = cv::Vec3b(
                static_cast<uint8_t>((x * 3 + y) % 255),
                static_cast<uint8_t>((y * 5 + 40) % 255),
                static_cast<uint8_t>(((x ^ y) * 7) % 255)
            );
        }
    }

    const cv::Matx33d rBase = spherecam::rotationAboutCvYDeg(175.0) * rotXDeg(10.0);
    const cv::Matx33d rShift360 = spherecam::rotationAboutCvYDeg(360.0) * rBase;
    const auto camBase = makeCamera(rBase, 260.0, kW, kH);
    const auto camShift = makeCamera(rShift360, 260.0, kW, kH);

    const auto fpBase = spherecam::computeFootprint(camBase, src.size(), kCanvasW);
    REQUIRE(fpBase.ok);
    spherecam::FrameFootprint fpShiftedRoi = fpBase.value;
    fpShiftedRoi.x0 += kCanvasW;

    const auto wBase = spherecam::warpToRoi(src, camBase, kCanvasW, fpBase.value);
    const auto wYaw360 = spherecam::warpToRoi(src, camShift, kCanvasW, fpShiftedRoi);
    const auto mOnly = spherecam::warpMaskOnly(src.size(), camBase, kCanvasW, fpBase.value);
    REQUIRE(wBase.ok);
    REQUIRE(wYaw360.ok);
    REQUIRE(mOnly.ok);

    CHECK(cv::countNonZero(wBase.value.mask8 != mOnly.value) == 0);
    CHECK(cv::countNonZero(wBase.value.mask8 != wYaw360.value.mask8) == 0);

    cv::Mat diff;
    cv::absdiff(wBase.value.bgr8, wYaw360.value.bgr8, diff);
    CHECK(cv::mean(diff)[0] == doctest::Approx(0.0).epsilon(1e-9));
    CHECK(cv::mean(diff)[1] == doctest::Approx(0.0).epsilon(1e-9));
    CHECK(cv::mean(diff)[2] == doctest::Approx(0.0).epsilon(1e-9));
}

TEST_CASE("warpToRoi matches SPHERECAM_SYNTH_DIR clean ground-truth world with MAD < 6/255") {
    const std::string synthRoot = synthDirOrSkip();
    if (synthRoot.empty()) {
        MESSAGE("Skipping SPHERECAM_SYNTH_DIR warp accuracy test (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    const std::filesystem::path sessionDir = std::filesystem::path(synthRoot) / "clean";
    const auto sessionRes = spherecam::loadSession(sessionDir.string(), true);
    REQUIRE(sessionRes.ok);
    const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, sessionDir.string());
    REQUIRE(framesRes.ok);
    const auto gtRes = spherecam::loadGroundTruth((sessionDir / "ground_truth.json").string());
    REQUIRE(gtRes.ok);

    const cv::Mat world = cv::imread(
        gtRes.value.worldImagePath,
        cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION
    );
    REQUIRE(!world.empty());

    constexpr int32_t kSeamCanvasW = 2048;
    constexpr int32_t kSeamCanvasH = 1024;
    cv::Mat worldResized;
    cv::resize(world, worldResized, cv::Size(kSeamCanvasW, kSeamCanvasH), 0.0, 0.0, cv::INTER_AREA);

    // Evaluate an equatorial frame at full/seam resolution against ground truth world.
    const std::size_t frameIdx = 0;
    const cv::Mat frameBgr = cv::imread(
        framesRes.value[frameIdx].path,
        cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION
    );
    REQUIRE(!frameBgr.empty());

    const auto& gtf = gtRes.value.frames[frameIdx];
    cv::detail::CameraParams cam = makeCamera(
        gtf.trueRCv, gtRes.value.trueFxPx, frameBgr.cols, frameBgr.rows
    );
    cam.aspect = gtRes.value.trueFyPx / gtRes.value.trueFxPx;
    cam.ppx = gtRes.value.trueCxPx;
    cam.ppy = gtRes.value.trueCyPx;

    const auto fpRes = spherecam::computeFootprint(cam, frameBgr.size(), kSeamCanvasW);
    REQUIRE(fpRes.ok);
    const auto warpRes = spherecam::warpToRoi(frameBgr, cam, kSeamCanvasW, fpRes.value);
    REQUIRE(warpRes.ok);

    double sumAbs = 0.0;
    int64_t count = 0;
    for (const auto& sl : spherecam::splitRoiSlices(fpRes.value, kSeamCanvasW)) {
        for (int32_t ly = 0; ly < fpRes.value.height; ++ly) {
            const int32_t cy = fpRes.value.y0 + ly;
            const uint8_t* mPtr = warpRes.value.mask8.ptr<uint8_t>(ly) + sl.srcX0;
            const cv::Vec3b* wPtr = warpRes.value.bgr8.ptr<cv::Vec3b>(ly) + sl.srcX0;
            const cv::Vec3b* gtPtr = worldResized.ptr<cv::Vec3b>(cy) + sl.dstX0;
            for (int32_t dx = 0; dx < sl.width; ++dx) {
                if (mPtr[dx] != 0) {
                    for (int c = 0; c < 3; ++c) {
                        sumAbs += std::abs(static_cast<double>(wPtr[dx][c]) - static_cast<double>(gtPtr[dx][c]));
                    }
                    count += 3;
                }
            }
        }
    }
    REQUIRE(count > 1000);
    const double madU8 = sumAbs / static_cast<double>(count);
    MESSAGE("Synthetic clean frame warp vs GT world MAD: " << madU8 << " / 255");
    CHECK(madU8 < 6.0);
}
