#include <doctest/doctest.h>

#include <filesystem>
#include <fstream>
#include <string>

#include "spherecam/checkpoint.hpp"
#include "spherecam/util.hpp"

namespace {

spherecam::CheckpointInputs sampleInputs() {
    spherecam::CheckpointInputs in;
    in.sessionId = "s_ckpt";
    in.frames = {
        {"frames/f000.jpg", 4000, 3000, {}},
        {"frames/f001.jpg", 4000, 3000, {}},
        {"frames/f002.jpg", 4000, 3000, {}},
    };
    in.featureType = "SIFT";
    in.canvasWidth = 8192;
    in.jpegQuality = 98;
    in.seamFinder = "GRAPH_CUT";
    in.numBands = 4;
    in.hdrFusion = false;
    return in;
}

}  // namespace

TEST_CASE("computeStageKeys is pure deterministic and tracks exact dependencies") {
    const auto base = spherecam::computeStageKeys(sampleInputs());
    const auto again = spherecam::computeStageKeys(sampleInputs());
    CHECK(base == again);

    // Changing degradeLevel 1->2 switches seamFinder (GRAPH_CUT->VORONOI) and bands (4->3):
    // PREFLIGHT..ALIGNMENT remain identical; SEAMS and BLEND (and ENCODE/FINALIZE) change.
    auto deg2 = sampleInputs();
    deg2.seamFinder = "VORONOI";
    deg2.numBands = 3;
    const auto deg2Keys = spherecam::computeStageKeys(deg2);
    CHECK(deg2Keys[0] == base[0]);
    CHECK(deg2Keys[1] == base[1]);
    CHECK(deg2Keys[2] == base[2]);
    CHECK(deg2Keys[3] == base[3]);
    CHECK(deg2Keys[4] == base[4]);
    CHECK(deg2Keys[5] != base[5]);
    CHECK(deg2Keys[6] != base[6]);

    // Changing featureType invalidates FEATURES and everything after it.
    auto akaze = sampleInputs();
    akaze.featureType = "AKAZE";
    const auto akazeKeys = spherecam::computeStageKeys(akaze);
    CHECK(akazeKeys[0] == base[0]);
    CHECK(akazeKeys[1] == base[1]);
    CHECK(akazeKeys[2] != base[2]);
    CHECK(akazeKeys[3] != base[3]);
    CHECK(akazeKeys[4] != base[4]);
    CHECK(akazeKeys[5] != base[5]);
}

TEST_CASE("CheckpointLedger resume skips finished stages and handles degradeLevel and featureType changes") {
    const auto workDir = std::filesystem::temp_directory_path() / "spherecam_test_checkpoint";
    spherecam::removeDirectoryRecursive(workDir.string());

    const auto inputs1 = sampleInputs();
    {
        auto res = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), inputs1);
        REQUIRE(res.ok);
        auto& ledger = res.value;
        CHECK_FALSE(ledger.wasRecoveredFromCorruption());
        REQUIRE(ledger.markDone(spherecam::StageId::PREFLIGHT).ok);
        REQUIRE(ledger.markDone(spherecam::StageId::HDR_FUSE).ok);
        REQUIRE(ledger.markDone(spherecam::StageId::FEATURES).ok);
        REQUIRE(ledger.markDone(spherecam::StageId::MATCHING).ok);
        REQUIRE(ledger.markDone(spherecam::StageId::ALIGNMENT).ok);
        REQUIRE(ledger.markDone(spherecam::StageId::SEAMS).ok);
    }

    // Exact resume keeps all 6 finished stages marked DONE.
    {
        auto res = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), inputs1);
        REQUIRE(res.ok);
        CHECK(res.value.isDone(spherecam::StageId::PREFLIGHT));
        CHECK(res.value.isDone(spherecam::StageId::ALIGNMENT));
        CHECK(res.value.isDone(spherecam::StageId::SEAMS));
        CHECK_FALSE(res.value.isDone(spherecam::StageId::BLEND));
    }

    // degradeLevel 1 -> 2 invalidates SEAMS/BLEND only; PREFLIGHT..ALIGNMENT stay DONE.
    auto inputsDeg2 = inputs1;
    inputsDeg2.seamFinder = "VORONOI";
    inputsDeg2.numBands = 3;
    {
        auto res = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), inputsDeg2);
        REQUIRE(res.ok);
        CHECK(res.value.isDone(spherecam::StageId::PREFLIGHT));
        CHECK(res.value.isDone(spherecam::StageId::FEATURES));
        CHECK(res.value.isDone(spherecam::StageId::MATCHING));
        CHECK(res.value.isDone(spherecam::StageId::ALIGNMENT));
        CHECK_FALSE(res.value.isDone(spherecam::StageId::SEAMS));
        CHECK_FALSE(res.value.isDone(spherecam::StageId::BLEND));
    }

    // Changing featureType invalidates everything from FEATURES onward while keeping PREFLIGHT/HDR_FUSE.
    auto inputsAkaze = inputs1;
    inputsAkaze.featureType = "AKAZE";
    {
        auto res = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), inputsAkaze);
        REQUIRE(res.ok);
        CHECK(res.value.isDone(spherecam::StageId::PREFLIGHT));
        CHECK(res.value.isDone(spherecam::StageId::HDR_FUSE));
        CHECK_FALSE(res.value.isDone(spherecam::StageId::FEATURES));
        CHECK_FALSE(res.value.isDone(spherecam::StageId::MATCHING));
        CHECK_FALSE(res.value.isDone(spherecam::StageId::ALIGNMENT));
        CHECK_FALSE(res.value.isDone(spherecam::StageId::SEAMS));
    }

    // invalidateFrom resets that stage and all later stages on disk.
    {
        auto res = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), inputs1);
        REQUIRE(res.ok);
        REQUIRE(res.value.invalidateFrom(spherecam::StageId::MATCHING).ok);
        auto reload = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), inputs1);
        REQUIRE(reload.ok);
        CHECK(reload.value.isDone(spherecam::StageId::FEATURES));
        CHECK_FALSE(reload.value.isDone(spherecam::StageId::MATCHING));
        CHECK_FALSE(reload.value.isDone(spherecam::StageId::ALIGNMENT));
    }

    spherecam::removeDirectoryRecursive(workDir.string());
}

TEST_CASE("CheckpointLedger wipes work directory cleanly on corrupt stage.json") {
    const auto workDir = std::filesystem::temp_directory_path() / "spherecam_test_checkpoint_corrupt";
    spherecam::removeDirectoryRecursive(workDir.string());
    REQUIRE(spherecam::ensureDirectory((workDir / "features").string()).ok);

    {
        std::ofstream scratch(workDir / "features" / "f000.feat");
        scratch << "stale";
        std::ofstream badStage(workDir / "stage.json");
        badStage << "{not valid json!!";
    }
    REQUIRE(std::filesystem::exists(workDir / "features" / "f000.feat"));

    const auto res = spherecam::CheckpointLedger::loadOrRecover(workDir.string(), sampleInputs());
    REQUIRE(res.ok);
    CHECK(res.value.wasRecoveredFromCorruption());
    CHECK_FALSE(std::filesystem::exists(workDir / "features" / "f000.feat"));
    CHECK_FALSE(res.value.isDone(spherecam::StageId::PREFLIGHT));

    spherecam::removeDirectoryRecursive(workDir.string());
}
