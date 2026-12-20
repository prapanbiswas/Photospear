#include <doctest/doctest.h>

#include <string>

#include <nlohmann/json.hpp>

#include "spherecam/request.hpp"

namespace {

nlohmann::json validRequestJson() {
    return {
        {"schemaVersion", 1},
        {"sessionDir", "/data/user/0/app.spherecam/files/sessions/s1"},
        {"outputJpegPath", "/data/user/0/app.spherecam/files/sessions/s1/out/pano.jpg"},
        {"viewerProxyPath", "/data/user/0/app.spherecam/files/sessions/s1/out/pano_view.jpg"},
        {"thumbPath", "/data/user/0/app.spherecam/files/sessions/s1/out/pano_thumb.jpg"},
        {"reportPath", "/data/user/0/app.spherecam/files/sessions/s1/stitch_report.json"},
        {"canvasWidth", 8192},
        {"jpegQuality", 98},
        {"featureType", "SIFT"},
        {"memoryBudgetMb", 600},
        {"maxThreads", 4},
        {"degradeLevel", 0},
        {"hdrFusion", false},
        {"software", "SphereCam 1.0.0"},
        {"exif",
         {
             {"make", "Xiaomi"},
             {"model", "23049PCD8G"},
             {"dateTimeOriginal", "2026:11:22 10:15:30"},
             {"gps", nullptr},
         }},
        {"poseHeadingDeg", nullptr},
    };
}

}  // namespace

TEST_CASE("parseRequest accepts valid schemaVersion 1 payload") {
    const auto res = spherecam::parseRequest(validRequestJson().dump());
    REQUIRE(res.ok);
    CHECK(res.errorCode == spherecam::StitchErrorCode::OK);
    CHECK(res.value.schemaVersion == 1);
    CHECK(res.value.sessionDir == "/data/user/0/app.spherecam/files/sessions/s1");
    CHECK(res.value.canvasWidth == 8192);
    CHECK(res.value.canvasHeight == 4096);
    CHECK(res.value.jpegQuality == 98);
    CHECK(res.value.featureType == "SIFT");
    CHECK(res.value.memoryBudgetMb == 600);
    CHECK(res.value.maxThreads == 4);
    CHECK(res.value.degradeLevel == 0);
    CHECK(res.value.hdrFusion == false);
    CHECK(res.value.software == "SphereCam 1.0.0");
    REQUIRE(res.value.exif.make.has_value());
    CHECK(*res.value.exif.make == "Xiaomi");
    CHECK_FALSE(res.value.exif.gps.has_value());
    CHECK_FALSE(res.value.poseHeadingDeg.has_value());
}

TEST_CASE("parseRequest parses optional gps and poseHeadingDeg and AKAZE") {
    auto doc = validRequestJson();
    doc["featureType"] = "AKAZE";
    doc["canvasWidth"] = 4096;
    doc["hdrFusion"] = true;
    doc["poseHeadingDeg"] = 142.5;
    doc["exif"]["gps"] = {{"lat", 23.8}, {"lon", 90.4}, {"altM", 12.0}};

    const auto res = spherecam::parseRequest(doc.dump());
    REQUIRE(res.ok);
    CHECK(res.value.canvasWidth == 4096);
    CHECK(res.value.canvasHeight == 2048);
    CHECK(res.value.featureType == "AKAZE");
    CHECK(res.value.hdrFusion == true);
    REQUIRE(res.value.poseHeadingDeg.has_value());
    CHECK(*res.value.poseHeadingDeg == doctest::Approx(142.5));
    REQUIRE(res.value.exif.gps.has_value());
    CHECK(res.value.exif.gps->lat == doctest::Approx(23.8));
    CHECK(res.value.exif.gps->lon == doctest::Approx(90.4));
    REQUIRE(res.value.exif.gps->altM.has_value());
    CHECK(*res.value.exif.gps->altM == doctest::Approx(12.0));
}

TEST_CASE("parseRequest ignores unknown fields") {
    auto doc = validRequestJson();
    doc["futureExtensionFlag"] = true;
    doc["exif"]["lensModel"] = "24mm f/1.8";

    const auto res = spherecam::parseRequest(doc.dump());
    CHECK(res.ok);
}

TEST_CASE("parseRequest rejects odd canvasWidth and out-of-range dimensions") {
    {
        auto doc = validRequestJson();
        doc["canvasWidth"] = 4097;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
        CHECK_FALSE(res.errorMessage.empty());
    }
    {
        auto doc = validRequestJson();
        doc["canvasWidth"] = 1024;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = validRequestJson();
        doc["canvasWidth"] = 16384;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
}

TEST_CASE("parseRequest rejects missing required fields") {
    for (const char* key : {"schemaVersion", "sessionDir", "outputJpegPath", "canvasWidth",
                            "jpegQuality", "featureType", "memoryBudgetMb", "maxThreads",
                            "degradeLevel", "hdrFusion", "software"}) {
        auto doc = validRequestJson();
        doc.erase(key);
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
}

TEST_CASE("parseRequest rejects relative paths") {
    auto doc = validRequestJson();
    doc["sessionDir"] = "sessions/s1";
    const auto res = spherecam::parseRequest(doc.dump());
    CHECK_FALSE(res.ok);
    CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);

    auto doc2 = validRequestJson();
    doc2["outputJpegPath"] = "out/pano.jpg";
    const auto res2 = spherecam::parseRequest(doc2.dump());
    CHECK_FALSE(res2.ok);
    CHECK(res2.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
}

TEST_CASE("parseRequest rejects out-of-range jpegQuality") {
    {
        auto doc = validRequestJson();
        doc["jpegQuality"] = 49;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = validRequestJson();
        doc["jpegQuality"] = 101;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
}

TEST_CASE("parseRequest rejects degradeLevel outside 0..3") {
    {
        auto doc = validRequestJson();
        doc["degradeLevel"] = 4;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = validRequestJson();
        doc["degradeLevel"] = -1;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
}

TEST_CASE("parseRequest rejects bad featureType, schemaVersion, and GPS coordinates") {
    {
        auto doc = validRequestJson();
        doc["featureType"] = "SURF";
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = validRequestJson();
        doc["schemaVersion"] = 2;
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
    {
        auto doc = validRequestJson();
        doc["exif"]["gps"] = {{"lat", 91.0}, {"lon", 0.0}};
        const auto res = spherecam::parseRequest(doc.dump());
        CHECK_FALSE(res.ok);
        CHECK(res.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);
    }
}
