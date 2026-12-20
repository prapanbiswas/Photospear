#pragma once

#include <cstdint>
#include <optional>
#include <string>

#include "spherecam/util.hpp"

namespace spherecam {

// Maximum viewer proxy width and default JPEG qualities per CONTRACT `presets`.
inline constexpr int32_t kMaxViewerProxyWidth = 4096;
inline constexpr int32_t kViewerProxyJpegQuality = 90;
inline constexpr int32_t kThumbnailWidth = 512;
inline constexpr int32_t kThumbnailHeight = 256;
inline constexpr int32_t kThumbnailJpegQuality = 85;

struct ProxyGenerationResult {
    int32_t proxyWidth = 0;
    int32_t proxyHeight = 0;
    int32_t thumbWidth = kThumbnailWidth;
    int32_t thumbHeight = kThumbnailHeight;
    int32_t decodeScaleDenom = 1;
};

// Selects largest DCT scale denominator in {8, 4, 2, 1} whose scaled width >= min(Wc, 4096).
int32_t chooseProxyDecodeScaleDenom(int32_t fullWidth) noexcept;

// Generates viewer proxy (<= 4096x2048, q90, GPano XMP sized to proxy) and gallery thumbnail
// (512x256, q85) from panoJpegPath without ever decoding the full-resolution canvas above 4096 px.
Result<ProxyGenerationResult> generateProxyAndThumb(
    const std::string& panoJpegPath,
    const std::string& viewerProxyPath,
    const std::string& thumbPath,
    const std::string& software,
    int32_t sourcePhotosCount = 0,
    std::optional<double> poseHeadingDeg = std::nullopt
);

}  // namespace spherecam
