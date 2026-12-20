#include <doctest/doctest.h>

#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

#include "spherecam/util.hpp"
#include "spherecam/xmp.hpp"

namespace {

std::string findGoldenGpanoXmpPath() {
    std::vector<std::filesystem::path> candidates;
#ifdef SPHERECAM_TEST_DATA_DIR
    candidates.push_back(std::filesystem::path(SPHERECAM_TEST_DATA_DIR) / "../../../tools/golden/gpano.xmp");
#endif
    candidates.push_back(std::filesystem::path("tools/golden/gpano.xmp"));
    candidates.push_back(std::filesystem::path("../tools/golden/gpano.xmp"));
    candidates.push_back(std::filesystem::path("../../tools/golden/gpano.xmp"));

    std::error_code ec;
    for (const auto& c : candidates) {
        if (std::filesystem::exists(c, ec)) {
            return c.string();
        }
    }
    return {};
}

}  // namespace

TEST_CASE("GPano XMP packet matches shared golden file byte-for-byte") {
    const std::string goldenPath = findGoldenGpanoXmpPath();
    REQUIRE_MESSAGE(!goldenPath.empty(), "tools/golden/gpano.xmp not found");
    const auto goldenRes = spherecam::readFileString(goldenPath);
    REQUIRE(goldenRes.ok);

    spherecam::GpanoXmpParams params;
    params.canvasWidth = 8192;
    params.canvasHeight = 4096;
    params.software = "SphereCam 1.0.0";
    params.sourcePhotosCount = 24;
    params.poseHeadingDeg = 123.5;

    const auto xmpRes = spherecam::buildGpanoXmpPacket(params);
    REQUIRE(xmpRes.ok);
    CHECK(xmpRes.value == goldenRes.value);

    const auto app1Res = spherecam::buildGpanoXmpApp1Payload(params);
    REQUIRE(app1Res.ok);
    CHECK(app1Res.value.size() <= spherecam::kMaxXmpApp1PayloadBytes);

    // Embed into a synthetic JPEG prefix and parse back via scanner.
    std::vector<uint8_t> jpegPrefix;
    jpegPrefix.push_back(0xFF);
    jpegPrefix.push_back(0xD8);
    jpegPrefix.push_back(0xFF);
    jpegPrefix.push_back(0xE1);
    const std::size_t segLen = app1Res.value.size() + 2;
    jpegPrefix.push_back(static_cast<uint8_t>((segLen >> 8) & 0xFF));
    jpegPrefix.push_back(static_cast<uint8_t>(segLen & 0xFF));
    jpegPrefix.insert(jpegPrefix.end(), app1Res.value.begin(), app1Res.value.end());
    jpegPrefix.push_back(0xFF);
    jpegPrefix.push_back(0xDA);

    const auto parsed = spherecam::findGpanoXmpInJpegBytes(jpegPrefix.data(), jpegPrefix.size());
    REQUIRE(parsed.ok);
    CHECK(parsed.value.projectionType == "equirectangular");
    CHECK(parsed.value.usePanoramaViewer == "True");
    CHECK(parsed.value.fullPanoWidth == 8192);
    CHECK(parsed.value.fullPanoHeight == 4096);
    CHECK(parsed.value.croppedAreaWidth == 8192);
    CHECK(parsed.value.croppedAreaHeight == 4096);
    CHECK(parsed.value.croppedLeft == 0);
    CHECK(parsed.value.croppedTop == 0);
    CHECK(parsed.value.initialViewHeadingDeg == doctest::Approx(0.0));
    CHECK(parsed.value.initialViewPitchDeg == doctest::Approx(0.0));
    CHECK(parsed.value.stitchingSoftware == "SphereCam 1.0.0");
    CHECK(parsed.value.sourcePhotosCount == 24);
    REQUIRE(parsed.value.poseHeadingDeg.has_value());
    CHECK(*parsed.value.poseHeadingDeg == doctest::Approx(123.5));
}

TEST_CASE("GPano XMP omits PoseHeadingDegrees when nullopt and respects 65502-byte limit") {
    spherecam::GpanoXmpParams params;
    params.canvasWidth = 4096;
    params.canvasHeight = 2048;
    params.software = "SphereCam & <Test>";
    params.sourcePhotosCount = 12;
    params.poseHeadingDeg = std::nullopt;

    const auto pkt = spherecam::buildGpanoXmpPacket(params);
    REQUIRE(pkt.ok);
    CHECK(pkt.value.find("PoseHeadingDegrees") == std::string::npos);
    CHECK(pkt.value.find("SphereCam &amp; &lt;Test&gt;") != std::string::npos);

    // Oversized software string trims padding/software rather than exceeding 65502 bytes.
    params.software = std::string(70000, 'S');
    const auto bounded = spherecam::buildGpanoXmpApp1Payload(params);
    REQUIRE(bounded.ok);
    CHECK(bounded.value.size() <= spherecam::kMaxXmpApp1PayloadBytes);
}
