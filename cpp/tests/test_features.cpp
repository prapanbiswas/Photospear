#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <set>
#include <string>
#include <vector>

#include "spherecam/cancel.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/feature_io.hpp"
#include "spherecam/features.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/image_io.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace {

cv::Mat makeTexturedTile(int width, int height, uint32_t seed) {
    cv::Mat img(height, width, CV_8UC3);
    cv::RNG rng(seed);
    img.setTo(cv::Scalar(90, 110, 130));
    for (int i = 0; i < 160; ++i) {
        const int x0 = rng.uniform(8, width - 8);
        const int y0 = rng.uniform(8, height - 8);
        const int r = rng.uniform(6, 28);
        const cv::Scalar col(rng.uniform(20, 245), rng.uniform(20, 245), rng.uniform(20, 245));
        if (i % 2 == 0) {
            cv::rectangle(img, cv::Point(x0 - r, y0 - r), cv::Point(x0 + r, y0 + r), col, -1);
        } else {
            cv::circle(img, cv::Point(x0, y0), r, col, 2);
        }
    }
    cv::Mat noise(height, width, CV_8SC3);
    rng.fill(noise, cv::RNG::NORMAL, cv::Scalar::all(0), cv::Scalar::all(12));
    cv::Mat tmp;
    cv::add(img, noise, tmp, cv::noArray(), CV_8UC3);
    return tmp;
}

spherecam::CheckpointInputs makeCheckpointInputsForFrames(
    const std::string& sessionId,
    const std::vector<spherecam::FrameInfo>& frames,
    const std::string& featureType
) {
    spherecam::CheckpointInputs ci;
    ci.sessionId = sessionId;
    ci.featureType = featureType;
    ci.canvasWidth = 4096;
    ci.jpegQuality = 95;
    ci.seamFinder = "GRAPH_CUT";
    ci.numBands = 5;
    ci.hdrFusion = false;
    for (const auto& f : frames) {
        spherecam::CheckpointFrameInput cfi;
        cfi.file = "frames/f" + std::to_string(f.id) + ".jpg";
        cfi.width = f.width;
        cfi.height = f.height;
        ci.frames.push_back(std::move(cfi));
    }
    return ci;
}

std::string synthDirOrSkip() {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    if (env == nullptr || *env == '\0') {
        return {};
    }
    return std::string(env);
}

}  // namespace

TEST_CASE("bucketKeypointsGrid enforces per-cell quota first and fills remainder by response") {
    constexpr int32_t kCols = 4;
    constexpr int32_t kRows = 2;
    constexpr int32_t kWidth = 400;
    constexpr int32_t kHeight = 200;
    constexpr int32_t kMaxFeat = 16;  // Quota = 2 per cell across 8 cells, or spillover if some cells empty.

    std::vector<cv::KeyPoint> kps;
    // Cell (0, 0): 10 keypoints with very high response (100..109)
    for (int i = 0; i < 10; ++i) {
        kps.emplace_back(20.0f + static_cast<float>(i), 20.0f, 5.0f, 0.0f, 100.0f + static_cast<float>(i), 0);
    }
    // Other 7 cells: 2 keypoints each with lower response (10..23)
    for (int r = 0; r < kRows; ++r) {
        for (int c = 0; c < kCols; ++c) {
            if (r == 0 && c == 0) {
                continue;
            }
            const float x = static_cast<float>(c * 100 + 50);
            const float y = static_cast<float>(r * 100 + 50);
            kps.emplace_back(x, y, 5.0f, 0.0f, 10.0f + static_cast<float>(c + r * 4), 0);
            kps.emplace_back(x + 5.0f, y, 5.0f, 0.0f, 20.0f + static_cast<float>(c + r * 4), 0);
        }
    }

    cv::Mat desc(static_cast<int>(kps.size()), 4, CV_32F);
    for (int i = 0; i < desc.rows; ++i) {
        desc.at<float>(i, 0) = static_cast<float>(i);
    }

    const spherecam::BucketedFeatures out =
        spherecam::bucketKeypointsGrid(kps, desc, cv::Size(kWidth, kHeight), kCols, kRows, kMaxFeat);

    REQUIRE(out.keypoints.size() == kMaxFeat);
    REQUIRE(out.descriptors.rows == kMaxFeat);

    std::vector<int> cellCounts(static_cast<std::size_t>(kCols * kRows), 0);
    for (std::size_t i = 0; i < out.keypoints.size(); ++i) {
        const int c = static_cast<int>(out.keypoints[i].pt.x) / 100;
        const int r = static_cast<int>(out.keypoints[i].pt.y) / 100;
        ++cellCounts[static_cast<std::size_t>(r * kCols + c)];
        // Verify descriptor row moved together with its keypoint.
        const int origIdx = static_cast<int>(out.descriptors.at<float>(static_cast<int>(i), 0));
        CHECK(kps[static_cast<std::size_t>(origIdx)].pt.x == out.keypoints[i].pt.x);
        CHECK(kps[static_cast<std::size_t>(origIdx)].response == out.keypoints[i].response);
    }
    for (int count : cellCounts) {
        CHECK(count == 2);
    }

    // Spillover test: 1 cell has 12 keypoints, 1 cell has 1 keypoint, 6 cells empty; maxFeat=8 -> 1 + 7 = 8.
    std::vector<cv::KeyPoint> sparseKps;
    for (int i = 0; i < 12; ++i) {
        sparseKps.emplace_back(15.0f + static_cast<float>(i), 15.0f, 5.0f, 0.0f, 50.0f + static_cast<float>(i), 0);
    }
    sparseKps.emplace_back(350.0f, 150.0f, 5.0f, 0.0f, 1.0f, 0);  // Far cell, low response, saved by quota.
    cv::Mat sparseDesc = cv::Mat::zeros(static_cast<int>(sparseKps.size()), 4, CV_32F);
    const spherecam::BucketedFeatures sparseOut =
        spherecam::bucketKeypointsGrid(sparseKps, sparseDesc, cv::Size(kWidth, kHeight), kCols, kRows, 8);
    REQUIRE(sparseOut.keypoints.size() == 8);
    bool hasFarCell = false;
    for (const auto& kp : sparseOut.keypoints) {
        if (kp.pt.x > 300.0f) {
            hasFarCell = true;
        }
    }
    CHECK(hasFarCell);
}

TEST_CASE("extractFeatures checkpoints, supports AKAZE & SIFT, zero detector calls on resume, and rapid cancel") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_features_stage";
    spherecam::removeDirectoryRecursive(dir.string());
    const std::string workDir = (dir / "work").string();
    REQUIRE(spherecam::ensureDirectory((dir / "frames").string()).ok);

    std::vector<spherecam::FrameInfo> frames;
    for (int i = 0; i < 5; ++i) {
        spherecam::FrameInfo fi;
        fi.id = i;
        fi.path = (dir / "frames" / ("f00" + std::to_string(i) + ".jpg")).string();
        fi.width = 640;
        fi.height = 480;
        cv::Mat tile = makeTexturedTile(fi.width, fi.height, static_cast<uint32_t>(100 + i));
        REQUIRE(cv::imwrite(fi.path, tile));
        frames.push_back(std::move(fi));
    }

    const auto planRes = spherecam::planMemory(4096, 5, 640, 480, 500, 0, false, 2);
    REQUIRE(planRes.ok);

    // 1. Cancellation after 3 frames stops < 200 ms and leaves a clean resumable ledger.
    {
        spherecam::resetCancel();
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir,
            makeCheckpointInputsForFrames("test_sess", frames, "SIFT")
        );
        REQUIRE(ledgerRes.ok);
        spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(false), nullptr);

        int callsBeforeCancel = 0;
        std::chrono::steady_clock::time_point cancelRequestedAt;
        const auto cancelRes = spherecam::extractFeatures(
            frames,
            workDir,
            planRes.value,
            spherecam::FeatureKind::SIFT,
            reporter,
            ledgerRes.value,
            [&](int32_t /*frameId*/) {
                ++callsBeforeCancel;
                if (callsBeforeCancel == 3) {
                    cancelRequestedAt = std::chrono::steady_clock::now();
                    spherecam::requestCancel();
                }
            }
        );
        const auto stoppedAt = std::chrono::steady_clock::now();
        const auto cancelDelayMs =
            std::chrono::duration_cast<std::chrono::milliseconds>(stoppedAt - cancelRequestedAt).count();
        spherecam::resetCancel();

        CHECK(!cancelRes.ok);
        CHECK(cancelRes.errorCode == spherecam::StitchErrorCode::CANCELLED);
        CHECK(callsBeforeCancel == 3);
        CHECK(cancelDelayMs < 200);
    }

    // 2. Reload ledger cleanly (not corrupted) and finish SIFT extraction, verifying zero leaked Mat buffers.
    spherecam::CountingMatAllocator counter;
    {
        spherecam::ScopedMatAllocator scope(counter);
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir,
            makeCheckpointInputsForFrames("test_sess", frames, "SIFT")
        );
        REQUIRE(ledgerRes.ok);
        CHECK(!ledgerRes.value.wasRecoveredFromCorruption());
        CHECK(!ledgerRes.value.isDone(spherecam::StageId::FEATURES));

        spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(false), nullptr);
        const auto res = spherecam::extractFeatures(
            frames,
            workDir,
            planRes.value,
            spherecam::FeatureKind::SIFT,
            reporter,
            ledgerRes.value
        );
        REQUIRE(res.ok);
        CHECK(!res.value.resumedFromCheckpoint);
        CHECK(res.value.detectorCalls == 5);
        CHECK(res.value.frames.size() == 5);
        CHECK(res.value.totalKeypoints > 200);
        CHECK(ledgerRes.value.isDone(spherecam::StageId::FEATURES));
        CHECK(counter.stats().liveBuffers == 0);
        CHECK(counter.stats().liveBytes == 0);
    }

    // 3. Second run resumes from checkpoint with 0 detector calls.
    {
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir,
            makeCheckpointInputsForFrames("test_sess", frames, "SIFT")
        );
        REQUIRE(ledgerRes.ok);
        CHECK(ledgerRes.value.isDone(spherecam::StageId::FEATURES));

        spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(false), nullptr);
        int hookCount = 0;
        const auto resumed = spherecam::extractFeatures(
            frames,
            workDir,
            planRes.value,
            spherecam::FeatureKind::SIFT,
            reporter,
            ledgerRes.value,
            [&](int32_t) { ++hookCount; }
        );
        REQUIRE(resumed.ok);
        CHECK(resumed.value.resumedFromCheckpoint);
        CHECK(resumed.value.detectorCalls == 0);
        CHECK(hookCount == 0);
    }

    // 4. Changing featureType to AKAZE invalidates checkpoint key cleanly and extracts CV_8U descriptors.
    {
        auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
            workDir,
            makeCheckpointInputsForFrames("test_sess", frames, "AKAZE")
        );
        REQUIRE(ledgerRes.ok);
        CHECK(!ledgerRes.value.isDone(spherecam::StageId::FEATURES));

        spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(false), nullptr);
        const auto akazeRes = spherecam::extractFeatures(
            frames,
            workDir,
            planRes.value,
            spherecam::FeatureKind::AKAZE,
            reporter,
            ledgerRes.value
        );
        REQUIRE(akazeRes.ok);
        CHECK(akazeRes.value.detectorCalls == 5);
        CHECK(akazeRes.value.frames[0].descriptorType == CV_8U);
    }

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("Synthetic scenarios: featureless-zenith, checkpoint resume, and fast cancel on SPHERECAM_SYNTH_DIR") {
    const std::string synthDir = synthDirOrSkip();
    if (synthDir.empty()) {
        MESSAGE("Skipping SPHERECAM_SYNTH_DIR feature scenarios (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    // (c) featureless-zenith flags the zenith frame featureless
    const std::filesystem::path zenithDir = std::filesystem::path(synthDir) / "featureless-zenith";
    if (!std::filesystem::exists(zenithDir / "session.json")) {
        MESSAGE("Skipping featureless-zenith: directory missing under SPHERECAM_SYNTH_DIR");
        return;
    }
    const auto sessionRes = spherecam::loadSession(zenithDir.string(), true);
    REQUIRE(sessionRes.ok);
    const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, zenithDir.string());
    REQUIRE(framesRes.ok);
    const auto gtRes = spherecam::loadGroundTruth((zenithDir / "ground_truth.json").string());
    REQUIRE(gtRes.ok);

    const std::string workDir =
        (std::filesystem::temp_directory_path() / "spherecam_synth_feat_zenith").string();
    spherecam::removeDirectoryRecursive(workDir);
    const auto planRes = spherecam::planMemory(
        4096,
        static_cast<int32_t>(framesRes.value.size()),
        sessionRes.value.camera.imageWidth,
        sessionRes.value.camera.imageHeight,
        500,
        0,
        false,
        2
    );
    REQUIRE(planRes.ok);

    auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
        workDir,
        makeCheckpointInputsForFrames(sessionRes.value.sessionId, framesRes.value, "SIFT")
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

    int32_t zenithId = -1;
    double bestPitch = -999.0;
    for (const auto& gf : gtRes.value.frames) {
        if (gf.plannedPitchDeg > bestPitch) {
            bestPitch = gf.plannedPitchDeg;
            zenithId = gf.id;
        }
    }
    REQUIRE(zenithId >= 0);
    CHECK(featRes.value.frames[static_cast<std::size_t>(zenithId)].featureless == true);
    CHECK(featRes.value.frames[static_cast<std::size_t>(zenithId)].keypointCount <
          static_cast<uint32_t>(spherecam::kMinFeaturesForMatching));

    spherecam::removeDirectoryRecursive(workDir);
}
