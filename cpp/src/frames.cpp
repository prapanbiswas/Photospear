#include "spherecam/frames.hpp"

#include <filesystem>
#include <fstream>

namespace spherecam {
namespace {

// JPEG SOI and marker prefix bytes per ITU-T T.81.
constexpr uint8_t kJpegPrefix = 0xFF;
constexpr uint8_t kMarkerSoi = 0xD8;
constexpr uint8_t kMarkerEoi = 0xD9;
constexpr uint8_t kMarkerSos = 0xDA;
constexpr uint8_t kMarkerTem = 0x01;
constexpr uint8_t kMarkerRstFirst = 0xD0;
constexpr uint8_t kMarkerRstLast = 0xD7;

// Minimum segment payload size for length + precision + height + width inside SOF header.
constexpr uint16_t kMinSofLength = 8;

bool isSofMarker(uint8_t marker) {
    // SOF0..SOF3 (0xC0..0xC3), SOF5..SOF7 (0xC5..0xC7), SOF9..SOF11 (0xC9..0xCB),
    // SOF13..SOF15 (0xCD..0xCF). Excludes DHT (0xC4), JPG (0xC8), and DAC (0xCC).
    return (marker >= 0xC0 && marker <= 0xC3) ||
           (marker >= 0xC5 && marker <= 0xC7) ||
           (marker >= 0xC9 && marker <= 0xCB) ||
           (marker >= 0xCD && marker <= 0xCF);
}

bool readByte(std::ifstream& ifs, uint8_t& out) {
    char c = 0;
    if (!ifs.get(c)) {
        return false;
    }
    out = static_cast<uint8_t>(c);
    return true;
}

bool readBe16(std::ifstream& ifs, uint16_t& out) {
    uint8_t hi = 0;
    uint8_t lo = 0;
    if (!readByte(ifs, hi) || !readByte(ifs, lo)) {
        return false;
    }
    out = static_cast<uint16_t>((static_cast<uint16_t>(hi) << 8) | static_cast<uint16_t>(lo));
    return true;
}

}  // namespace

Result<JpegDimensions> jpegSize(const std::string& path) {
    if (path.empty()) {
        return Result<JpegDimensions>::failure(StitchErrorCode::INVALID_REQUEST, "JPEG path is empty");
    }

    std::ifstream ifs(path, std::ios::binary);
    if (!ifs.is_open()) {
        return Result<JpegDimensions>::failure(
            StitchErrorCode::IO_ERROR,
            "Unable to open JPEG file: " + path
        );
    }

    uint8_t soi0 = 0;
    uint8_t soi1 = 0;
    if (!readByte(ifs, soi0) || !readByte(ifs, soi1) || soi0 != kJpegPrefix || soi1 != kMarkerSoi) {
        return Result<JpegDimensions>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "File is not a valid JPEG (missing SOI): " + path
        );
    }

    while (ifs.good()) {
        uint8_t prefix = 0;
        if (!readByte(ifs, prefix)) {
            break;
        }
        if (prefix != kJpegPrefix) {
            return Result<JpegDimensions>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Malformed JPEG marker stream in: " + path
            );
        }

        uint8_t marker = kJpegPrefix;
        while (marker == kJpegPrefix) {
            if (!readByte(ifs, marker)) {
                return Result<JpegDimensions>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Truncated JPEG marker in: " + path
                );
            }
        }

        if (marker == 0x00 || marker == kMarkerTem || marker == kMarkerSoi ||
            (marker >= kMarkerRstFirst && marker <= kMarkerRstLast)) {
            continue;
        }

        if (marker == kMarkerEoi || marker == kMarkerSos) {
            return Result<JpegDimensions>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "JPEG ended or entered scan without SOF marker: " + path
            );
        }

        uint16_t segLen = 0;
        if (!readBe16(ifs, segLen) || segLen < 2) {
            return Result<JpegDimensions>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Truncated or invalid JPEG segment length in: " + path
            );
        }

        if (isSofMarker(marker)) {
            if (segLen < kMinSofLength) {
                return Result<JpegDimensions>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Truncated JPEG SOF header length in: " + path
                );
            }
            uint8_t precision = 0;
            uint16_t height = 0;
            uint16_t width = 0;
            if (!readByte(ifs, precision) || !readBe16(ifs, height) || !readBe16(ifs, width)) {
                return Result<JpegDimensions>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Truncated JPEG SOF dimensions in: " + path
                );
            }
            (void)precision;
            if (width == 0 || height == 0) {
                return Result<JpegDimensions>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Zero JPEG dimensions in SOF marker: " + path
                );
            }
            return Result<JpegDimensions>::success(
                JpegDimensions{static_cast<int32_t>(width), static_cast<int32_t>(height)}
            );
        }

        const std::streamoff skipBytes = static_cast<std::streamoff>(segLen - 2);
        ifs.seekg(skipBytes, std::ios::cur);
        if (!ifs.good() || ifs.peek() == std::char_traits<char>::eof()) {
            return Result<JpegDimensions>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Truncated JPEG segment payload in: " + path
            );
        }
    }

    return Result<JpegDimensions>::failure(
        StitchErrorCode::INVALID_REQUEST,
        "Truncated JPEG file before SOF marker: " + path
    );
}

Result<std::vector<FrameInfo>> buildFrameInfos(
    const SessionData& session,
    const std::string& sessionDir
) {
    std::vector<FrameInfo> infos;
    infos.reserve(session.frames.size());

    const std::filesystem::path baseDir(sessionDir);
    for (const auto& f : session.frames) {
        const std::string fullPath = (baseDir / f.file).string();
        const Result<JpegDimensions> dims = jpegSize(fullPath);
        if (!dims.ok) {
            return Result<std::vector<FrameInfo>>::failure(dims.errorCode, dims.errorMessage);
        }

        std::vector<std::string> expPaths;
        expPaths.reserve(f.exposureFiles.size());
        for (const auto& rel : f.exposureFiles) {
            expPaths.push_back((baseDir / rel).string());
        }

        FrameInfo info;
        info.id = f.id;
        info.path = fullPath;
        info.exposurePaths = std::move(expPaths);
        info.width = dims.value.width;
        info.height = dims.value.height;
        info.quat = f.quat;
        info.exposureTimeNs = f.exposureTimeNs;
        info.iso = f.iso;
        info.neighbors = f.neighbors;
        infos.push_back(std::move(info));
    }

    return Result<std::vector<FrameInfo>>::success(std::move(infos));
}

}  // namespace spherecam
