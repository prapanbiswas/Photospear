#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "spherecam/util.hpp"

namespace spherecam {

// Standard Adobe XMP APP1 header including trailing NUL terminator (29 bytes).
inline constexpr const char* kXmpApp1Header = "http://ns.adobe.com/xap/1.0/";
inline constexpr std::size_t kXmpApp1HeaderBytes = 29;

// Maximum total XMP APP1 payload size (29-byte header + UTF-8 XML packet) matching Kotlin GpanoXmp.kt.
inline constexpr std::size_t kMaxXmpApp1PayloadBytes = 65502;

struct GpanoXmpParams {
    int32_t canvasWidth = 0;
    int32_t canvasHeight = 0;
    std::string software;
    int32_t sourcePhotosCount = 0;
    std::optional<double> poseHeadingDeg;
};

struct ParsedGpanoXmp {
    std::string projectionType;
    std::string usePanoramaViewer;
    int32_t fullPanoWidth = 0;
    int32_t fullPanoHeight = 0;
    int32_t croppedAreaWidth = 0;
    int32_t croppedAreaHeight = 0;
    int32_t croppedLeft = -1;
    int32_t croppedTop = -1;
    double initialViewHeadingDeg = 0.0;
    double initialViewPitchDeg = 0.0;
    std::string stitchingSoftware;
    int32_t sourcePhotosCount = 0;
    std::optional<double> poseHeadingDeg;
};

// Builds UTF-8 GPano equirectangular XMP packet XML wrapped in <?xpacket ...?> with padding.
// Note on InitialViewHeadingDegrees: our viewer (ShaderSources.kt + ViewerMath.kt) places u=0.5
// (canvas center, where frame 0 was centered in ALIGNMENT) at InitialViewHeadingDegrees=0.
Result<std::string> buildGpanoXmpPacket(const GpanoXmpParams& params);

// Builds full APP1 XMP segment payload ("http://ns.adobe.com/xap/1.0/\0" + XMP packet bytes).
Result<std::vector<uint8_t>> buildGpanoXmpApp1Payload(const GpanoXmpParams& params);

// Parses GPano properties directly from an XMP XML packet string.
Result<ParsedGpanoXmp> parseGpanoXmpXml(const std::string& xml);

// Scans APP1 markers in the first bytes of a JPEG and returns parsed GPano metadata if present.
Result<ParsedGpanoXmp> findGpanoXmpInJpegBytes(const uint8_t* jpegBytes, std::size_t size);

}  // namespace spherecam
