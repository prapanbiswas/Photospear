#include <doctest/doctest.h>

#include <cstdint>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include "spherecam/exif.hpp"
#include "spherecam/finalize.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/jpeg_writer.hpp"
#include "spherecam/proxy.hpp"
#include "spherecam/tiles.hpp"
#include "spherecam/util.hpp"
#include "spherecam/xmp.hpp"

namespace {

void createPatternTiles(const std::string& tilesDir, const spherecam::TileGridSpec& grid) {
    REQUIRE(spherecam::ensureDirectory(tilesDir).ok);
    for (const auto& t : grid.tiles) {
        std::vector<uint8_t> buf(static_cast<std::size_t>(t.core.width) * t.core.height * 3);
        for (int32_t y = 0; y < t.core.height; ++y) {
            for (int32_t x = 0; x < t.core.width; ++x) {
                const std::size_t idx = (static_cast<std::size_t>(y) * t.core.width + x) * 3;
                buf[idx + 0] = static_cast<uint8_t>((t.core.x + x) % 256);
                buf[idx + 1] = static_cast<uint8_t>((t.core.y + y) % 256);
                buf[idx + 2] = 128;
            }
        }
        const std::string path = (std::filesystem::path(tilesDir) / t.fileName).string();
        std::ofstream ofs(path, std::ios::binary);
        REQUIRE(ofs.is_open());
        ofs.write(reinterpret_cast<const char*>(buf.data()), static_cast<std::streamsize>(buf.size()));
        REQUIRE(static_cast<bool>(ofs));
    }
}

}  // namespace

TEST_CASE("chooseProxyDecodeScaleDenom never selects full resolution for 8K/12K canvases") {
    CHECK(spherecam::chooseProxyDecodeScaleDenom(2048) == 1);
    CHECK(spherecam::chooseProxyDecodeScaleDenom(4096) == 1);
    CHECK(spherecam::chooseProxyDecodeScaleDenom(8192) == 2);
    CHECK(spherecam::chooseProxyDecodeScaleDenom(12288) == 2);
}

TEST_CASE("Proxy and thumbnail generator writes exact sizes and consistent GPano XMP") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_proxy_2048";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const auto gridRes = spherecam::buildBlendTileGrid(2048, 1024, 512, 512, 4, "GRAPH_CUT", "k");
    REQUIRE(gridRes.ok);
    const std::string tilesDir = (dir / "tiles").string();
    createPatternTiles(tilesDir, gridRes.value);

    const auto exifRes = spherecam::buildExifApp1Payload({
        "SphereCam", "Ref", "SphereCam 1.0.0", "2026:11:22 10:15:30", 2048, 1024, std::nullopt
    });
    REQUIRE(exifRes.ok);
    const auto xmpRes = spherecam::buildGpanoXmpApp1Payload({
        2048, 1024, "SphereCam 1.0.0", 16, 45.0
    });
    REQUIRE(xmpRes.ok);

    const std::string panoPath = (dir / "pano.jpg").string();
    const std::string proxyPath = (dir / "pano_view.jpg").string();
    const std::string thumbPath = (dir / "pano_thumb.jpg").string();

    REQUIRE(spherecam::encodeFromTiles(
        gridRes.value, tilesDir, panoPath, 92,
        {spherecam::App1Segment{exifRes.value}, spherecam::App1Segment{xmpRes.value}}
    ).ok);

    const auto panoVerify = spherecam::verifyOutputJpeg(panoPath, 2048, 1024);
    REQUIRE(panoVerify.ok);
    CHECK(panoVerify.value.hasValidSoiEoi);
    CHECK(panoVerify.value.hasValidExif);
    CHECK(panoVerify.value.hasValidXmp);
    CHECK(panoVerify.value.exifBeforeXmp);

    const auto genRes = spherecam::generateProxyAndThumb(
        panoPath, proxyPath, thumbPath, "SphereCam 1.0.0", 16, 45.0
    );
    REQUIRE(genRes.ok);
    CHECK(genRes.value.proxyWidth == 2048);
    CHECK(genRes.value.proxyHeight == 1024);
    CHECK(genRes.value.decodeScaleDenom == 1);

    const auto proxyDim = spherecam::jpegSize(proxyPath);
    REQUIRE(proxyDim.ok);
    CHECK(proxyDim.value.width == 2048);
    CHECK(proxyDim.value.height == 1024);

    const auto thumbDim = spherecam::jpegSize(thumbPath);
    REQUIRE(thumbDim.ok);
    CHECK(thumbDim.value.width == 512);
    CHECK(thumbDim.value.height == 256);

    const auto proxyBytes = spherecam::readFileString(proxyPath);
    REQUIRE(proxyBytes.ok);
    const auto proxyXmp = spherecam::findGpanoXmpInJpegBytes(
        reinterpret_cast<const uint8_t*>(proxyBytes.value.data()),
        proxyBytes.value.size()
    );
    REQUIRE(proxyXmp.ok);
    CHECK(proxyXmp.value.fullPanoWidth == 2048);
    CHECK(proxyXmp.value.fullPanoHeight == 1024);
    CHECK(proxyXmp.value.sourcePhotosCount == 16);
    REQUIRE(proxyXmp.value.poseHeadingDeg.has_value());
    CHECK(*proxyXmp.value.poseHeadingDeg == doctest::Approx(45.0));

    spherecam::removeDirectoryRecursive(dir.string());
}
