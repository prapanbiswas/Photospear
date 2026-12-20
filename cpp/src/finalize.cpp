#include "spherecam/finalize.hpp"

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <vector>

#include "spherecam/exif.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/proxy.hpp"
#include "spherecam/xmp.hpp"

namespace spherecam {
namespace {

constexpr uint8_t kJpegPrefix = 0xFF;
constexpr uint8_t kJpegSoi = 0xD8;
constexpr uint8_t kJpegEoi = 0xD9;
constexpr uint8_t kJpegSos = 0xDA;
constexpr uint8_t kJpegApp1 = 0xE1;
constexpr uint8_t kJpegRst0 = 0xD0;
constexpr uint8_t kJpegRst7 = 0xD7;
constexpr uint8_t kJpegTem = 0x01;

Result<std::vector<uint8_t>> readHeaderAndTailMarkers(
    const std::string& path,
    bool& outHasValidSoiEoi
) {
    outHasValidSoiEoi = false;
    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) {
        return Result<std::vector<uint8_t>>::failure(
            StitchErrorCode::IO_ERROR,
            "Cannot open output JPEG for verification: " + path
        );
    }
    const std::streamoff totalSize = ifs.tellg();
    if (totalSize < 4) {
        return Result<std::vector<uint8_t>>::failure(
            StitchErrorCode::IO_ERROR,
            "Output JPEG is too small: " + path
        );
    }

    const std::size_t readLen = static_cast<std::size_t>(
        std::min<std::streamoff>(totalSize, static_cast<std::streamoff>(kFinalizeHeaderScanBytes))
    );
    std::vector<uint8_t> head(readLen);
    ifs.seekg(0, std::ios::beg);
    if (!ifs.read(reinterpret_cast<char*>(head.data()), static_cast<std::streamsize>(readLen))) {
        return Result<std::vector<uint8_t>>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to read JPEG header bytes: " + path
        );
    }

    uint8_t tail[2] = {0, 0};
    ifs.seekg(totalSize - 2, std::ios::beg);
    if (!ifs.read(reinterpret_cast<char*>(tail), 2)) {
        return Result<std::vector<uint8_t>>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to read JPEG trailer bytes: " + path
        );
    }

    outHasValidSoiEoi =
        (head[0] == kJpegPrefix && head[1] == kJpegSoi &&
         tail[0] == kJpegPrefix && tail[1] == kJpegEoi);
    return Result<std::vector<uint8_t>>::success(std::move(head));
}

}  // namespace

Result<OutputVerificationResult> verifyOutputJpeg(
    const std::string& panoJpegPath,
    int32_t expectedWidth,
    int32_t expectedHeight
) {
    if (panoJpegPath.empty()) {
        return Result<OutputVerificationResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "panoJpegPath is empty"
        );
    }
    if (expectedWidth <= 0 || expectedHeight <= 0) {
        return Result<OutputVerificationResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "expectedWidth and expectedHeight must be > 0"
        );
    }

    const Result<JpegDimensions> dimRes = jpegSize(panoJpegPath);
    if (!dimRes.ok) {
        return Result<OutputVerificationResult>::failure(dimRes.errorCode, dimRes.errorMessage);
    }
    if (dimRes.value.width != expectedWidth || dimRes.value.height != expectedHeight) {
        return Result<OutputVerificationResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Output JPEG dimensions mismatch: got " +
                std::to_string(dimRes.value.width) + "x" + std::to_string(dimRes.value.height) +
                ", expected " + std::to_string(expectedWidth) + "x" + std::to_string(expectedHeight)
        );
    }

    bool validSoiEoi = false;
    const auto headRes = readHeaderAndTailMarkers(panoJpegPath, validSoiEoi);
    if (!headRes.ok) {
        return Result<OutputVerificationResult>::failure(headRes.errorCode, headRes.errorMessage);
    }
    if (!validSoiEoi) {
        return Result<OutputVerificationResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Output JPEG missing valid SOI/EOI markers: " + panoJpegPath
        );
    }

    const std::vector<uint8_t>& bytes = headRes.value;
    bool foundExif = false;
    bool foundXmp = false;
    int32_t exifOrder = -1;
    int32_t xmpOrder = -1;
    int32_t markerOrder = 0;

    std::size_t pos = 2;
    while (pos < bytes.size()) {
        if (bytes[pos] != kJpegPrefix) {
            ++pos;
            continue;
        }
        while (pos < bytes.size() && bytes[pos] == kJpegPrefix) {
            ++pos;
        }
        if (pos >= bytes.size()) {
            break;
        }
        const uint8_t marker = bytes[pos++];
        if (marker == kJpegSos || marker == kJpegEoi) {
            break;
        }
        if (marker == 0x00 || marker == kJpegTem || (marker >= kJpegRst0 && marker <= kJpegRst7)) {
            continue;
        }
        if (pos + 2 > bytes.size()) {
            break;
        }
        const std::size_t segLen =
            (static_cast<std::size_t>(bytes[pos]) << 8) | static_cast<std::size_t>(bytes[pos + 1]);
        pos += 2;
        if (segLen < 2 || pos + (segLen - 2) > bytes.size()) {
            break;
        }
        const std::size_t payloadLen = segLen - 2;
        const uint8_t* payload = bytes.data() + pos;

        if (marker == kJpegApp1) {
            if (!foundExif && payloadLen > kExifApp1HeaderSize &&
                std::memcmp(payload, "Exif\0\0", kExifApp1HeaderSize) == 0) {
                const auto exifRes = parseExifApp1Payload(payload, payloadLen);
                if (!exifRes.ok) {
                    return Result<OutputVerificationResult>::failure(
                        exifRes.errorCode,
                        exifRes.errorMessage
                    );
                }
                if (static_cast<int32_t>(exifRes.value.pixelXDimension) != expectedWidth ||
                    static_cast<int32_t>(exifRes.value.pixelYDimension) != expectedHeight ||
                    exifRes.value.orientation != kExifOrientationNormal) {
                    return Result<OutputVerificationResult>::failure(
                        StitchErrorCode::IO_ERROR,
                        "EXIF dimensions or orientation mismatch in output JPEG"
                    );
                }
                foundExif = true;
                exifOrder = markerOrder;
            } else if (!foundXmp && payloadLen > kXmpApp1HeaderBytes &&
                       std::memcmp(payload, kXmpApp1Header, kXmpApp1HeaderBytes) == 0) {
                const std::string xml(
                    reinterpret_cast<const char*>(payload + kXmpApp1HeaderBytes),
                    payloadLen - kXmpApp1HeaderBytes
                );
                const auto xmpRes = parseGpanoXmpXml(xml);
                if (!xmpRes.ok) {
                    return Result<OutputVerificationResult>::failure(
                        xmpRes.errorCode,
                        xmpRes.errorMessage
                    );
                }
                if (xmpRes.value.fullPanoWidth != expectedWidth ||
                    xmpRes.value.fullPanoHeight != expectedHeight) {
                    return Result<OutputVerificationResult>::failure(
                        StitchErrorCode::IO_ERROR,
                        "GPano XMP dimensions do not match output JPEG"
                    );
                }
                foundXmp = true;
                xmpOrder = markerOrder;
            }
            ++markerOrder;
        }
        pos += payloadLen;
    }

    if (!foundExif) {
        return Result<OutputVerificationResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Output JPEG missing parseable EXIF APP1 segment in first 64 KB"
        );
    }
    if (!foundXmp) {
        return Result<OutputVerificationResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Output JPEG missing valid GPano XMP APP1 segment in first 64 KB"
        );
    }

    OutputVerificationResult res;
    res.width = dimRes.value.width;
    res.height = dimRes.value.height;
    res.hasValidSoiEoi = true;
    res.hasValidExif = true;
    res.hasValidXmp = true;
    res.exifBeforeXmp = (exifOrder >= 0 && xmpOrder > exifOrder);
    if (!res.exifBeforeXmp) {
        return Result<OutputVerificationResult>::failure(
            StitchErrorCode::IO_ERROR,
            "EXIF APP1 must appear before GPano XMP APP1"
        );
    }
    return Result<OutputVerificationResult>::success(res);
}

Status runFinalize(
    const std::string& panoJpegPath,
    const std::string& viewerProxyPath,
    const std::string& thumbPath,
    int32_t expectedWidth,
    int32_t expectedHeight,
    const std::string& reportPath,
    StitchReport& inOutReport
) {
    const auto panoVerify = verifyOutputJpeg(panoJpegPath, expectedWidth, expectedHeight);
    if (!panoVerify.ok) {
        inOutReport.status = "FAILED";
        inOutReport.errorCode = static_cast<int32_t>(panoVerify.errorCode);
        inOutReport.errorMessage = panoVerify.errorMessage;
        inOutReport.peakRssMb = std::max(inOutReport.peakRssMb, readPeakRssMb());
        writeStitchReport(reportPath, inOutReport);
        return Status::failure(panoVerify.errorCode, panoVerify.errorMessage);
    }

    if (!viewerProxyPath.empty()) {
        const auto proxyDim = jpegSize(viewerProxyPath);
        const int32_t expectedProxyW = std::min(expectedWidth, kMaxViewerProxyWidth);
        const int32_t expectedProxyH = expectedProxyW / 2;
        if (!proxyDim.ok || proxyDim.value.width != expectedProxyW ||
            proxyDim.value.height != expectedProxyH) {
            const std::string msg = proxyDim.ok
                ? "Viewer proxy dimensions mismatch"
                : proxyDim.errorMessage;
            const StitchErrorCode code = proxyDim.ok ? StitchErrorCode::IO_ERROR : proxyDim.errorCode;
            inOutReport.status = "FAILED";
            inOutReport.errorCode = static_cast<int32_t>(code);
            inOutReport.errorMessage = msg;
            inOutReport.peakRssMb = std::max(inOutReport.peakRssMb, readPeakRssMb());
            writeStitchReport(reportPath, inOutReport);
            return Status::failure(code, msg);
        }
    }

    if (!thumbPath.empty()) {
        const auto thumbDim = jpegSize(thumbPath);
        if (!thumbDim.ok || thumbDim.value.width != kThumbnailWidth ||
            thumbDim.value.height != kThumbnailHeight) {
            const std::string msg = thumbDim.ok
                ? "Thumbnail dimensions mismatch"
                : thumbDim.errorMessage;
            const StitchErrorCode code = thumbDim.ok ? StitchErrorCode::IO_ERROR : thumbDim.errorCode;
            inOutReport.status = "FAILED";
            inOutReport.errorCode = static_cast<int32_t>(code);
            inOutReport.errorMessage = msg;
            inOutReport.peakRssMb = std::max(inOutReport.peakRssMb, readPeakRssMb());
            writeStitchReport(reportPath, inOutReport);
            return Status::failure(code, msg);
        }
    }

    inOutReport.status = "SUCCEEDED";
    inOutReport.errorCode = static_cast<int32_t>(StitchErrorCode::OK);
    inOutReport.errorMessage.clear();
    inOutReport.peakRssMb = std::max(inOutReport.peakRssMb, readPeakRssMb());

    const Status wr = writeStitchReport(reportPath, inOutReport);
    if (!wr.ok) {
        return wr;
    }
    return Status::success();
}

}  // namespace spherecam
