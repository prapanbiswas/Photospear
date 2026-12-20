#include <doctest/doctest.h>

#include <string>
#include <utility>
#include <vector>

#include <nlohmann/json.hpp>

#include "spherecam/api.hpp"
#include "spherecam/cancel.hpp"
#include "spherecam/log.hpp"

TEST_CASE("StitchErrorCode numeric values match CONTRACT jni_api") {
    CHECK(static_cast<int>(spherecam::StitchErrorCode::OK) == 0);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::CANCELLED) == 1);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::INVALID_REQUEST) == 2);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::IO_ERROR) == 3);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::NO_SPACE) == 4);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::BUDGET_INFEASIBLE) == 5);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::ALIGNMENT_FAILED) == 6);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::OUT_OF_MEMORY) == 7);
    CHECK(static_cast<int>(spherecam::StitchErrorCode::INTERNAL_ERROR) == 8);
}

TEST_CASE("cancel flag sets and resets cleanly") {
    spherecam::resetCancel();
    CHECK_FALSE(spherecam::isCancelled());

    spherecam::requestCancel();
    CHECK(spherecam::isCancelled());

    spherecam::resetCancel();
    CHECK_FALSE(spherecam::isCancelled());
}

TEST_CASE("nativeVersionString includes expected engine and library pins") {
    const std::string ver = spherecam::nativeVersionString();
    CHECK(ver.find("spherecam-native 1.0.0") != std::string::npos);
    CHECK(ver.find("libjpeg-turbo 3.2.0") != std::string::npos);
}

TEST_CASE("runSelfTestJson reports expected nonfree and OpenCV component probes") {
    const std::string raw = spherecam::runSelfTestJson("host");
    const auto doc = nlohmann::json::parse(raw);

    CHECK(doc.at("abi").get<std::string>() == "host");
    CHECK(doc.at("nonfree").get<bool>() == false);
    CHECK(doc.at("hasSift").get<bool>() == true);
    CHECK(doc.at("hasAkaze").get<bool>() == true);
    CHECK(doc.at("hasMertens").get<bool>() == true);
    CHECK(doc.at("hasDetailStitching").get<bool>() == true);
    CHECK(doc.at("jpegTurbo").get<std::string>() == "3.2.0");
    CHECK(doc.at("pageSize").get<int64_t>() >= 4096);
}

TEST_CASE("runStitchPipeline validates request and returns INTERNAL_ERROR until pipeline steps") {
    std::vector<std::pair<spherecam::LogLevel, std::string>> logs;
    spherecam::ScopedLogSink sink([&logs](spherecam::LogLevel level, const std::string& msg) {
        logs.emplace_back(level, msg);
    });

    CHECK(spherecam::runStitchPipeline("{}") == spherecam::StitchErrorCode::INVALID_REQUEST);

    const nlohmann::json valid = {
        {"schemaVersion", 1},
        {"sessionDir", "/tmp/spherecam/s1"},
        {"outputJpegPath", "/tmp/spherecam/s1/out/pano.jpg"},
        {"viewerProxyPath", "/tmp/spherecam/s1/out/pano_view.jpg"},
        {"thumbPath", "/tmp/spherecam/s1/out/pano_thumb.jpg"},
        {"reportPath", "/tmp/spherecam/s1/stitch_report.json"},
        {"canvasWidth", 4096},
        {"jpegQuality", 95},
        {"featureType", "SIFT"},
        {"memoryBudgetMb", 600},
        {"maxThreads", 4},
        {"degradeLevel", 0},
        {"hdrFusion", false},
        {"software", "SphereCam 1.0.0"},
        {"exif", nullptr},
        {"poseHeadingDeg", nullptr},
    };
    logs.clear();
    CHECK(spherecam::runStitchPipeline(valid.dump()) == spherecam::StitchErrorCode::INTERNAL_ERROR);
    REQUIRE_FALSE(logs.empty());
    CHECK(logs.back().second == "pipeline not built yet");
}
