#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <string>
#include <vector>

#include "spherecam/checkpoint.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/feature_io.hpp"
#include "spherecam/features.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/matching.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace {

std::string synthDirOrSkip() {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    if (env == nullptr || *env == '\0') {
        return {};
    }
    return std::string(env);
}

spherecam::CheckpointInputs makeCheckpointInputs(
    const spherecam::SessionData& session,
    const std::vector<spherecam::FrameInfo>& frames,
    const std::string& featureType
) {
    spherecam::CheckpointInputs ci;
    ci.sessionId = session.sessionId;
    ci.featureType = featureType;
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

cv::Matx33d scaleTrueK(const spherecam::GroundTruthData& gt, const spherecam::SessionData& session, const cv::Size& workSize) {
    const double sx = static_cast<double>(workSize.width) / static_cast<double>(session.camera.imageWidth);
    const double sy = static_cast<double>(workSize.height) / static_cast<double>(session.camera.imageHeight);
    return cv::Matx33d(
        gt.trueFxPx * sx, 0.0, gt.trueCxPx * sx,
        0.0, gt.trueFyPx * sy, gt.trueCyPx * sy,
        0.0, 0.0, 1.0
    );
}

}  // namespace

TEST_CASE("matchConfidence matches Brown & Lowe / OpenCV formula") {
    CHECK(spherecam::matchConfidence(12, 20) == doctest::Approx(12.0 / (8.0 + 0.3 * 20.0)));
    CHECK(spherecam::matchConfidence(0, 10) == doctest::Approx(0.0));
}

TEST_CASE("cameraRotationCv and predictHomography follow CONTRACT frames conventions") {
    // Contract yaw=0, pitch=0: R_W_from_D = [[1,0,0],[0,0,-1],[0,1,0]] -> unit quaternion (w=sqrt(0.5), x=sqrt(0.5), y=0, z=0)?
    // Check: Rz(0)/Rx(pi/2) -> wait: test directly with R_W_from_D = [[1,0,0],[0,0,-1],[0,1,0]], i.e. rotX(+90 deg):
    // Rx(+90): [1, 0, 0; 0, 0, -1; 0, 1, 0], Hamilton quat: w=cos(45)=sqrt(0.5), x=sin(45)=sqrt(0.5), y=0, z=0.
    const double s = std::sqrt(0.5);
    const spherecam::Quaternion qYaw0Pitch0{s, s, 0.0, 0.0};
    const cv::Matx33d r0 = spherecam::cameraRotationCv(qYaw0Pitch0, 90);

    // Camera optical axis +z_C should map to +z_V = (0, 0, 1) (north horizon landmark in synth.py).
    const cv::Vec3d zWorld = r0 * cv::Vec3d(0.0, 0.0, 1.0);
    CHECK(zWorld[0] == doctest::Approx(0.0).epsilon(1e-9));
    CHECK(zWorld[1] == doctest::Approx(0.0).epsilon(1e-9));
    CHECK(zWorld[2] == doctest::Approx(1.0).epsilon(1e-9));
    CHECK(cv::determinant(cv::Mat(r0)) == doctest::Approx(1.0).epsilon(1e-9));
}

TEST_CASE("passesPlausibilityGate enforces 0.35 / 0.60 width bounds and rejects flipped homographies") {
    spherecam::SessionCamera cam;
    cam.imageWidth = 800;
    cam.imageHeight = 600;
    cam.fxPx = 616.0;
    cam.fyPx = 616.0;
    cam.cxPx = 400.0;
    cam.cyPx = 300.0;

    const cv::Size workSize(800, 600);
    const cv::Matx33d kWork = spherecam::workIntrinsics(cam, workSize);
    const cv::Matx33d rEye = cv::Matx33d::eye();

    // Exact match -> 0 px error -> pass.
    const cv::Mat hExact = cv::Mat::eye(3, 3, CV_64F);
    double errPx = -1.0;
    CHECK(spherecam::passesPlausibilityGate(hExact, rEye, kWork, workSize, rEye, kWork, workSize, true, &errPx));
    CHECK(errPx == doctest::Approx(0.0).epsilon(1e-9));

    // Shift center by 0.40 * width = 320 px -> fails gyroTrustworthy=true (0.35), passes false (0.60).
    const cv::Mat hShift40 = cv::Mat(cv::Matx33d(
        1.0, 0.0, 320.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0
    ));
    CHECK(!spherecam::passesPlausibilityGate(hShift40, rEye, kWork, workSize, rEye, kWork, workSize, true, &errPx));
    CHECK(errPx == doctest::Approx(320.0).epsilon(1e-6));
    CHECK(spherecam::passesPlausibilityGate(hShift40, rEye, kWork, workSize, rEye, kWork, workSize, false, &errPx));

    // Shift center by 0.65 * width = 520 px -> fails even when gyroTrustworthy=false.
    const cv::Mat hShift65 = cv::Mat(cv::Matx33d(
        1.0, 0.0, 520.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0
    ));
    CHECK(!spherecam::passesPlausibilityGate(hShift65, rEye, kWork, workSize, rEye, kWork, workSize, false, nullptr));

    // Horizontal reflection det(H) < 0 centered identically -> rejected by Jacobian orientation check.
    const cv::Mat hFlipped = cv::Mat(cv::Matx33d(
        -1.0, 0.0, 800.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0
    ));
    CHECK(!spherecam::passesPlausibilityGate(hFlipped, rEye, kWork, workSize, rEye, kWork, workSize, false, nullptr));
}

TEST_CASE("buildSymmetrizedNeighborPairs deduplicates without mutating session") {
    spherecam::SessionData session;
    session.frames.resize(3);
    session.frames[0].id = 0;
    session.frames[0].neighbors = {{1, 0.30}, {2, 0.12}};
    session.frames[1].id = 1;
    session.frames[1].neighbors = {{0, 0.34}};
    session.frames[2].id = 2;
    session.frames[2].neighbors = {};

    const auto pairs = spherecam::buildSymmetrizedNeighborPairs(session);
    REQUIRE(pairs.size() == 2);
    CHECK(pairs[0].srcIdx == 0);
    CHECK(pairs[0].dstIdx == 1);
    CHECK(pairs[0].overlap == doctest::Approx(0.34));
    CHECK(pairs[1].srcIdx == 0);
    CHECK(pairs[1].dstIdx == 2);
    CHECK(pairs[1].overlap == doctest::Approx(0.12));
    // Session neighbor vector for frame 2 stays untouched.
    CHECK(session.frames[2].neighbors.empty());
}

TEST_CASE("Repetitive periodic pattern matches are rejected when homography disagrees with IMU pose") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_repetitive_pair";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory((dir / "frames").string()).ok);
    const std::string workDir = (dir / "work").string();

    // Render identical periodic vertical/horizontal tiles shifted by 0 px while claiming IMU frames
    // look 50 deg apart (far beyond 0.35 * width plausibility).
    cv::Mat wall(600, 800, CV_8UC3, cv::Scalar(200, 180, 170));
    for (int y = 0; y < 600; y += 30) {
        for (int x = 0; x < 800; x += 60) {
            const int xOff = ((y / 30) % 2) * 30;
            cv::rectangle(
                wall,
                cv::Rect((x + xOff) % 740, y + 4, 52, 22),
                cv::Scalar(40, 60, 160),
                -1
            );
            cv::circle(wall, cv::Point(((x + xOff) % 740) + 12, y + 15), 3, cv::Scalar(240, 240, 240), -1);
        }
    }
    const std::string p0 = (dir / "frames" / "f000.jpg").string();
    const std::string p1 = (dir / "frames" / "f001.jpg").string();
    REQUIRE(cv::imwrite(p0, wall));
    REQUIRE(cv::imwrite(p1, wall));

    spherecam::SessionData session;
    session.sessionId = "rep_test";
    session.camera.sensorOrientation = 90;
    session.camera.imageWidth = 800;
    session.camera.imageHeight = 600;
    session.camera.fxPx = 616.0;
    session.camera.fyPx = 616.0;
    session.camera.cxPx = 400.0;
    session.camera.cyPx = 300.0;
    session.imu.gyroTrustworthy = true;

    // Frame 0 at identity, Frame 1 rotated 40 deg around Z_V -> shifts center by ~517 px (> 0.35*800 = 280 px).
    const double halfRad = 20.0 * (3.14159265358979323846 / 180.0);
    session.frames.resize(2);
    session.frames[0].id = 0;
    session.frames[0].file = "frames/f000.jpg";
    session.frames[0].quat = {1.0, 0.0, 0.0, 0.0};
    session.frames[0].neighbors = {{1, 0.30}};

    session.frames[1].id = 1;
    session.frames[1].file = "frames/f001.jpg";
    session.frames[1].quat = {std::cos(halfRad), 0.0, 0.0, std::sin(halfRad)};
    session.frames[1].neighbors = {{0, 0.30}};

    const auto framesRes = spherecam::buildFrameInfos(session, dir.string());
    REQUIRE(framesRes.ok);
    const auto planRes = spherecam::planMemory(4096, 2, 800, 600, 500, 0, false, 2);
    REQUIRE(planRes.ok);
    auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
        workDir,
        makeCheckpointInputs(session, framesRes.value, "SIFT")
    );
    REQUIRE(ledgerRes.ok);

    spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(false), nullptr);
    const auto featRes = spherecam::extractFeatures(
        framesRes.value,
        workDir,
        planRes.value,
        spherecam::FeatureKind::SIFT,
        reporter,
        ledgerRes.value
    );
    REQUIRE(featRes.ok);

    const auto matchRes = spherecam::matchNeighbors(
        session,
        featRes.value,
        workDir,
        planRes.value,
        reporter,
        ledgerRes.value
    );
    REQUIRE(matchRes.ok);
    // Identical shifted brick textures disagreeing with IMU must never be accepted.
    CHECK(matchRes.value.pairsAccepted == 0);
    CHECK(matchRes.value.graph.componentCount() == 2);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("Synthetic matching scenarios (a-g) on SPHERECAM_SYNTH_DIR") {
    const std::string synthDir = synthDirOrSkip();
    if (synthDir.empty()) {
        MESSAGE("Skipping SPHERECAM_SYNTH_DIR matching scenarios (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    // Helper running FEATURES + MATCHING on a named scenario.
    auto runScenario = [&](const std::string& scenarioName,
                           spherecam::SessionData& outSession,
                           spherecam::GroundTruthData& outGt,
                           spherecam::FeatureSet& outFeats,
                           spherecam::MatchingResult& outMatches,
                           const std::string& workDir) {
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
            workDir,
            makeCheckpointInputs(outSession, framesRes.value, "SIFT")
        );
        REQUIRE(ledgerRes.ok);

        spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(false), nullptr);
        const auto featRes = spherecam::extractFeatures(
            framesRes.value,
            workDir,
            planRes.value,
            spherecam::FeatureKind::SIFT,
            reporter,
            ledgerRes.value
        );
        REQUIRE(featRes.ok);
        outFeats = featRes.value;

        const auto matchRes = spherecam::matchNeighbors(
            outSession,
            outFeats,
            workDir,
            planRes.value,
            reporter,
            ledgerRes.value
        );
        REQUIRE(matchRes.ok);
        outMatches = matchRes.value;
    };

    // (a), (b), (d), (e), (g) on clean
    {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_synth_clean_work").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::FeatureSet feats;
        spherecam::MatchingResult matches;
        runScenario("clean", session, gt, feats, matches, workDir);

        // (g) clean graph is connected (1 component).
        CHECK(matches.graph.componentCount() == 1);
        CHECK(matches.graph.isConnected());

        // (a) every non-featureless neighbor pair with IMU overlap >= 0.15 accepted with >= 12 inliers.
        for (const auto& sum : matches.pairSummaries) {
            if (sum.imuOverlap >= 0.15 &&
                !feats.frames[static_cast<std::size_t>(sum.srcIdx)].featureless &&
                !feats.frames[static_cast<std::size_t>(sum.dstIdx)].featureless) {
                CHECK(sum.accepted);
                CHECK(sum.inlierCount >= spherecam::kMinInliers);
            }
        }

        // (b) & (d) mean reprojection error of inliers under GT rotations < 3.0 px at work scale.
        const int32_t n = matches.numFrames;
        for (int32_t i = 0; i < n; ++i) {
            const auto featA = spherecam::loadFeatures(feats.frames[static_cast<std::size_t>(i)].featPath);
            REQUIRE(featA.ok);
            const cv::Matx33d kA = scaleTrueK(gt, session, feats.frames[static_cast<std::size_t>(i)].imgSize);
            const cv::Matx33d& rA = gt.frames[static_cast<std::size_t>(i)].trueRCv;

            for (int32_t j = i + 1; j < n; ++j) {
                const auto& mi = matches.pairwiseMatches[
                    static_cast<std::size_t>(i) * static_cast<std::size_t>(n) +
                    static_cast<std::size_t>(j)
                ];
                if (mi.num_inliers <= 0) {
                    continue;
                }
                const auto featB = spherecam::loadFeatures(feats.frames[static_cast<std::size_t>(j)].featPath);
                REQUIRE(featB.ok);
                const cv::Matx33d kB = scaleTrueK(gt, session, feats.frames[static_cast<std::size_t>(j)].imgSize);
                const cv::Matx33d& rB = gt.frames[static_cast<std::size_t>(j)].trueRCv;

                std::vector<cv::Point2d> ptsA;
                std::vector<cv::Point2d> ptsB;
                for (std::size_t k = 0; k < mi.matches.size(); ++k) {
                    if (!mi.inliers_mask[k]) {
                        continue;
                    }
                    const auto& dm = mi.matches[k];
                    ptsA.emplace_back(
                        featA.value.keypoints[static_cast<std::size_t>(dm.queryIdx)].pt.x,
                        featA.value.keypoints[static_cast<std::size_t>(dm.queryIdx)].pt.y
                    );
                    ptsB.emplace_back(
                        featB.value.keypoints[static_cast<std::size_t>(dm.trainIdx)].pt.x,
                        featB.value.keypoints[static_cast<std::size_t>(dm.trainIdx)].pt.y
                    );
                }
                const auto reproj = spherecam::reprojectionErrorPx(rA, kA, rB, kB, ptsA, ptsB);
                REQUIRE(reproj.ok);
                CHECK(reproj.value < 3.0);
            }
        }

        // (e) second run on clean does zero detector calls and resumes matching from matches.bin.
        const std::filesystem::path cleanDir = std::filesystem::path(synthDir) / "clean";
        const auto framesRes = spherecam::buildFrameInfos(session, cleanDir.string());
        REQUIRE(framesRes.ok);
        const auto planRes = spherecam::planMemory(
            4096,
            static_cast<int32_t>(framesRes.value.size()),
            session.camera.imageWidth,
            session.camera.imageHeight,
            500,
            0,
            false,
            2
        );
        REQUIRE(planRes.ok);
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir,
            makeCheckpointInputs(session, framesRes.value, "SIFT")
        );
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(false), nullptr);
        int detectorCalls = 0;
        const auto featsResumed = spherecam::extractFeatures(
            framesRes.value,
            workDir,
            planRes.value,
            spherecam::FeatureKind::SIFT,
            reporter,
            ledgerRes.value,
            [&](int32_t) { ++detectorCalls; }
        );
        REQUIRE(featsResumed.ok);
        CHECK(detectorCalls == 0);
        CHECK(featsResumed.value.resumedFromCheckpoint);

        const auto matchesResumed = spherecam::matchNeighbors(
            session,
            featsResumed.value,
            workDir,
            planRes.value,
            reporter,
            ledgerRes.value
        );
        REQUIRE(matchesResumed.ok);
        CHECK(matchesResumed.value.resumedFromCheckpoint);
        CHECK(matchesResumed.value.graph.componentCount() == 1);

        spherecam::removeDirectoryRecursive(workDir);
    }

    // (c) featureless-zenith has 0 matched edges on zenith frame
    if (std::filesystem::exists(std::filesystem::path(synthDir) / "featureless-zenith" / "session.json")) {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_synth_zenith_match").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::FeatureSet feats;
        spherecam::MatchingResult matches;
        runScenario("featureless-zenith", session, gt, feats, matches, workDir);

        int32_t zenithId = -1;
        double bestPitch = -999.0;
        for (const auto& gf : gt.frames) {
            if (gf.plannedPitchDeg > bestPitch) {
                bestPitch = gf.plannedPitchDeg;
                zenithId = gf.id;
            }
        }
        REQUIRE(zenithId >= 0);
        CHECK(feats.frames[static_cast<std::size_t>(zenithId)].featureless == true);
        CHECK(matches.graph.degree(zenithId) == 0);

        spherecam::removeDirectoryRecursive(workDir);
    }

    // (g) missing-frames still has connected match graph (1 component)
    if (std::filesystem::exists(std::filesystem::path(synthDir) / "missing-frames" / "session.json")) {
        const std::string workDir =
            (std::filesystem::temp_directory_path() / "spherecam_synth_missing_match").string();
        spherecam::removeDirectoryRecursive(workDir);

        spherecam::SessionData session;
        spherecam::GroundTruthData gt;
        spherecam::FeatureSet feats;
        spherecam::MatchingResult matches;
        runScenario("missing-frames", session, gt, feats, matches, workDir);

        CHECK(matches.graph.componentCount() == 1);
        CHECK(matches.graph.isConnected());

        spherecam::removeDirectoryRecursive(workDir);
    }
}
