#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "spherecam/tiles.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Overhead margin required by CONTRACT `runtime_files` preflight free-space rule (200 MiB).
inline constexpr uint64_t kPreflightFreeSpaceOverheadBytes = 200ULL * 1024ULL * 1024ULL;

// Working tile + output JPEG bytes per canvas pixel in CONTRACT `runtime_files` (3.0 + 0.6).
inline constexpr double kPreflightCanvasBytesMultiplier = 3.6;

// Minimum JPEG quality threshold above which 4:4:4 chroma subsampling is used instead of 4:2:0.
inline constexpr int32_t kJpegHighQualityNoSubsamplingThreshold = 95;

// Streaming scanline write batch size (rows per jpeg_write_scanlines call, 16..64).
inline constexpr int32_t kJpegWriteChunkRows = 32;

struct App1Segment {
    std::vector<uint8_t> payload;
};

using EncodeProgressFn = std::function<void(int32_t currentBand, int32_t totalBands)>;
using CancelCheckFn = std::function<bool()>;
using FreeSpaceFn = std::function<Result<uint64_t>(const std::string& probePath)>;

// Computes CONTRACT `runtime_files` required free bytes:
// framesBytes + ceil(3.6 * canvasWidth * canvasHeight) + 200 MiB.
uint64_t requiredStitchBytes(
    uint64_t framesBytes,
    int32_t canvasWidth,
    int32_t canvasHeight
) noexcept;

// Queries available disk bytes on the filesystem holding probePath (walking up to existing ancestor).
Result<uint64_t> queryAvailableDiskBytes(const std::string& probePath);

// Sums byte sizes of all session frame files (plus any HDR bracket files).
Result<uint64_t> computeTotalFileBytes(const std::vector<std::string>& paths);

// Verifies available disk space meets requiredStitchBytes; returns NO_SPACE if insufficient.
Status checkPreflightFreeSpace(
    const std::string& probePath,
    uint64_t framesBytes,
    int32_t canvasWidth,
    int32_t canvasHeight,
    const FreeSpaceFn& freeSpaceFn = nullptr
);

// Streams raw RGB8 tiles from tilesDir row-strip by row-strip into a baseline JPEG at outPath.
// Writes to outPath.tmp -> fsync -> atomic rename. Embeds app1Segments (EXIF first, XMP second)
// immediately after jpeg_start_compress and before the first scanline.
Status encodeFromTiles(
    const TileGridSpec& grid,
    const std::string& tilesDir,
    const std::string& outPath,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments,
    const EncodeProgressFn& progressCb = nullptr,
    const CancelCheckFn& cancelCheck = nullptr
);

// Convenience overload loading TileGridSpec from gridJsonPath.
Status encodeFromTiles(
    const std::string& gridJsonPath,
    const std::string& tilesDir,
    const std::string& outPath,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments,
    const EncodeProgressFn& progressCb = nullptr,
    const CancelCheckFn& cancelCheck = nullptr
);

// Encodes an 8-bit 3-channel CV_8UC3 Mat (RGB or BGR) atomically into a baseline JPEG with optional
// APP1 metadata segments using the same streaming libjpeg-turbo settings.
Status encodeImageToJpeg(
    const cv::Mat& image8Uc3,
    bool isBgr,
    const std::string& outPath,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments = {}
);

// Stateful band-by-band RGB8 streaming JPEG writer (baseline DCT_ISLOW, 4:4:4 at q >= 95,
// atomic .tmp -> fsync -> rename) shared between tile composition and tiled HDR fusion.
class StreamingJpegWriter {
public:
    StreamingJpegWriter();
    ~StreamingJpegWriter();

    StreamingJpegWriter(const StreamingJpegWriter&) = delete;
    StreamingJpegWriter& operator=(const StreamingJpegWriter&) = delete;

    Status open(
        const std::string& outPath,
        int32_t width,
        int32_t height,
        int32_t quality,
        const std::vector<App1Segment>& app1Segments = {},
        bool writeJfifWhenNoApp1 = false
    );

    Status writeRgbRows(const uint8_t* rgbData, int32_t numRows, int32_t strideBytes);
    Status finish();

private:
    struct Impl;
    Impl* impl_ = nullptr;
};

}  // namespace spherecam
