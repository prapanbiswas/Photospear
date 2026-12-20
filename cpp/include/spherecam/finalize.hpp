#pragma once

#include <cstdint>
#include <string>

#include "spherecam/report.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Maximum prefix bytes read from the JPEG start when verifying EXIF + GPano XMP markers (64 KB).
inline constexpr std::size_t kFinalizeHeaderScanBytes = 65536;

struct OutputVerificationResult {
    int32_t width = 0;
    int32_t height = 0;
    bool hasValidSoiEoi = false;
    bool hasValidExif = false;
    bool hasValidXmp = false;
    bool exifBeforeXmp = false;
};

// Verifies panoJpegPath:
//  - SOI (FF D8) at start and EOI (FF D9) at end of file
//  - jpegSize matches expectedWidth x expectedHeight
//  - First 64 KB contains parseable EXIF APP1 (matching dimensions, Orientation=1) BEFORE XMP APP1
//  - XMP APP1 contains GPano ProjectionType=equirectangular and matching FullPanoWidth/Height
Result<OutputVerificationResult> verifyOutputJpeg(
    const std::string& panoJpegPath,
    int32_t expectedWidth,
    int32_t expectedHeight
);

// Stage 8 (FINALIZE): verifies pano.jpg (plus optional viewerProxyPath and thumbPath dimensions),
// updates final report fields (status, errorCode, peakRssMb, totalElapsedMs), and writes
// stitch_report.json atomically. Never deletes frames/ or work/.
Status runFinalize(
    const std::string& panoJpegPath,
    const std::string& viewerProxyPath,
    const std::string& thumbPath,
    int32_t expectedWidth,
    int32_t expectedHeight,
    const std::string& reportPath,
    StitchReport& inOutReport
);

}  // namespace spherecam
