#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

struct JpegDimensions {
    int32_t width = 0;
    int32_t height = 0;
};

struct FrameInfo {
    int32_t id = 0;
    std::string path;
    std::vector<std::string> exposurePaths;
    int32_t width = 0;
    int32_t height = 0;
    Quaternion quat;
    int64_t exposureTimeNs = 0;
    int32_t iso = 0;
    std::vector<FrameNeighbor> neighbors;
};

// Probes JPEG dimensions by scanning SOF markers only (zero pixel decoding).
// Handles APPn/COM metadata segments and progressive SOF2; rejects truncated or non-JPEG files.
Result<JpegDimensions> jpegSize(const std::string& path);

// Resolves all frames from SessionData against sessionDir and verifies JPEG headers.
Result<std::vector<FrameInfo>> buildFrameInfos(
    const SessionData& session,
    const std::string& sessionDir
);

}  // namespace spherecam
