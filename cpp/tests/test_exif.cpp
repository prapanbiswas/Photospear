#include <doctest/doctest.h>

#include <cmath>
#include <cstdint>
#include <cstring>
#include <map>
#include <optional>
#include <string>
#include <vector>

#include "spherecam/exif.hpp"
#include "spherecam/request.hpp"

namespace {

// Tiny independent little-endian TIFF/EXIF parser for verifying exif.cpp outputs.
struct IndependentIfdTag {
    uint16_t type = 0;
    uint32_t count = 0;
    std::vector<uint8_t> raw;
};

uint16_t readLe16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

uint32_t readLe32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

uint32_t unitSize(uint16_t type) {
    switch (type) {
        case 1:
        case 2: return 1;
        case 3: return 2;
        case 4: return 4;
        case 5: return 8;
        default: return 0;
    }
}

std::map<uint16_t, IndependentIfdTag> parseIndependentIfd(
    const uint8_t* tiff,
    std::size_t tiffLen,
    uint32_t offset
) {
    REQUIRE(offset + 2 <= tiffLen);
    const uint16_t count = readLe16(tiff + offset);
    REQUIRE(offset + 2 + static_cast<std::size_t>(count) * 12 + 4 <= tiffLen);

    std::map<uint16_t, IndependentIfdTag> tags;
    uint16_t prevTag = 0;
    for (uint16_t i = 0; i < count; ++i) {
        const uint8_t* entry = tiff + offset + 2 + static_cast<std::size_t>(i) * 12;
        const uint16_t tag = readLe16(entry);
        if (i > 0) {
            CHECK(tag > prevTag);  // Strict ascending TIFF tag order.
        }
        prevTag = tag;

        IndependentIfdTag info;
        info.type = readLe16(entry + 2);
        info.count = readLe32(entry + 4);
        const std::size_t bytes = static_cast<std::size_t>(info.count) * unitSize(info.type);
        REQUIRE(bytes > 0);
        if (bytes <= 4) {
            info.raw.assign(entry + 8, entry + 8 + bytes);
        } else {
            const uint32_t rel = readLe32(entry + 8);
            REQUIRE(static_cast<std::size_t>(rel) + bytes <= tiffLen);
            info.raw.assign(tiff + rel, tiff + rel + bytes);
        }
        tags[tag] = std::move(info);
    }
    return tags;
}

std::string asAscii(const IndependentIfdTag& tag) {
    REQUIRE(tag.type == 2);
    REQUIRE(!tag.raw.empty());
    CHECK(tag.raw.back() == '\0');
    return std::string(reinterpret_cast<const char*>(tag.raw.data()));
}

double asRational(const IndependentIfdTag& tag, std::size_t idx) {
    REQUIRE(tag.type == 5);
    REQUIRE((idx + 1) * 8 <= tag.raw.size());
    const uint32_t num = readLe32(tag.raw.data() + idx * 8);
    const uint32_t den = readLe32(tag.raw.data() + idx * 8 + 4);
    REQUIRE(den > 0U);
    return static_cast<double>(num) / static_cast<double>(den);
}

}  // namespace

TEST_CASE("EXIF writer omits GPS IFD when gps is absent and encodes IFD0 + Exif IFD accurately") {
    spherecam::ExifMetadata meta;
    meta.make = "Xiaomi";
    meta.model = "23049PCD8G";
    meta.software = "SphereCam 1.0.0";
    meta.dateTimeOriginal = "2026:11:22 10:15:30";
    meta.pixelWidth = 8192;
    meta.pixelHeight = 4096;
    meta.gps = std::nullopt;

    const auto res = spherecam::buildExifApp1Payload(meta);
    REQUIRE(res.ok);
    const std::vector<uint8_t>& payload = res.value;
    CHECK(payload.size() <= spherecam::kMaxApp1PayloadBytes);
    REQUIRE(payload.size() > 14);
    CHECK(std::memcmp(payload.data(), "Exif\0\0", 6) == 0);

    const uint8_t* tiff = payload.data() + 6;
    const std::size_t tiffLen = payload.size() - 6;
    CHECK(tiff[0] == 'I');
    CHECK(tiff[1] == 'I');
    CHECK(readLe16(tiff + 2) == 42);
    const uint32_t ifd0Off = readLe32(tiff + 4);

    const auto ifd0 = parseIndependentIfd(tiff, tiffLen, ifd0Off);
    CHECK(asAscii(ifd0.at(0x010F)) == "Xiaomi");
    CHECK(asAscii(ifd0.at(0x0110)) == "23049PCD8G");
    CHECK(readLe16(ifd0.at(0x0112).raw.data()) == 1);
    CHECK(asRational(ifd0.at(0x011A), 0) == doctest::Approx(72.0));
    CHECK(asRational(ifd0.at(0x011B), 0) == doctest::Approx(72.0));
    CHECK(readLe16(ifd0.at(0x0128).raw.data()) == 2);
    CHECK(asAscii(ifd0.at(0x0131)) == "SphereCam 1.0.0");
    CHECK(asAscii(ifd0.at(0x0132)) == "2026:11:22 10:15:30");
    REQUIRE(ifd0.count(0x8769) == 1);
    CHECK(ifd0.count(0x8825) == 0);  // GPS absent -> NO GPS IFD.

    const uint32_t exifOff = readLe32(ifd0.at(0x8769).raw.data());
    const auto exifIfd = parseIndependentIfd(tiff, tiffLen, exifOff);
    CHECK(asAscii(exifIfd.at(0x9003)) == "2026:11:22 10:15:30");
    CHECK(readLe16(exifIfd.at(0xA001).raw.data()) == 1);
    CHECK(readLe32(exifIfd.at(0xA002).raw.data()) == 8192U);
    CHECK(readLe32(exifIfd.at(0xA003).raw.data()) == 4096U);

    const auto parsed = spherecam::parseExifApp1Payload(payload.data(), payload.size());
    REQUIRE(parsed.ok);
    CHECK(parsed.value.hasExifIfd);
    CHECK(!parsed.value.hasGpsIfd);
    CHECK(parsed.value.software == "SphereCam 1.0.0");
}

TEST_CASE("EXIF writer encodes positive and negative GPS rationals within 1e-4 degrees") {
    spherecam::ExifMetadata meta;
    meta.make = "SphereCam";
    meta.model = "Reference";
    meta.software = "SphereCam 1.0.0";
    meta.dateTimeOriginal = "2026:11:22 10:15:30";
    meta.pixelWidth = 4096;
    meta.pixelHeight = 2048;
    meta.gps = spherecam::StitchGps{23.8123, 90.4125, 12.0};

    const auto res = spherecam::buildExifApp1Payload(meta);
    REQUIRE(res.ok);
    CHECK(res.value.size() <= spherecam::kMaxApp1PayloadBytes);

    const uint8_t* tiff = res.value.data() + 6;
    const std::size_t tiffLen = res.value.size() - 6;
    const auto ifd0 = parseIndependentIfd(tiff, tiffLen, readLe32(tiff + 4));
    REQUIRE(ifd0.count(0x8825) == 1);

    const auto gpsIfd = parseIndependentIfd(tiff, tiffLen, readLe32(ifd0.at(0x8825).raw.data()));
    CHECK(asAscii(gpsIfd.at(0x0001)) == "N");
    CHECK(asAscii(gpsIfd.at(0x0003)) == "E");
    const double latDeg =
        asRational(gpsIfd.at(0x0002), 0) +
        asRational(gpsIfd.at(0x0002), 1) / 60.0 +
        asRational(gpsIfd.at(0x0002), 2) / 3600.0;
    const double lonDeg =
        asRational(gpsIfd.at(0x0004), 0) +
        asRational(gpsIfd.at(0x0004), 1) / 60.0 +
        asRational(gpsIfd.at(0x0004), 2) / 3600.0;
    CHECK(std::abs(latDeg - 23.8123) < 1e-4);
    CHECK(std::abs(lonDeg - 90.4125) < 1e-4);
    CHECK(gpsIfd.at(0x0005).raw[0] == 0);
    CHECK(asRational(gpsIfd.at(0x0006), 0) == doctest::Approx(12.0));

    // Negative coordinates (Southern / Western hemisphere, below sea level).
    meta.gps = spherecam::StitchGps{-33.8688, -151.2093, -5.5};
    const auto negRes = spherecam::buildExifApp1Payload(meta);
    REQUIRE(negRes.ok);
    const auto negParsed = spherecam::parseExifApp1Payload(negRes.value.data(), negRes.value.size());
    REQUIRE(negParsed.ok);
    REQUIRE(negParsed.value.gpsLatDeg.has_value());
    REQUIRE(negParsed.value.gpsLonDeg.has_value());
    REQUIRE(negParsed.value.gpsAltM.has_value());
    CHECK(std::abs(*negParsed.value.gpsLatDeg - (-33.8688)) < 1e-4);
    CHECK(std::abs(*negParsed.value.gpsLonDeg - (-151.2093)) < 1e-4);
    CHECK(std::abs(*negParsed.value.gpsAltM - (-5.5)) < 1e-2);
}
