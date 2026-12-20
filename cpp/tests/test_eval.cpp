#include <doctest/doctest.h>

#include <cmath>
#include <filesystem>
#include <fstream>
#include <vector>

#include <nlohmann/json.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "spherecam/eval.hpp"
#include "spherecam/util.hpp"

namespace {

constexpr double kPi = 3.14159265358979323846;

cv::Matx33d rotY(double deg) {
    const double r = deg * (kPi / 180.0);
    const double c = std::cos(r);
    const double s = std::sin(r);
    return cv::Matx33d(
        c, 0.0, s,
        0.0, 1.0, 0.0,
        -s, 0.0, c
    );
}

cv::Matx33d rotX(double deg) {
    const double r = deg * (kPi / 180.0);
    const double c = std::cos(r);
    const double s = std::sin(r);
    return cv::Matx33d(
        1.0, 0.0, 0.0,
        0.0, c, -s,
        0.0, s, c
    );
}

}  // namespace

TEST_CASE("alignmentErrorDeg gives 0 under pure global rotation and measures per-frame offset") {
    std::vector<cv::Matx33d> trueR;
    for (int i = 0; i < 8; ++i) {
        trueR.push_back(rotY(i * 45.0) * rotX((i % 2 == 0) ? 15.0 : -15.0));
    }

    // Pure global rotation G = rotY(37) * rotX(-12) must yield zero residual error.
    const cv::Matx33d g = rotY(37.0) * rotX(-12.0);
    std::vector<cv::Matx33d> rotated;
    rotated.reserve(trueR.size());
    for (const auto& r : trueR) {
        rotated.push_back(g * r);
    }

    const auto zeroRes = spherecam::alignmentErrorDeg(rotated, trueR);
    REQUIRE(zeroRes.ok);
    CHECK(zeroRes.value.meanDeg == doctest::Approx(0.0).epsilon(1e-6));
    CHECK(zeroRes.value.maxDeg == doctest::Approx(0.0).epsilon(1e-6));

    // Symmetric +2.0 deg / -2.0 deg perturbation keeps G fixed and yields exact max 2.0 deg.
    auto symPerturbed = rotated;
    symPerturbed[0] = symPerturbed[0] * rotX(2.0);
    symPerturbed[4] = symPerturbed[4] * rotX(-2.0);
    const auto symRes = spherecam::alignmentErrorDeg(symPerturbed, trueR);
    REQUIRE(symRes.ok);
    CHECK(symRes.value.maxDeg == doctest::Approx(2.0).epsilon(0.05));
    CHECK(symRes.value.perFrameDeg[0] == doctest::Approx(2.0).epsilon(0.05));

    // Single frame off by 2.0 deg out of many frames yields max near 2.0 deg (<= 2.0).
    std::vector<cv::Matx33d> largeTrue;
    for (int i = 0; i < 28; ++i) {
        largeTrue.push_back(rotY(i * (360.0 / 28.0)));
    }
    auto oneOff = largeTrue;
    oneOff[0] = oneOff[0] * rotX(2.0);
    const auto oneOffRes = spherecam::alignmentErrorDeg(oneOff, largeTrue);
    REQUIRE(oneOffRes.ok);
    CHECK(oneOffRes.value.maxDeg > 1.85);
    CHECK(oneOffRes.value.maxDeg <= 2.01);
}

TEST_CASE("reprojectionErrorPx reports 0 for exact projection and 1px for known pixel shift") {
    const cv::Matx33d k(
        600.0, 0.0, 400.0,
        0.0, 600.0, 300.0,
        0.0, 0.0, 1.0
    );
    const cv::Matx33d rA = cv::Matx33d::eye();
    const cv::Matx33d rB = rotY(20.0);

    const std::vector<cv::Point2d> ptsA = {
        {400.0, 300.0},
        {320.0, 220.0},
        {480.0, 360.0},
    };
    const cv::Matx33d h = k * rB.t() * rA * k.inv();
    std::vector<cv::Point2d> ptsB;
    for (const auto& p : ptsA) {
        const cv::Vec3d q = h * cv::Vec3d(p.x, p.y, 1.0);
        ptsB.emplace_back(q[0] / q[2], q[1] / q[2]);
    }

    const auto exactRes = spherecam::reprojectionErrorPx(rA, k, rB, k, ptsA, ptsB);
    REQUIRE(exactRes.ok);
    CHECK(exactRes.value == doctest::Approx(0.0).epsilon(1e-6));

    for (auto& p : ptsB) {
        p.x += 1.5;
    }
    const auto shiftRes = spherecam::reprojectionErrorPx(rA, k, rB, k, ptsA, ptsB);
    REQUIRE(shiftRes.ok);
    CHECK(shiftRes.value == doctest::Approx(1.5).epsilon(1e-5));
}

TEST_CASE("seamEnergy distinguishes smooth continuity from sharp seam step") {
    cv::Mat smooth(64, 64, CV_8UC3, cv::Scalar(120, 120, 120));
    cv::Mat stepped = smooth.clone();
    stepped.colRange(32, 64).setTo(cv::Scalar(220, 220, 220));

    cv::Mat seamMask(64, 64, CV_8UC1, cv::Scalar(0));
    seamMask.col(31).setTo(255);
    seamMask.col(32).setTo(255);

    const auto smoothEnergy = spherecam::seamEnergy(smooth, seamMask);
    const auto stepEnergy = spherecam::seamEnergy(stepped, seamMask);
    REQUIRE(smoothEnergy.ok);
    REQUIRE(stepEnergy.ok);
    CHECK(smoothEnergy.value == doctest::Approx(0.0).epsilon(1e-5));
    CHECK(stepEnergy.value > 80.0);
}

TEST_CASE("compareToWorld computes exact MSE and PSNR over coverageMask and loads ground truth") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_eval_gt";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    cv::Mat world(128, 256, CV_8UC3, cv::Scalar(40, 110, 190));
    const std::string worldPath = (dir / "world.png").string();
    REQUIRE(cv::imwrite(worldPath, world));

    // Write valid minimal ground_truth.json.
    nlohmann::json frames = nlohmann::json::array();
    for (int i = 0; i < 3; ++i) {
        frames.push_back({
            {"id", i},
            {"plannedNodeId", "r0c" + std::to_string(i)},
            {"plannedYawDeg", i * 30.0},
            {"plannedPitchDeg", 0.0},
            {"worldHeadingDeg", i * 30.0},
            {"exposureGain", 1.0},
            {"trueQuat", {{"w", 1.0}, {"x", 0.0}, {"y", 0.0}, {"z", 0.0}}},
            {"trueRCv", {{1.0, 0.0, 0.0}, {0.0, 1.0, 0.0}, {0.0, 0.0, 1.0}}},
        });
    }
    const nlohmann::json gtJson = {
        {"schemaVersion", 1},
        {"sessionId", "gt_eval"},
        {"scenario", "clean"},
        {"worldImagePath", "world.png"},
        {"worldWidth", 256},
        {"worldHeight", 128},
        {"sensorOrientation", 90},
        {"trueFxPx", 616.0},
        {"trueFyPx", 616.0},
        {"trueCxPx", 400.0},
        {"trueCyPx", 300.0},
        {"frames", frames},
    };
    const std::string gtPath = (dir / "ground_truth.json").string();
    REQUIRE(spherecam::writeFileAtomic(gtPath, gtJson.dump(2)).ok);

    const auto loadedGt = spherecam::loadGroundTruth(gtPath);
    REQUIRE(loadedGt.ok);
    CHECK(loadedGt.value.frames.size() == 3);
    CHECK(loadedGt.value.worldWidth == 256);

    // Pano with +5 intensity error inside mask and wild noise outside mask.
    cv::Mat pano(64, 128, CV_8UC3, cv::Scalar(0, 0, 0));
    pano.rowRange(16, 48).setTo(cv::Scalar(45, 115, 195));  // error = +5 per channel => MSE = 25.
    cv::Mat mask(64, 128, CV_8UC1, cv::Scalar(0));
    mask.rowRange(16, 48).setTo(255);

    const std::string panoPath = (dir / "pano.png").string();
    REQUIRE(cv::imwrite(panoPath, pano));

    const auto cmpRes = spherecam::compareToWorld(panoPath, loadedGt.value, mask);
    REQUIRE(cmpRes.ok);
    CHECK(cmpRes.value.mse == doctest::Approx(25.0).epsilon(1e-4));
    const double expectedPsnr = 10.0 * std::log10((255.0 * 255.0) / 25.0);
    CHECK(cmpRes.value.psnrDb == doctest::Approx(expectedPsnr).epsilon(1e-3));

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("levelingErrorDeg ignores CV horizontal yaw and isolates gravity tilt") {
    std::vector<cv::Matx33d> trueR;
    for (int i = 0; i < 6; ++i) {
        trueR.push_back(rotY(i * 60.0) * rotX((i % 2 == 0) ? 12.0 : -12.0));
    }

    // Pure CV vertical yaw (rotY) must produce zero leveling error.
    std::vector<cv::Matx33d> pureYaw;
    pureYaw.reserve(trueR.size());
    const cv::Matx33d yawOnly = rotY(123.0);
    for (const auto& r : trueR) {
        pureYaw.push_back(yawOnly * r);
    }
    const auto yawRes = spherecam::levelingErrorDeg(pureYaw, trueR);
    REQUIRE(yawRes.ok);
    CHECK(yawRes.value == doctest::Approx(0.0).epsilon(1e-6));

    // Combined 70 deg yaw around +y_V and 2.5 deg tilt around +x_V must isolate 2.5 deg.
    std::vector<cv::Matx33d> tilted;
    tilted.reserve(trueR.size());
    const cv::Matx33d gTilt = rotY(70.0) * rotX(2.5);
    for (const auto& r : trueR) {
        tilted.push_back(gTilt * r);
    }
    const auto tiltRes = spherecam::levelingErrorDeg(tilted, trueR);
    REQUIRE(tiltRes.ok);
    CHECK(tiltRes.value == doctest::Approx(2.5).epsilon(1e-5));

    // Error handling for mismatched or too-small inputs.
    CHECK(!spherecam::levelingErrorDeg({trueR[0], trueR[1]}, {trueR[0], trueR[1]}).ok);
    CHECK(!spherecam::levelingErrorDeg(tilted, {trueR[0], trueR[1], trueR[2]}).ok);
}

