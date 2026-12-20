#pragma once

#include <cstdint>
#include <optional>
#include <string>

#include "spherecam/api.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

struct StitchGps {
    double lat = 0.0;
    double lon = 0.0;
    std::optional<double> altM;
};

struct StitchExif {
    std::optional<std::string> make;
    std::optional<std::string> model;
    std::optional<std::string> dateTimeOriginal;
    std::optional<StitchGps> gps;
};

struct StitchRequest {
    int32_t schemaVersion = 1;
    std::string sessionDir;
    std::string outputJpegPath;
    std::string viewerProxyPath;
    std::string thumbPath;
    std::string reportPath;
    int32_t canvasWidth = 0;
    int32_t canvasHeight = 0;
    int32_t jpegQuality = 0;
    std::string featureType;
    int32_t memoryBudgetMb = 0;
    int32_t maxThreads = 1;
    int32_t degradeLevel = 0;
    bool hdrFusion = false;
    std::string software;
    StitchExif exif;
    std::optional<double> poseHeadingDeg;
};

// Parses and strictly validates Kotlin -> C++ schemaVersion 1 stitch request JSON.
Result<StitchRequest> parseRequest(const std::string& jsonStr);

}  // namespace spherecam
