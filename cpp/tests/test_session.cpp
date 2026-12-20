#include <doctest/doctest.h>

#include <cmath>
#include <filesystem>
#include <fstream>
#include <string>

#include <nlohmann/json.hpp>

#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

#ifndef SPHERECAM_TEST_DATA_DIR
#define SPHERECAM_TEST_DATA_DIR "tests/data"
#endif

namespace {

std::string loadFixture28() {
    const auto path = std::filesystem::path(SPHERECAM_TEST_DATA_DIR) / "session_28.json";
    const auto res = spherecam::readFileString(path.string());
    REQUIRE(res.ok);
    return res.value;
}

}  // namespace

TEST_CASE("parseSessionJson parses 28-frame fixture and ignores unknown fields") {
    auto doc = nlohmann::json::parse(loadFixture28());
    doc["futureTopLevelField"] = 42;
    doc["frames"][0]["futureFrameField"] = "ignored";

    const auto res = spherecam::parseSessionJson(doc.dump(), "/tmp/nonexistent", false);
    REQUIRE(res.ok);
    CHECK(res.errorCode == spherecam::StitchErrorCode::OK);
    CHECK(res.value.sessionId == "20261122T101530Z_fix28a");
    CHECK(res.value.camera.imageWidth == 4000);
    CHECK(res.value.camera.imageHeight == 3000);
    CHECK(res.value.camera.sensorOrientation == 90);
    CHECK(res.value.camera.fxPx == doctest::Approx(3080.0));
    CHECK(res.value.camera.fyPx == doctest::Approx(3080.0));
    CHECK(res.value.imu.worldFrame == "GAME");
    CHECK(res.value.imu.gyroTrustworthy == true);
    CHECK(res.value.frames.size() == 28);

    for (std::size_t i = 0; i < res.value.frames.size(); ++i) {
        const auto& f = res.value.frames[i];
        CHECK(f.id == static_cast<int32_t>(i));
        const double norm = std::sqrt(
            f.quat.w * f.quat.w +
            f.quat.x * f.quat.x +
            f.quat.y * f.quat.y +
            f.quat.z * f.quat.z
        );
        CHECK(norm == doctest::Approx(1.0).epsilon(1e-6));
    }
}

TEST_CASE("parseSessionJson normalizes non-unit quaternions and verifies files when requested") {
    auto doc = nlohmann::json::parse(loadFixture28());
    doc["frames"][0]["quat"] = {{"w", 3.0}, {"x", 4.0}, {"y", 0.0}, {"z", 0.0}};

    const auto tempRoot = std::filesystem::temp_directory_path() / "spherecam_test_session_files";
    spherecam::removeDirectoryRecursive(tempRoot.string());
    REQUIRE(spherecam::ensureDirectory((tempRoot / "frames").string()).ok);

    // Without files present, verifyFilesExist=true fails with IO_ERROR.
    const auto missingRes = spherecam::parseSessionJson(doc.dump(), tempRoot.string(), true);
    CHECK_FALSE(missingRes.ok);
    CHECK(missingRes.errorCode == spherecam::StitchErrorCode::IO_ERROR);

    for (const auto& f : doc["frames"]) {
        const auto p = tempRoot / f.at("file").get<std::string>();
        std::ofstream ofs(p, std::ios::binary);
        ofs << "dummy";
    }
    REQUIRE(spherecam::writeFileAtomic((tempRoot / "session.json").string(), doc.dump()).ok);

    const auto loaded = spherecam::loadSession(tempRoot.string(), true);
    REQUIRE(loaded.ok);
    CHECK(loaded.value.frames[0].quat.w == doctest::Approx(0.6));
    CHECK(loaded.value.frames[0].quat.x == doctest::Approx(0.8));

    spherecam::removeDirectoryRecursive(tempRoot.string());
}

TEST_CASE("parseSessionJson rejects invalid frame count, ids, intrinsics, neighbors, and paths") {
    {
        auto doc = nlohmann::json::parse(loadFixture28());
        doc["frames"] = nlohmann::json::array({doc["frames"][0], doc["frames"][1]});
        const auto res = spherecam::parseSessionJson(doc.dump(), "/tmp", false);
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = nlohmann::json::parse(loadFixture28());
        doc["frames"][3]["id"] = 99;
        const auto res = spherecam::parseSessionJson(doc.dump(), "/tmp", false);
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = nlohmann::json::parse(loadFixture28());
        doc["frames"][0]["quat"] = {{"w", 0.0}, {"x", 0.0}, {"y", 0.0}, {"z", 0.0}};
        const auto res = spherecam::parseSessionJson(doc.dump(), "/tmp", false);
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = nlohmann::json::parse(loadFixture28());
        doc["camera"]["fxPx"] = -1.0;
        const auto res = spherecam::parseSessionJson(doc.dump(), "/tmp", false);
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = nlohmann::json::parse(loadFixture28());
        doc["frames"][0]["neighbors"] = {{{"id", 28}, {"overlap", 0.25}}};
        const auto res = spherecam::parseSessionJson(doc.dump(), "/tmp", false);
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = nlohmann::json::parse(loadFixture28());
        doc["frames"][0]["file"] = "../escape.jpg";
        const auto res = spherecam::parseSessionJson(doc.dump(), "/tmp", false);
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
}
