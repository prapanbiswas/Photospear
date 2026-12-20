#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "spherecam/request.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Maximum JPEG APP1 marker payload size (65535 - 2 length bytes): JPEG standard / Pitfall 2.
inline constexpr std::size_t kMaxApp1PayloadBytes = 65533;

// Standard 6-byte EXIF APP1 header ("Exif\0\0").
inline constexpr std::size_t kExifApp1HeaderSize = 6;

// Default TIFF/EXIF resolution in DPI matching digital camera JPEGs (72/1 inches).
inline constexpr uint32_t kDefaultExifResolutionDpi = 72;

// EXIF Orientation constant = 1 (TopLeft / unrotated, CONTRACT `runtime_files`).
inline constexpr uint16_t kExifOrientationNormal = 1;

// EXIF ColorSpace constant = 1 (sRGB).
inline constexpr uint16_t kExifColorSpaceSrgb = 1;

// EXIF ResolutionUnit constant = 2 (inches).
inline constexpr uint16_t kExifResolutionUnitInches = 2;

struct ExifMetadata {
    std::optional<std::string> make;
    std::optional<std::string> model;
    std::string software;
    std::string dateTimeOriginal;  // Format "YYYY:MM:DD HH:MM:SS" (empty -> current UTC time)
    int32_t pixelWidth = 0;
    int32_t pixelHeight = 0;
    std::optional<StitchGps> gps;
};

struct ParsedExifSummary {
    bool valid = false;
    bool littleEndian = false;
    bool hasExifIfd = false;
    bool hasGpsIfd = false;
    std::string make;
    std::string model;
    std::string software;
    std::string dateTime;
    std::string dateTimeOriginal;
    uint16_t orientation = 0;
    uint16_t colorSpace = 0;
    uint32_t pixelXDimension = 0;
    uint32_t pixelYDimension = 0;
    double xResolution = 0.0;
    double yResolution = 0.0;
    uint16_t resolutionUnit = 0;
    std::optional<double> gpsLatDeg;
    std::optional<double> gpsLonDeg;
    std::optional<double> gpsAltM;
};

// Formats a UTC timestamp as EXIF "YYYY:MM:DD HH:MM:SS" (19 characters).
std::string currentUtcExifDateTime();

// Builds an EXIF APP1 segment payload beginning with "Exif\0\0" and little-endian TIFF IFDs.
// Writes GPS IFD ONLY when meta.gps is present. Enforces total payload <= 65533 bytes.
Result<std::vector<uint8_t>> buildExifApp1Payload(const ExifMetadata& meta);

// Convenience overload converting StitchRequest + fallback session device info into ExifMetadata.
ExifMetadata exifMetadataFromRequest(
    const StitchRequest& request,
    const std::optional<std::string>& fallbackMake = std::nullopt,
    const std::optional<std::string>& fallbackModel = std::nullopt
);

// Validates and parses an EXIF APP1 payload (starting with "Exif\0\0").
Result<ParsedExifSummary> parseExifApp1Payload(const uint8_t* data, std::size_t size);

}  // namespace spherecam
