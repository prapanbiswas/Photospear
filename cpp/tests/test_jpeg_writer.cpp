#include <doctest/doctest.h>

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include "spherecam/exif.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/jpeg_writer.hpp"
#include "spherecam/report.hpp"
#include "spherecam/tiles.hpp"
#include "spherecam/util.hpp"
#include "spherecam/xmp.hpp"

namespace {

double readCurrentRssMb() {
    const auto raw = spherecam::readFileString("/proc/self/status");
    if (!raw.ok) return 0.0;
    std::istringstream iss(raw.value);
    std::string line;
    while (std::getline(iss, line)) {
        if (line.rfind("VmRSS:", 0) == 0) {
            std::string num;
            for (char ch : line.substr(6)) {
                if (std::isdigit(static_cast<unsigned char>(ch))) {
                    num.push_back(ch);
                } else if (!num.empty()) {
                    break;
                }
            }
            if (!num.empty()) {
                return std::stod(num) / 1024.0;
            }
        }
    }
    return 0.0;
}

void writeSyntheticTiles(const std::string& tilesDir, const spherecam::TileGridSpec& grid) {
    REQUIRE(spherecam::ensureDirectory(tilesDir).ok);
    for (const auto& tile : grid.tiles) {
        const std::size_t rowBytes = static_cast<std::size_t>(tile.core.width) * 3;
        std::vector<uint8_t> buf(static_cast<std::size_t>(tile.core.height) * rowBytes);
        for (int32_t y = 0; y < tile.core.height; ++y) {
            uint8_t* row = buf.data() + static_cast<std::size_t>(y) * rowBytes;
            const int32_t cy = tile.core.y + y;
            for (int32_t x = 0; x < tile.core.width; ++x) {
                const int32_t cx = tile.core.x + x;
                row[x * 3 + 0] = static_cast<uint8_t>((cx + cy) & 0xFF);
                row[x * 3 + 1] = static_cast<uint8_t>((cx * 2) & 0xFF);
                row[x * 3 + 2] = static_cast<uint8_t>((cy * 3) & 0xFF);
            }
        }
        const std::string path = (std::filesystem::path(tilesDir) / tile.fileName).string();
        std::ofstream ofs(path, std::ios::binary);
        REQUIRE(ofs.is_open());
        ofs.write(reinterpret_cast<const char*>(buf.data()), static_cast<std::streamsize>(buf.size()));
        REQUIRE(static_cast<bool>(ofs));
    }
}

struct JpegHeaderScan {
    bool hasJfif = false;
    bool isBaselineSof0 = false;
    bool hasExif = false;
    bool hasXmp = false;
    int32_t exifIndex = -1;
    int32_t xmpIndex = -1;
};

JpegHeaderScan scanJpegMarkers(const std::string& path) {
    std::ifstream ifs(path, std::ios::binary);
    REQUIRE(ifs.is_open());
    std::vector<uint8_t> buf(65536);
    ifs.read(reinterpret_cast<char*>(buf.data()), static_cast<std::streamsize>(buf.size()));
    const std::size_t len = static_cast<std::size_t>(ifs.gcount());
    REQUIRE(len > 4);
    REQUIRE(buf[0] == 0xFF);
    REQUIRE(buf[1] == 0xD8);

    JpegHeaderScan scan;
    int32_t markerOrd = 0;
    std::size_t pos = 2;
    while (pos < len) {
        if (buf[pos] != 0xFF) {
            ++pos;
            continue;
        }
        while (pos < len && buf[pos] == 0xFF) ++pos;
        if (pos >= len) break;
        const uint8_t marker = buf[pos++];
        if (marker == 0xDA || marker == 0xD9) break;
        if (marker == 0x00 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) continue;
        if (pos + 2 > len) break;
        const std::size_t segLen = (static_cast<std::size_t>(buf[pos]) << 8) | buf[pos + 1];
        pos += 2;
        if (segLen < 2 || pos + segLen - 2 > len) break;
        const std::size_t payloadLen = segLen - 2;
        const uint8_t* payload = buf.data() + pos;

        if (marker == 0xE0 && payloadLen >= 5 && std::memcmp(payload, "JFIF\0", 5) == 0) {
            scan.hasJfif = true;
        } else if (marker == 0xE1 && payloadLen > 6 && std::memcmp(payload, "Exif\0\0", 6) == 0) {
            scan.hasExif = true;
            scan.exifIndex = markerOrd;
        } else if (marker == 0xE1 && payloadLen > spherecam::kXmpApp1HeaderBytes &&
                   std::memcmp(payload, spherecam::kXmpApp1Header, spherecam::kXmpApp1HeaderBytes) == 0) {
            scan.hasXmp = true;
            scan.xmpIndex = markerOrd;
        } else if (marker == 0xC0) {
            scan.isBaselineSof0 = true;
        }
        ++markerOrd;
        pos += payloadLen;
    }
    return scan;
}

}  // namespace

TEST_CASE("Preflight free space check enforces CONTRACT formula and returns NO_SPACE when short") {
    const uint64_t required = spherecam::requiredStitchBytes(100ULL * 1024 * 1024, 8192, 4096);
    CHECK(required > 100ULL * 1024 * 1024 + 200ULL * 1024 * 1024);

    const auto failSt = spherecam::checkPreflightFreeSpace(
        "/tmp/spherecam_probe",
        100ULL * 1024 * 1024,
        8192,
        4096,
        [&](const std::string&) { return spherecam::Result<uint64_t>::success(required - 1); }
    );
    CHECK(!failSt.ok);
    CHECK(failSt.errorCode == spherecam::StitchErrorCode::NO_SPACE);

    const auto okSt = spherecam::checkPreflightFreeSpace(
        "/tmp/spherecam_probe",
        100ULL * 1024 * 1024,
        8192,
        4096,
        [&](const std::string&) { return spherecam::Result<uint64_t>::success(required); }
    );
    CHECK(okSt.ok);
}

TEST_CASE("Streaming encoder handles 12288x6144 tile set under 120 MiB delta RSS and orders markers") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_jpeg_writer_12k";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const auto gridRes = spherecam::buildBlendTileGrid(12288, 6144, 1024, 512, 5, "GRAPH_CUT", "k");
    REQUIRE(gridRes.ok);
    const std::string tilesDir = (dir / "tiles").string();
    const std::string gridPath = (dir / "grid.json").string();
    writeSyntheticTiles(tilesDir, gridRes.value);
    REQUIRE(spherecam::saveTileGridJson(gridPath, gridRes.value).ok);

    spherecam::ExifMetadata exifMeta;
    exifMeta.make = "SphereCam";
    exifMeta.model = "StudioTest";
    exifMeta.software = "SphereCam 1.0.0";
    exifMeta.dateTimeOriginal = "2026:11:22 10:15:30";
    exifMeta.pixelWidth = 12288;
    exifMeta.pixelHeight = 6144;
    const auto exifRes = spherecam::buildExifApp1Payload(exifMeta);
    REQUIRE(exifRes.ok);

    const auto xmpRes = spherecam::buildGpanoXmpApp1Payload({12288, 6144, "SphereCam 1.0.0", 32, std::nullopt});
    REQUIRE(xmpRes.ok);

    const std::vector<spherecam::App1Segment> segs = {
        spherecam::App1Segment{exifRes.value},
        spherecam::App1Segment{xmpRes.value},
    };

    const double baselineRssMb = readCurrentRssMb();
    const double hwmBeforeMb = spherecam::readPeakRssMb();

    int32_t bandUpdates = 0;
    const std::string outJpg = (dir / "pano_12k.jpg").string();
    const spherecam::Status encSt = spherecam::encodeFromTiles(
        gridPath,
        tilesDir,
        outJpg,
        96,
        segs,
        [&](int32_t cur, int32_t tot) {
            CHECK(tot == gridRes.value.tileRows);
            CHECK(cur == bandUpdates + 1);
            ++bandUpdates;
        }
    );
    REQUIRE(encSt.ok);
    CHECK(bandUpdates == gridRes.value.tileRows);

    const double hwmAfterMb = spherecam::readPeakRssMb();
    const double rssDeltaMb = std::max(0.0, hwmAfterMb - std::max(baselineRssMb, hwmBeforeMb));
    MESSAGE("12288x6144 streaming encode peak RSS delta above baseline = " << rssDeltaMb
            << " MiB (before=" << baselineRssMb << " MiB, hwmAfter=" << hwmAfterMb << " MiB)");
    CHECK(rssDeltaMb < 120.0);

    const auto dimRes = spherecam::jpegSize(outJpg);
    REQUIRE(dimRes.ok);
    CHECK(dimRes.value.width == 12288);
    CHECK(dimRes.value.height == 6144);

    const JpegHeaderScan scan = scanJpegMarkers(outJpg);
    CHECK(!scan.hasJfif);
    CHECK(scan.isBaselineSof0);
    CHECK(scan.hasExif);
    CHECK(scan.hasXmp);
    CHECK(scan.exifIndex >= 0);
    CHECK(scan.xmpIndex > scan.exifIndex);

    // Error handling: missing tile maps cleanly to IO_ERROR without terminating process.
    std::filesystem::remove((std::filesystem::path(tilesDir) / gridRes.value.tiles.back().fileName));
    const spherecam::Status failSt = spherecam::encodeFromTiles(
        gridPath, tilesDir, (dir / "should_fail.jpg").string(), 92, segs
    );
    CHECK(!failSt.ok);
    CHECK(failSt.errorCode == spherecam::StitchErrorCode::IO_ERROR);
    CHECK(!std::filesystem::exists(dir / "should_fail.jpg"));

    spherecam::removeDirectoryRecursive(dir.string());
}
