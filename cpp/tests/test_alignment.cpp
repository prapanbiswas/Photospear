#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <string>
#include <vector>

#include "spherecam/alignment.hpp"
#include "spherecam/camera_io.hpp"
#include "spherecam/cancel.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/features.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/kabsch.hpp"
#include "spherecam/matching.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kDegToRad = kPi / 180.0;
constexpr double kRadToDeg = 180.0 / kPi;

std::string synthDirOrSkip() {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    return (env != nullptr && *env != '\0') ? std::string(env) : std::string{};
}

spherecam::CheckpointInputs makeCheckpointInputs(
    const spherecam::SessionData& session,
    const std::vector<spherecam::FrameInfo>& frames
) {
    spherecam::CheckpointInputs ci;
    ci.sessionId = session.sessionId;
    ci.featureType = "SIFT";
    ci.canvasWidth = 4096;
    ci.jpegQuality = 95;
    ci.seamFinder = "GRAPH_CUT";
    ci.numBands = 5;
    ci.hdrFusion = false;
    for (const auto& f : frames) {
        spherecam::CheckpointFrameInput cfi;
        cfi.file = session.frames[static_cast<std::size_t>(f.id)].file;
        cfi.width = f.width;
        cfi.height = f.height;
        ci.frames.push_back(std::move(cfi));
    }
    return ci;
}

cv::Matx33d rotXDeg(double deg) {
    const double r = deg * kDegToRad;
    const double c = std::cos(r);
    const double s = std::sin(r);
    return cv::Matx33d(1.0, 0.0, 0.0, 0.0, c, -s, 0.0, s, c);
}

// Convert CV-world R_V_from_C directly back to device Hamilton quaternion R_W_from_D for θ=90.
spherecam::Quaternion cvRotationToQuatTheta90(const cv::Matx33d& rCv) {
    // M = [[1,0,0],[0,0,-1],[0,1,0]], R_D_from_C(90) = [[0,-1,0],[-1,0,0],[0,0,-1]].
    const cv::Matx33d mT(1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -1.0, 0.0);
    const cv::Matx33d rDc90(0.0, -1.0, 0.0, -1.0, 0.0, 0.0, 0.0, 0.0, -1.0);
    const cv::Matx33d rWd = mT * rCv * rDc90.t();
    return spherecam::mat3ToQuaternion(rWd);
}

void drawTexturedCluster(cv::Mat& worldCanvas, double seedBias) {
    for (int i = 0; i < 650; ++i) {
        const int x = static_cast<int>(std::fmod(std::abs(std::sin(i * 12.9898 + seedBias) * 43758.5453), 1.0) *
                                       (worldCanvas.cols - 32)) + 16;
        const int y = static_cast<int>(std::fmod(std::abs(std::cos(i * 78.233 + seedBias) * 19341.123), 1.0) *
                                       (worldCanvas.rows - 32)) + 16;
        const int rad = 4 + (i % 14);
        const cv::Scalar col(
            30 + ((i * 53) % 210),
            35 + ((i * 97) % 200),
            40 + ((i * 151) % 200)
        );
        if ((i % 2) == 0) {
            cv::circle(worldCanvas, cv::Point(x, y), rad, col, -1, cv::LINE_AA);
        } else {
            cv::rectangle(worldCanvas, cv::Rect(x - rad, y - rad / 2, rad * 2, rad), col, -1);
        }
        cv::line(worldCanvas, cv::Point(x - rad, y), cv::Point(x + rad, y + 3), cv::Scalar(250, 250, 250), 1);
    }
}

cv::Mat renderCameraFrameFromEquirect(
    const cv::Mat& worldEquirect,
    const cv::Matx33d& rCv,
    const cv::Matx33d& kMat,
    const cv::Size& outSize
) {
    cv::Mat mapX(outSize, CV_32F);
    cv::Mat mapY(outSize, CV_32F);
    const cv::Matx33d h = rCv * kMat.inv();
    const double wc = static_cast<double>(worldEquirect.cols);
    const double hc = static_cast<double>(worldEquirect.rows);
    for (int v = 0; v < outSize.height; ++v) {
        float* mx = mapX.ptr<float>(v);
        float* my = mapY.ptr<float>(v);
        for (int u = 0; u < outSize.width; ++u) {
            cv::Vec3d ray = h * cv::Vec3d(u, v, 1.0);
            const double len = cv::norm(ray);
            if (len > 0.0) ray /= len;
            double lon = std::atan2(ray[0], ray[2]);
            double lat = std::acos(std::clamp(ray[1], -1.0, 1.0));
            double px = (0.5 + lon / (2.0 * kPi)) * wc;
            if (px < 0.0) px += wc;
            if (px >= wc) px -= wc;
            double py = ((kPi - lat) / kPi) * hc;
            py = std::clamp(py, 0.0, hc - 1.001);
            mx[u] = static_cast<float>(px);
            my[u] = static_cast<float>(py);
        }
    }
    cv::Mat frame;
    cv::remap(worldEquirect, frame, mapX, mapY, cv::INTER_LINEAR, cv::BORDER_WRAP);
    return frame;
}

}  // namespace

TEST_CASE("weightedMedianFocal and centerPanoramaAboutY pure unit checks") {
    CHECK(spherecam::weightedMedianFocal({}) == doctest::Approx(0.0));
    CHECK(spherecam::weightedMedianFocal({{500.0, 10}, {600.0, 100}, {900.0, 10}}) ==
          doctest::Approx(600.0));
    CHECK(spherecam::weightedMedianFocal({{500.0, 20}, {700.0, 20}}) ==
          doctest::Approx(600.0));

    std::vector<cv::Matx33d> rots = {
        spherecam::rotationAboutCvYDeg(47.5) * rotXDeg(-10.0),
        spherecam::rotationAboutCvYDeg(82.5) * rotXDeg(5.0),
        spherecam::rotationAboutCvYDeg(-22.5),
    };
    const double relBefore = spherecam::rotationAngleDeg(rots[0], rots[1]);
    const double offset = spherecam::centerPanoramaAboutY(rots);
    CHECK(offset == doctest::Approx(-47.5).epsilon(1e-6));

    const double az0 = std::atan2(rots[0](0, 2), rots[0](2, 2)) * kRadToDeg;
    CHECK(az0 == doctest::Approx(0.0).epsilon(1e-9));
    CHECK(rots[0](2, 2) > 0.0);
    CHECK(spherecam::rotationAngleDeg(rots[0], rots[1]) == doctest::Approx(relBefore).epsilon(1e-6));
}

TEST_CASE("alignCameras rejects fewer than 3 frames with ALIGNMENT_FAILED") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_align_too_few";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    spherecam::SessionData session;
    session.frames.resize(2);
    spherecam::FeatureSet feats;
    feats.frames.resize(2);
    spherecam::MatchingResult matches;
    matches.numFrames = 2;

    const auto planRes = spherecam::planMemory(4096, 2, 800, 600, 500, 0, false, 2);
    REQUIRE(planRes.ok);
    spherecam::CheckpointInputs ci;
    ci.sessionId = "too_few";
    ci.featureType = "SIFT";
    ci.canvasWidth = 4096;
    auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover((dir / "work").string(), ci);
    REQUIRE(ledgerRes.ok);
    spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);

    const auto res = spherecam::alignCameras(
        session, feats, matches, (dir / "work").string(), planRes.value, rep, ledgerRes.value);
    CHECK(!res.ok);
    CHECK(res.errorCode == spherecam::StitchErrorCode::ALIGNMENT_FAILED);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("alignCameras handles all-featureless sessions with IMU_ONLY_ALIGNMENT warning") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_align_imu_only";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory((dir / "frames").string()).ok);
    const std::string workDir = (dir / "work").string();

    cv::Mat blank(600, 800, CV_8UC3, cv::Scalar(180, 195, 210));
    spherecam::SessionData session;
    session.sessionId = "imu_only";
    session.camera.sensorOrientation = 90;
    session.camera.imageWidth = 800;
    session.camera.imageHeight = 600;
    session.camera.fxPx = 616.0;
    session.camera.fyPx = 616.0;
    session.camera.cxPx = 400.0;
    session.camera.cyPx = 300.0;

    session.frames.resize(4);
    for (int i = 0; i < 4; ++i) {
        const std::string rel = "frames/f00" + std::to_string(i) + ".jpg";
        REQUIRE(cv::imwrite((dir / rel).string(), blank));
        session.frames[static_cast<std::size_t>(i)].id = i;
        session.frames[static_cast<std::size_t>(i)].file = rel;
        session.frames[static_cast<std::size_t>(i)].quat =
            cvRotationToQuatTheta90(spherecam::rotationAboutCvYDeg(20.0 + i * 40.0));
        if (i + 1 < 4) session.frames[static_cast<std::size_t>(i)].neighbors.push_back({i + 1, 0.30});
        if (i > 0) session.frames[static_cast<std::size_t>(i)].neighbors.push_back({i - 1, 0.30});
    }

    const auto framesRes = spherecam::buildFrameInfos(session, dir.string());
    REQUIRE(framesRes.ok);
    const auto planRes = spherecam::planMemory(4096, 4, 800, 600, 500, 0, false, 2);
    REQUIRE(planRes.ok);
    auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
        workDir, makeCheckpointInputs(session, framesRes.value));
    REQUIRE(ledgerRes.ok);
    spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);

    const auto featRes = spherecam::extractFeatures(
        framesRes.value, workDir, planRes.value, spherecam::FeatureKind::SIFT, rep, ledgerRes.value);
    REQUIRE(featRes.ok);
    const auto matchRes = spherecam::matchNeighbors(
        session, featRes.value, workDir, planRes.value, rep, ledgerRes.value);
    REQUIRE(matchRes.ok);

    const auto alignRes = spherecam::alignCameras(
        session, featRes.value, matchRes.value, workDir, planRes.value, rep, ledgerRes.value);
    REQUIRE(alignRes.ok);
    CHECK(alignRes.value.imuFrameCount == 4);
    CHECK(alignRes.value.baFrameCount == 0);
    bool hasImuWarn = false;
    for (const auto& w : alignRes.value.camerasFile.warnings) {
        if (w == "IMU_ONLY_ALIGNMENT") hasImuWarn = true;
    }
    CHECK(hasImuWarn);
    const auto& r0 = alignRes.value.camerasFile.cameras[0].R;
    CHECK(std::atan2(r0(0, 2), r0(2, 2)) == doctest::Approx(0.0).epsilon(1e-6));

    // Reload checkpoint cleanly on second call.
    const auto resumed = spherecam::alignCameras(
        session, featRes.value, matchRes.value, workDir, planRes.value, rep, ledgerRes.value);
    REQUIRE(resumed.ok);
    CHECK(resumed.value.resumedFromCheckpoint);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("alignCameras solves and levels both components of a 2-component graph") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_align_two_comp";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory((dir / "frames").string()).ok);
    const std::string workDir = (dir / "work").string();

    cv::Mat world(1024, 2048, CV_8UC3, cv::Scalar(40, 50, 60));
    drawTexturedCluster(world, 1.7);

    const cv::Size imgSize(800, 600);
    const cv::Matx33d kMat(616.0, 0.0, 400.0, 0.0, 616.0, 300.0, 0.0, 0.0, 1.0);
    const std::vector<double> trueYaws = {0.0, 25.0, 50.0, 170.0, 195.0, 220.0};
    const std::vector<double> seedBias = {1.2, -0.8, 0.6, -1.1, 0.9, -0.5};

    spherecam::SessionData session;
    session.sessionId = "two_comp";
    session.camera.sensorOrientation = 90;
    session.camera.imageWidth = imgSize.width;
    session.camera.imageHeight = imgSize.height;
    session.camera.fxPx = 616.0;
    session.camera.fyPx = 616.0;
    session.camera.cxPx = 400.0;
    session.camera.cyPx = 300.0;
    session.imu.gyroTrustworthy = true;
    session.frames.resize(6);

    std::vector<cv::Matx33d> trueRCv;
    for (int i = 0; i < 6; ++i) {
        const cv::Matx33d rTrue = spherecam::rotationAboutCvYDeg(trueYaws[static_cast<std::size_t>(i)]);
        trueRCv.push_back(rTrue);
        const cv::Mat frame = renderCameraFrameFromEquirect(world, rTrue, kMat, imgSize);
        const std::string rel = "frames/f00" + std::to_string(i) + ".jpg";
        REQUIRE(cv::imwrite((dir / rel).string(), frame));

        const cv::Matx33d rSeed =
            spherecam::rotationAboutCvYDeg(trueYaws[static_cast<std::size_t>(i)] + seedBias[static_cast<std::size_t>(i)]);
        session.frames[static_cast<std::size_t>(i)].id = i;
        session.frames[static_cast<std::size_t>(i)].file = rel;
        session.frames[static_cast<std::size_t>(i)].quat = cvRotationToQuatTheta90(rSeed);
    }
    session.frames[0].neighbors = {{1, 0.45}};
    session.frames[1].neighbors = {{0, 0.45}, {2, 0.45}};
    session.frames[2].neighbors = {{1, 0.45}};
    session.frames[3].neighbors = {{4, 0.45}};
    session.frames[4].neighbors = {{3, 0.45}, {5, 0.45}};
    session.frames[5].neighbors = {{4, 0.45}};

    const auto framesRes = spherecam::buildFrameInfos(session, dir.string());
    REQUIRE(framesRes.ok);
    const auto planRes = spherecam::planMemory(4096, 6, imgSize.width, imgSize.height, 500, 0, false, 2);
    REQUIRE(planRes.ok);
    auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
        workDir, makeCheckpointInputs(session, framesRes.value));
    REQUIRE(ledgerRes.ok);
    spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);

    const auto featRes = spherecam::extractFeatures(
        framesRes.value, workDir, planRes.value, spherecam::FeatureKind::SIFT, rep, ledgerRes.value);
    REQUIRE(featRes.ok);
    const auto matchRes = spherecam::matchNeighbors(
        session, featRes.value, workDir, planRes.value, rep, ledgerRes.value);
    REQUIRE(matchRes.ok);
    REQUIRE(matchRes.value.graph.componentCount() == 2);

    const auto alignRes = spherecam::alignCameras(
        session, featRes.value, matchRes.value, workDir, planRes.value, rep, ledgerRes.value);
    REQUIRE(alignRes.ok);
    CHECK(alignRes.value.componentCount == 2);
    CHECK(alignRes.value.baFrameCount == 6);

    // Each 3-frame component independently matches its ground truth and levels cleanly.
    std::vector<cv::Matx33d> estC0 = {
        alignRes.value.camerasFile.cameras[0].R,
        alignRes.value.camerasFile.cameras[1].R,
        alignRes.value.camerasFile.cameras[2].R,
    };
    std::vector<cv::Matx33d> estC1 = {
        alignRes.value.camerasFile.cameras[3].R,
        alignRes.value.camerasFile.cameras[4].R,
        alignRes.value.camerasFile.cameras[5].R,
    };
    const auto e0 = spherecam::alignmentErrorDeg(estC0, {trueRCv[0], trueRCv[1], trueRCv[2]});
    const auto e1 = spherecam::alignmentErrorDeg(estC1, {trueRCv[3], trueRCv[4], trueRCv[5]});
    const auto l0 = spherecam::levelingErrorDeg(estC0, {trueRCv[0], trueRCv[1], trueRCv[2]});
    const auto l1 = spherecam::levelingErrorDeg(estC1, {trueRCv[3], trueRCv[4], trueRCv[5]});
    REQUIRE(e0.ok);
    REQUIRE(e1.ok);
    REQUIRE(l0.ok);
    REQUIRE(l1.ok);
    CHECK(e0.value.meanDeg < 0.5);
    CHECK(e1.value.meanDeg < 0.5);
    CHECK(l0.value < 1.5);
    CHECK(l1.value < 1.5);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("Synthetic alignment scenarios on SPHERECAM_SYNTH_DIR") {
    const std::string synthDir = synthDirOrSkip();
    if (synthDir.empty()) {
        MESSAGE("Skipping SPHERECAM_SYNTH_DIR alignment scenarios (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    auto runPipelineToAlignment = [&](const std::string& scenarioName,
                                      const std::string& workDir,
                                      spherecam::SessionData& outSession,
                                      spherecam::GroundTruthData& outGt,
                                      spherecam::AlignmentResult& outAlign) {
        const std::filesystem::path sDir = std::filesystem::path(synthDir) / scenarioName;
        REQUIRE(std::filesystem::exists(sDir / "session.json"));
        const auto sessRes = spherecam::loadSession(sDir.string(), true);
        REQUIRE(sessRes.ok);
        outSession = sessRes.value;

        const auto gtRes = spherecam::loadGroundTruth((sDir / "ground_truth.json").string());
        REQUIRE(gtRes.ok);
        outGt = gtRes.value;

        const auto framesRes = spherecam::buildFrameInfos(outSession, sDir.string());
        REQUIRE(framesRes.ok);
        const auto planRes = spherecam::planMemory(
            4096,
            static_cast<int32_t>(framesRes.value.size()),
            outSession.camera.imageWidth,
            outSession.camera.imageHeight,
            500,
            0,
            false,
            2
        );
        REQUIRE(planRes.ok);

        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir, makeCheckpointInputs(outSession, framesRes.value));
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);

        const auto featRes = spherecam::extractFeatures(
            framesRes.value, workDir, planRes.value, spherecam::FeatureKind::SIFT, rep, ledgerRes.value);
        REQUIRE(featRes.ok);
        const auto matchRes = spherecam::matchNeighbors(
            outSession, featRes.value, workDir, planRes.value, rep, ledgerRes.value);
        REQUIRE(matchRes.ok);
        const auto alignRes = spherecam::alignCameras(
            outSession, featRes.value, matchRes.value, workDir, planRes.value, rep, ledgerRes.value);
        REQUIRE(alignRes.ok);
        outAlign = alignRes.value;
    };

    auto evalAgainstGt = [&](const spherecam::GroundTruthData& gt,
                             const spherecam::AlignmentResult& align,
                             double& outMeanDeg,
                             double& outMaxDeg,
                             double& outLevelDeg,
                             std::vector<double>* outPerFrame = nullptr) {
        std::vector<cv::Matx33d> estR;
        std::vector<cv::Matx33d> trueR;
        REQUIRE(align.camerasFile.cameras.size() == gt.frames.size());
        for (std::size_t i = 0; i < gt.frames.size(); ++i) {
            estR.push_back(align.camerasFile.cameras[i].R);
            trueR.push_back(gt.frames[i].trueRCv);
        }
        const auto ae = spherecam::alignmentErrorDeg(estR, trueR);
        const auto le = spherecam::levelingErrorDeg(estR, trueR);
        REQUIRE(ae.ok);
        REQUIRE(le.ok);
        outMeanDeg = ae.value.meanDeg;
        outMaxDeg = ae.value.maxDeg;
        outLevelDeg = le.value;
        if (outPerFrame != nullptr) {
            *outPerFrame = ae.value.perFrameDeg;
        }
    };

    // clean: focal < 1%, azimuth 0, checkpoint resume & quick cancellation.
    {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_align_clean_work").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::AlignmentResult align;
        runPipelineToAlignment("clean", workDir, session, gt, align);

        double meanDeg = 0.0, maxDeg = 0.0, levelDeg = 0.0;
        evalAgainstGt(gt, align, meanDeg, maxDeg, levelDeg);
        CHECK(meanDeg < 0.3);
        CHECK(levelDeg < 1.0);
        const double focalErrFrac = std::abs(align.camerasFile.focalFull - gt.trueFxPx) / gt.trueFxPx;
        CHECK(focalErrFrac < 0.01);

        const auto& r0 = align.camerasFile.cameras[0].R;
        CHECK(std::atan2(r0(0, 2), r0(2, 2)) * kRadToDeg == doctest::Approx(0.0).epsilon(1e-5));

        // Resume + cancellation verification.
        const auto framesRes = spherecam::buildFrameInfos(
            session, (std::filesystem::path(synthDir) / "clean").string());
        REQUIRE(framesRes.ok);
        const auto planRes = spherecam::planMemory(
            4096, static_cast<int32_t>(framesRes.value.size()),
            session.camera.imageWidth, session.camera.imageHeight, 500, 0, false, 2);
        REQUIRE(planRes.ok);
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir, makeCheckpointInputs(session, framesRes.value));
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter rep(spherecam::defaultStageWeights(false), nullptr);
        const auto featRes = spherecam::extractFeatures(
            framesRes.value, workDir, planRes.value, spherecam::FeatureKind::SIFT, rep, ledgerRes.value);
        REQUIRE(featRes.ok);
        const auto matchRes = spherecam::matchNeighbors(
            session, featRes.value, workDir, planRes.value, rep, ledgerRes.value);
        REQUIRE(matchRes.ok);
        const auto alignResumed = spherecam::alignCameras(
            session, featRes.value, matchRes.value, workDir, planRes.value, rep, ledgerRes.value);
        REQUIRE(alignResumed.ok);
        CHECK(alignResumed.value.resumedFromCheckpoint);

        REQUIRE(ledgerRes.value.invalidateFrom(spherecam::StageId::ALIGNMENT).ok);
        spherecam::requestCancel();
        const auto t0 = std::chrono::steady_clock::now();
        const auto cancelled = spherecam::alignCameras(
            session, featRes.value, matchRes.value, workDir, planRes.value, rep, ledgerRes.value);
        const double elapsedMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - t0).count();
        spherecam::resetCancel();
        CHECK(!cancelled.ok);
        CHECK(cancelled.errorCode == spherecam::StitchErrorCode::CANCELLED);
        CHECK(elapsedMs < 200.0);

        spherecam::removeDirectoryRecursive(workDir);
    }

    // noisy: mean < 0.3 deg, max < 0.8 deg, leveling < 1.0 deg.
    if (std::filesystem::exists(std::filesystem::path(synthDir) / "noisy" / "session.json")) {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_align_noisy_work").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::AlignmentResult align;
        runPipelineToAlignment("noisy", workDir, session, gt, align);

        double meanDeg = 0.0, maxDeg = 0.0, levelDeg = 0.0;
        evalAgainstGt(gt, align, meanDeg, maxDeg, levelDeg);
        MESSAGE("noisy alignment mean=", meanDeg, " max=", maxDeg, " level=", levelDeg);
        CHECK(meanDeg < 0.3);
        CHECK(maxDeg < 0.8);
        CHECK(levelDeg < 1.0);

        spherecam::removeDirectoryRecursive(workDir);
    }

    // bad-focal (8% wrong seed): fShared within 2% of truth.
    if (std::filesystem::exists(std::filesystem::path(synthDir) / "bad-focal" / "session.json")) {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_align_badfocal_work").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::AlignmentResult align;
        runPipelineToAlignment("bad-focal", workDir, session, gt, align);

        const double focalErrPct = 100.0 * std::abs(align.camerasFile.focalFull - gt.trueFxPx) / gt.trueFxPx;
        MESSAGE("bad-focal error %=", focalErrPct);
        CHECK(focalErrPct < 2.0);

        spherecam::removeDirectoryRecursive(workDir);
    }

    // featureless-zenith: zenith frame error < 3.0 deg.
    if (std::filesystem::exists(std::filesystem::path(synthDir) / "featureless-zenith" / "session.json")) {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_align_zenith_work").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::AlignmentResult align;
        runPipelineToAlignment("featureless-zenith", workDir, session, gt, align);

        std::size_t zenithIdx = 0;
        double bestPitch = -999.0;
        for (std::size_t i = 0; i < gt.frames.size(); ++i) {
            if (gt.frames[i].plannedPitchDeg > bestPitch) {
                bestPitch = gt.frames[i].plannedPitchDeg;
                zenithIdx = i;
            }
        }
        double meanDeg = 0.0, maxDeg = 0.0, levelDeg = 0.0;
        std::vector<double> perFrame;
        evalAgainstGt(gt, align, meanDeg, maxDeg, levelDeg, &perFrame);
        MESSAGE("featureless-zenith frame error=", perFrame[zenithIdx]);
        CHECK(align.camerasFile.cameras[zenithIdx].source == "INTERP");
        CHECK(perFrame[zenithIdx] < 3.0);

        spherecam::removeDirectoryRecursive(workDir);
    }

    // drift: mean < 0.5 deg.
    if (std::filesystem::exists(std::filesystem::path(synthDir) / "drift" / "session.json")) {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_align_drift_work").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::AlignmentResult align;
        runPipelineToAlignment("drift", workDir, session, gt, align);

        double meanDeg = 0.0, maxDeg = 0.0, levelDeg = 0.0;
        evalAgainstGt(gt, align, meanDeg, maxDeg, levelDeg);
        MESSAGE("drift alignment mean=", meanDeg, " max=", maxDeg, " level=", levelDeg);
        CHECK(meanDeg < 0.5);

        spherecam::removeDirectoryRecursive(workDir);
    }

    // missing-frames: no crash and remaining frames aligned cleanly.
    if (std::filesystem::exists(std::filesystem::path(synthDir) / "missing-frames" / "session.json")) {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_align_missing_work").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::AlignmentResult align;
        runPipelineToAlignment("missing-frames", workDir, session, gt, align);

        double meanDeg = 0.0, maxDeg = 0.0, levelDeg = 0.0;
        evalAgainstGt(gt, align, meanDeg, maxDeg, levelDeg);
        MESSAGE("missing-frames alignment mean=", meanDeg, " baCount=", align.baFrameCount);
        CHECK(align.baFrameCount >= 3);
        CHECK(meanDeg < 0.5);

        spherecam::removeDirectoryRecursive(workDir);
    }
}
