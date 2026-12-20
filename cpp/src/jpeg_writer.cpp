#include "spherecam/jpeg_writer.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <csetjmp>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <limits>
#include <system_error>
#include <unistd.h>
#include <utility>
#include <vector>

#include <jpeglib.h>
#include <jerror.h>

#include "spherecam/exif.hpp"

namespace spherecam {
namespace {

// Allowed JPEG quality range [50, 100] matching request.hpp validation.
constexpr int32_t kMinJpegQuality = 50;
constexpr int32_t kMaxJpegQuality = 100;

struct LibjpegEncodeErrorMgr {
    jpeg_error_mgr pub;
    std::jmp_buf setjmpBuf;
    char message[JMSG_LENGTH_MAX];
    int savedErrno;
    bool triggered;
};

void onEncodeErrorExit(j_common_ptr cinfo) {
    auto* err = reinterpret_cast<LibjpegEncodeErrorMgr*>(cinfo->err);
    err->savedErrno = errno;
    err->triggered = true;
    (*cinfo->err->format_message)(cinfo, err->message);
    std::longjmp(err->setjmpBuf, 1);
}

class ScopedFd {
public:
    ScopedFd() = default;
    explicit ScopedFd(int fd) noexcept : fd_(fd) {}
    ~ScopedFd() noexcept { reset(); }

    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;

    ScopedFd(ScopedFd&& other) noexcept : fd_(other.fd_) { other.fd_ = -1; }
    ScopedFd& operator=(ScopedFd&& other) noexcept {
        if (this != &other) {
            reset();
            fd_ = other.fd_;
            other.fd_ = -1;
        }
        return *this;
    }

    int get() const noexcept { return fd_; }
    void reset(int newFd = -1) noexcept {
        if (fd_ >= 0) {
            ::close(fd_);
        }
        fd_ = newFd;
    }

private:
    int fd_ = -1;
};

void fsyncParentDirectory(const std::filesystem::path& parent) noexcept {
    if (parent.empty()) {
        return;
    }
    const int dirFd = ::open(parent.c_str(), O_RDONLY);
    if (dirFd >= 0) {
        ::fsync(dirFd);
        ::close(dirFd);
    }
}

bool preadAll(int fd, uint8_t* dst, std::size_t count, off_t offset, int& outErrno) noexcept {
    std::size_t done = 0;
    while (done < count) {
        const ssize_t n = ::pread(
            fd,
            dst + done,
            count - done,
            offset + static_cast<off_t>(done)
        );
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            outErrno = errno;
            return false;
        }
        if (n == 0) {
            outErrno = 0;
            return false;
        }
        done += static_cast<std::size_t>(n);
    }
    return true;
}

Status mapErrnoToStatus(int err, const std::string& context) {
    const StitchErrorCode code = (err == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
    const std::string detail = (err != 0) ? std::string(std::strerror(err)) : std::string("unexpected EOF");
    return Status::failure(code, context + ": " + detail);
}

struct EncodePodState {
    FILE* fp = nullptr;
    jpeg_compress_struct cinfo{};
    LibjpegEncodeErrorMgr jerr{};
    bool cinfoInitialized = false;

    ~EncodePodState() {
        if (cinfoInitialized) {
            jpeg_destroy_compress(&cinfo);
            cinfoInitialized = false;
        }
        if (fp != nullptr) {
            std::fclose(fp);
            fp = nullptr;
        }
    }
};

Status validateApp1Segments(const std::vector<App1Segment>& segments) {
    for (std::size_t i = 0; i < segments.size(); ++i) {
        if (segments[i].payload.empty()) {
            return Status::failure(StitchErrorCode::INVALID_REQUEST, "APP1 segment payload is empty");
        }
        if (segments[i].payload.size() > kMaxApp1PayloadBytes) {
            return Status::failure(
                StitchErrorCode::INVALID_REQUEST,
                "APP1 segment payload exceeds 65533 bytes"
            );
        }
    }
    return Status::success();
}

void configureBaselineEncoder(
    jpeg_compress_struct& cinfo,
    int32_t width,
    int32_t height,
    int32_t quality,
    bool writeJfifHeader
) {
    cinfo.image_width = static_cast<JDIMENSION>(width);
    cinfo.image_height = static_cast<JDIMENSION>(height);
    cinfo.input_components = kTileRgbChannels;
    cinfo.in_color_space = JCS_RGB;

    jpeg_set_defaults(&cinfo);

    // Disable JFIF APP0 when EXIF/XMP APP1 sits immediately after SOI (Requirement 1 / Pitfall 2).
    cinfo.write_JFIF_header = writeJfifHeader ? TRUE : FALSE;
    cinfo.write_Adobe_marker = FALSE;

    // Integer high-accuracy slow DCT matching decodeRegion.
    cinfo.dct_method = JDCT_ISLOW;

    // Mandatory for bounded streaming: optimize_coding=TRUE buffers the entire image's DCT coeffs.
    cinfo.optimize_coding = FALSE;

    jpeg_set_quality(&cinfo, quality, TRUE);

    // 4:4:4 sampling at high quality (>= 95) avoids chroma blur; 4:2:0 below 95 saves disk space.
    if (quality >= kJpegHighQualityNoSubsamplingThreshold) {
        cinfo.comp_info[0].h_samp_factor = 1;
        cinfo.comp_info[0].v_samp_factor = 1;
        cinfo.comp_info[1].h_samp_factor = 1;
        cinfo.comp_info[1].v_samp_factor = 1;
        cinfo.comp_info[2].h_samp_factor = 1;
        cinfo.comp_info[2].v_samp_factor = 1;
    } else {
        cinfo.comp_info[0].h_samp_factor = 2;
        cinfo.comp_info[0].v_samp_factor = 2;
        cinfo.comp_info[1].h_samp_factor = 1;
        cinfo.comp_info[1].v_samp_factor = 1;
        cinfo.comp_info[2].h_samp_factor = 1;
        cinfo.comp_info[2].v_samp_factor = 1;
    }
}

void writeApp1Segments(
    jpeg_compress_struct& cinfo,
    const std::vector<App1Segment>& segments
) {
    for (const App1Segment& seg : segments) {
        jpeg_write_marker(
            &cinfo,
            JPEG_APP0 + 1,
            seg.payload.data(),
            static_cast<unsigned int>(seg.payload.size())
        );
    }
}

// Pure-POD setjmp frame for libjpeg compression header & APP1 setup (no C++ destructors inside).
bool beginJpegEncodePod(
    EncodePodState& st,
    int32_t width,
    int32_t height,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments,
    bool writeJfifHeader,
    StitchErrorCode& outCode,
    std::string& outErr
) {
    st.cinfo.err = jpeg_std_error(&st.jerr.pub);
    st.jerr.pub.error_exit = onEncodeErrorExit;
    st.jerr.message[0] = '\0';
    st.jerr.savedErrno = 0;
    st.jerr.triggered = false;

    if (setjmp(st.jerr.setjmpBuf) != 0) {
        outCode = (st.jerr.savedErrno == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
        outErr = st.jerr.message[0] != '\0'
            ? std::string("libjpeg encode error: ") + st.jerr.message
            : std::string("libjpeg encode error");
        return false;
    }

    jpeg_create_compress(&st.cinfo);
    st.cinfoInitialized = true;
    jpeg_stdio_dest(&st.cinfo, st.fp);
    configureBaselineEncoder(st.cinfo, width, height, quality, writeJfifHeader);
    jpeg_start_compress(&st.cinfo, TRUE);
    writeApp1Segments(st.cinfo, app1Segments);
    return true;
}

bool writeScanlineBatchPod(
    EncodePodState& st,
    JSAMPROW* rowPtrs,
    JDIMENSION count,
    StitchErrorCode& outCode,
    std::string& outErr
) {
    if (setjmp(st.jerr.setjmpBuf) != 0) {
        outCode = (st.jerr.savedErrno == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
        outErr = st.jerr.message[0] != '\0'
            ? std::string("libjpeg scanline write error: ") + st.jerr.message
            : std::string("libjpeg scanline write error");
        return false;
    }
    JDIMENSION written = 0;
    while (written < count) {
        const JDIMENSION n = jpeg_write_scanlines(&st.cinfo, rowPtrs + written, count - written);
        if (n == 0) {
            outCode = StitchErrorCode::IO_ERROR;
            outErr = "jpeg_write_scanlines wrote 0 rows";
            return false;
        }
        written += n;
    }
    return true;
}

bool finishJpegEncodePod(
    EncodePodState& st,
    StitchErrorCode& outCode,
    std::string& outErr
) {
    if (setjmp(st.jerr.setjmpBuf) != 0) {
        outCode = (st.jerr.savedErrno == ENOSPC) ? StitchErrorCode::NO_SPACE : StitchErrorCode::IO_ERROR;
        outErr = st.jerr.message[0] != '\0'
            ? std::string("libjpeg finish error: ") + st.jerr.message
            : std::string("libjpeg finish error");
        return false;
    }
    jpeg_finish_compress(&st.cinfo);
    return true;
}

Status finalizeOutputFile(EncodePodState& st, TempFileGuard& tmpGuard, const std::string& outPath) {
    if (std::fflush(st.fp) != 0) {
        return mapErrnoToStatus(errno, "Failed to flush temp JPEG");
    }
    const int fd = ::fileno(st.fp);
    if (fd >= 0 && ::fsync(fd) != 0) {
        return mapErrnoToStatus(errno, "Failed to fsync temp JPEG");
    }
    FILE* toClose = st.fp;
    st.fp = nullptr;
    if (std::fclose(toClose) != 0) {
        return mapErrnoToStatus(errno, "Failed to close temp JPEG");
    }

    if (st.cinfoInitialized) {
        jpeg_destroy_compress(&st.cinfo);
        st.cinfoInitialized = false;
    }

    if (std::rename(tmpGuard.path().c_str(), outPath.c_str()) != 0) {
        return mapErrnoToStatus(errno, "Failed to rename temp JPEG to " + outPath);
    }
    tmpGuard.release();
    fsyncParentDirectory(std::filesystem::path(outPath).parent_path());
    return Status::success();
}

}  // namespace

uint64_t requiredStitchBytes(
    uint64_t framesBytes,
    int32_t canvasWidth,
    int32_t canvasHeight
) noexcept {
    if (canvasWidth <= 0 || canvasHeight <= 0) {
        return framesBytes + kPreflightFreeSpaceOverheadBytes;
    }
    const double canvasPixels = static_cast<double>(canvasWidth) * static_cast<double>(canvasHeight);
    const auto scratchBytes = static_cast<uint64_t>(std::ceil(kPreflightCanvasBytesMultiplier * canvasPixels));
    return framesBytes + scratchBytes + kPreflightFreeSpaceOverheadBytes;
}

Result<uint64_t> queryAvailableDiskBytes(const std::string& probePath) {
    if (probePath.empty()) {
        return Result<uint64_t>::failure(StitchErrorCode::INVALID_REQUEST, "probePath is empty");
    }
    std::error_code ec;
    std::filesystem::path probe(probePath);
    while (!probe.empty() && !std::filesystem::exists(probe, ec)) {
        const std::filesystem::path parent = probe.parent_path();
        if (parent == probe) {
            break;
        }
        probe = parent;
    }
    if (probe.empty() || !std::filesystem::exists(probe, ec)) {
        probe = std::filesystem::current_path(ec);
        if (ec) {
            return Result<uint64_t>::failure(
                StitchErrorCode::IO_ERROR,
                "Unable to resolve filesystem path for free-space check"
            );
        }
    }

    const std::filesystem::space_info info = std::filesystem::space(probe, ec);
    if (ec) {
        return Result<uint64_t>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to query disk free space at " + probe.string() + ": " + ec.message()
        );
    }
    return Result<uint64_t>::success(static_cast<uint64_t>(info.available));
}

Result<uint64_t> computeTotalFileBytes(const std::vector<std::string>& paths) {
    uint64_t total = 0;
    std::error_code ec;
    for (const std::string& p : paths) {
        if (p.empty()) {
            continue;
        }
        const uintmax_t sz = std::filesystem::file_size(p, ec);
        if (ec) {
            return Result<uint64_t>::failure(
                StitchErrorCode::IO_ERROR,
                "Failed to read file size for " + p + ": " + ec.message()
            );
        }
        total += static_cast<uint64_t>(sz);
    }
    return Result<uint64_t>::success(total);
}

Status checkPreflightFreeSpace(
    const std::string& probePath,
    uint64_t framesBytes,
    int32_t canvasWidth,
    int32_t canvasHeight,
    const FreeSpaceFn& freeSpaceFn
) {
    const Result<uint64_t> availRes =
        freeSpaceFn ? freeSpaceFn(probePath) : queryAvailableDiskBytes(probePath);
    if (!availRes.ok) {
        return Status::failure(availRes.errorCode, availRes.errorMessage);
    }
    const uint64_t needed = requiredStitchBytes(framesBytes, canvasWidth, canvasHeight);
    if (availRes.value < needed) {
        const double availMb = static_cast<double>(availRes.value) / (1024.0 * 1024.0);
        const double neededMb = static_cast<double>(needed) / (1024.0 * 1024.0);
        return Status::failure(
            StitchErrorCode::NO_SPACE,
            "Insufficient free storage: available=" + std::to_string(static_cast<int64_t>(availMb)) +
                " MiB, required=" + std::to_string(static_cast<int64_t>(std::ceil(neededMb))) + " MiB"
        );
    }
    return Status::success();
}

Status encodeFromTiles(
    const TileGridSpec& grid,
    const std::string& tilesDir,
    const std::string& outPath,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments,
    const EncodeProgressFn& progressCb,
    const CancelCheckFn& cancelCheck
) {
    if (tilesDir.empty() || outPath.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "tilesDir and outPath must be non-empty");
    }
    if (grid.canvasW <= 0 || grid.canvasH <= 0 || grid.tileRows <= 0 || grid.tileCols <= 0 ||
        grid.tiles.size() != static_cast<std::size_t>(grid.tileRows) * static_cast<std::size_t>(grid.tileCols)) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid TileGridSpec dimensions");
    }
    if (quality < kMinJpegQuality || quality > kMaxJpegQuality) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "jpegQuality out of supported range [50, 100]: " + std::to_string(quality)
        );
    }
    const Status segSt = validateApp1Segments(app1Segments);
    if (!segSt.ok) {
        return segSt;
    }

    // Group tiles by row and verify exact non-overlapping coverage of [0, Wc) x [0, Hc).
    std::vector<std::vector<const BlendTile*>> rows(static_cast<std::size_t>(grid.tileRows));
    for (const BlendTile& t : grid.tiles) {
        if (t.row < 0 || t.row >= grid.tileRows || t.col < 0 || t.col >= grid.tileCols ||
            t.core.width <= 0 || t.core.height <= 0 || t.fileName.empty()) {
            return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid tile entry in TileGridSpec");
        }
        rows[static_cast<std::size_t>(t.row)].push_back(&t);
    }

    int32_t yCursor = 0;
    int32_t maxBandH = 0;
    for (int32_t r = 0; r < grid.tileRows; ++r) {
        auto& rowTiles = rows[static_cast<std::size_t>(r)];
        if (static_cast<int32_t>(rowTiles.size()) != grid.tileCols) {
            return Status::failure(StitchErrorCode::INVALID_REQUEST, "Incomplete tile row in TileGridSpec");
        }
        std::sort(rowTiles.begin(), rowTiles.end(), [](const BlendTile* a, const BlendTile* b) {
            return a->col < b->col;
        });
        const int32_t expectedH = rowTiles[0]->core.height;
        int32_t xCursor = 0;
        for (const BlendTile* t : rowTiles) {
            if (t->core.y != yCursor || t->core.height != expectedH || t->core.x != xCursor) {
                return Status::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Tile cores do not form a contiguous row partition"
                );
            }
            xCursor += t->core.width;
        }
        if (xCursor != grid.canvasW) {
            return Status::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Tile row width does not sum to canvasW"
            );
        }
        yCursor += expectedH;
        maxBandH = std::max(maxBandH, expectedH);
    }
    if (yCursor != grid.canvasH) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Tile row heights do not sum to canvasH"
        );
    }

    const std::filesystem::path parent = std::filesystem::path(outPath).parent_path();
    if (!parent.empty()) {
        const Status dirSt = ensureDirectory(parent.string());
        if (!dirSt.ok) {
            return dirSt;
        }
    }

    const std::string tmpPath = outPath + ".tmp." + std::to_string(static_cast<long>(::getpid()));
    TempFileGuard tmpGuard(tmpPath);

    EncodePodState st;
    st.fp = std::fopen(tmpPath.c_str(), "wb");
    if (st.fp == nullptr) {
        return mapErrnoToStatus(errno, "Failed to open output JPEG temp file " + tmpPath);
    }

    StitchErrorCode jpegCode = StitchErrorCode::IO_ERROR;
    std::string jpegErr;
    if (!beginJpegEncodePod(st, grid.canvasW, grid.canvasH, quality, app1Segments, false, jpegCode, jpegErr)) {
        return Status::failure(jpegCode, jpegErr);
    }

    // Allocate ONE reusable band buffer sized (maxBandH x canvasW x 3) for the entire encode.
    const std::size_t rowBytes =
        static_cast<std::size_t>(grid.canvasW) * static_cast<std::size_t>(kTileRgbChannels);
    std::vector<uint8_t> bandBuf(static_cast<std::size_t>(maxBandH) * rowBytes, 0);
    std::vector<JSAMPROW> scanlinePtrs(static_cast<std::size_t>(kJpegWriteChunkRows));

    for (int32_t r = 0; r < grid.tileRows; ++r) {
        if (cancelCheck && cancelCheck()) {
            return Status::failure(StitchErrorCode::CANCELLED, "JPEG encode cancelled");
        }
        checkCancelled();

        const auto& rowTiles = rows[static_cast<std::size_t>(r)];
        const int32_t bandH = rowTiles[0]->core.height;

        std::vector<ScopedFd> fds;
        fds.reserve(rowTiles.size());
        for (const BlendTile* t : rowTiles) {
            const std::string tilePath = (std::filesystem::path(tilesDir) / t->fileName).string();
            const int fd = ::open(tilePath.c_str(), O_RDONLY);
            if (fd < 0) {
                return mapErrnoToStatus(errno, "Failed to open tile file " + tilePath);
            }
            fds.emplace_back(fd);
        }

        // Assemble this horizontal canvas band from tile FDs via positional pread.
        for (int32_t ly = 0; ly < bandH; ++ly) {
            uint8_t* bandRow = bandBuf.data() + static_cast<std::size_t>(ly) * rowBytes;
            for (std::size_t cIdx = 0; cIdx < rowTiles.size(); ++cIdx) {
                const BlendTile* t = rowTiles[cIdx];
                const std::size_t tileRowBytes =
                    static_cast<std::size_t>(t->core.width) * static_cast<std::size_t>(kTileRgbChannels);
                const off_t fileOffset = static_cast<off_t>(ly) * static_cast<off_t>(tileRowBytes);
                uint8_t* dst = bandRow + static_cast<std::size_t>(t->core.x) * kTileRgbChannels;
                int readErr = 0;
                if (!preadAll(fds[cIdx].get(), dst, tileRowBytes, fileOffset, readErr)) {
                    return mapErrnoToStatus(readErr, "Failed to read tile rows from " + t->fileName);
                }
            }
        }
        fds.clear();

        // Stream band scanlines to libjpeg-turbo in chunks of up to 32 rows.
        int32_t writtenRows = 0;
        while (writtenRows < bandH) {
            if (cancelCheck && cancelCheck()) {
                return Status::failure(StitchErrorCode::CANCELLED, "JPEG encode cancelled");
            }
            checkCancelled();

            const int32_t batch = std::min(kJpegWriteChunkRows, bandH - writtenRows);
            for (int32_t k = 0; k < batch; ++k) {
                scanlinePtrs[static_cast<std::size_t>(k)] =
                    bandBuf.data() + static_cast<std::size_t>(writtenRows + k) * rowBytes;
            }
            if (!writeScanlineBatchPod(
                    st, scanlinePtrs.data(), static_cast<JDIMENSION>(batch), jpegCode, jpegErr)) {
                return Status::failure(jpegCode, jpegErr);
            }
            writtenRows += batch;
        }

        if (progressCb) {
            progressCb(r + 1, grid.tileRows);
        }
    }

    if (!finishJpegEncodePod(st, jpegCode, jpegErr)) {
        return Status::failure(jpegCode, jpegErr);
    }

    return finalizeOutputFile(st, tmpGuard, outPath);
}

Status encodeFromTiles(
    const std::string& gridJsonPath,
    const std::string& tilesDir,
    const std::string& outPath,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments,
    const EncodeProgressFn& progressCb,
    const CancelCheckFn& cancelCheck
) {
    const auto gridRes = loadTileGridJson(gridJsonPath);
    if (!gridRes.ok) {
        return Status::failure(gridRes.errorCode, gridRes.errorMessage);
    }
    return encodeFromTiles(
        gridRes.value,
        tilesDir,
        outPath,
        quality,
        app1Segments,
        progressCb,
        cancelCheck
    );
}

Status encodeImageToJpeg(
    const cv::Mat& image8Uc3,
    bool isBgr,
    const std::string& outPath,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments
) {
    if (image8Uc3.empty() || image8Uc3.type() != CV_8UC3) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "encodeImageToJpeg requires non-empty CV_8UC3 matrix"
        );
    }
    if (outPath.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "outPath must be non-empty");
    }
    if (quality < kMinJpegQuality || quality > kMaxJpegQuality) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "jpegQuality out of supported range [50, 100]"
        );
    }
    const Status segSt = validateApp1Segments(app1Segments);
    if (!segSt.ok) {
        return segSt;
    }

    const std::filesystem::path parent = std::filesystem::path(outPath).parent_path();
    if (!parent.empty()) {
        const Status dirSt = ensureDirectory(parent.string());
        if (!dirSt.ok) {
            return dirSt;
        }
    }

    cv::Mat rgbMat;
    if (isBgr) {
        cv::cvtColor(image8Uc3, rgbMat, cv::COLOR_BGR2RGB);
    } else if (!image8Uc3.isContinuous()) {
        rgbMat = image8Uc3.clone();
    } else {
        rgbMat = image8Uc3;
    }

    const std::string tmpPath = outPath + ".tmp." + std::to_string(static_cast<long>(::getpid()));
    TempFileGuard tmpGuard(tmpPath);

    EncodePodState st;
    st.fp = std::fopen(tmpPath.c_str(), "wb");
    if (st.fp == nullptr) {
        return mapErrnoToStatus(errno, "Failed to open JPEG temp file " + tmpPath);
    }

    StitchErrorCode jpegCode = StitchErrorCode::IO_ERROR;
    std::string jpegErr;
    if (!beginJpegEncodePod(st, rgbMat.cols, rgbMat.rows, quality, app1Segments, false, jpegCode, jpegErr)) {
        return Status::failure(jpegCode, jpegErr);
    }

    std::vector<JSAMPROW> rowPtrs(static_cast<std::size_t>(kJpegWriteChunkRows));
    int32_t y = 0;
    while (y < rgbMat.rows) {
        const int32_t batch = std::min(kJpegWriteChunkRows, rgbMat.rows - y);
        for (int32_t k = 0; k < batch; ++k) {
            rowPtrs[static_cast<std::size_t>(k)] = rgbMat.ptr<uint8_t>(y + k);
        }
        if (!writeScanlineBatchPod(
                st, rowPtrs.data(), static_cast<JDIMENSION>(batch), jpegCode, jpegErr)) {
            return Status::failure(jpegCode, jpegErr);
        }
        y += batch;
    }

    if (!finishJpegEncodePod(st, jpegCode, jpegErr)) {
        return Status::failure(jpegCode, jpegErr);
    }

    return finalizeOutputFile(st, tmpGuard, outPath);
}

struct StreamingJpegWriter::Impl {
    EncodePodState st;
    TempFileGuard tmpGuard;
    std::string outPath;
    int32_t width = 0;
    int32_t height = 0;
    int32_t rowsWritten = 0;
    bool opened = false;
    bool finished = false;
    std::vector<JSAMPROW> rowPtrs;
};

StreamingJpegWriter::StreamingJpegWriter() : impl_(new Impl()) {}

StreamingJpegWriter::~StreamingJpegWriter() {
    delete impl_;
    impl_ = nullptr;
}

Status StreamingJpegWriter::open(
    const std::string& outPath,
    int32_t width,
    int32_t height,
    int32_t quality,
    const std::vector<App1Segment>& app1Segments,
    bool writeJfifWhenNoApp1
) {
    if (impl_->opened) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "StreamingJpegWriter is already open");
    }
    if (outPath.empty() || width <= 0 || height <= 0) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid StreamingJpegWriter parameters");
    }
    if (quality < kMinJpegQuality || quality > kMaxJpegQuality) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "jpegQuality out of range [50, 100]");
    }
    const Status segSt = validateApp1Segments(app1Segments);
    if (!segSt.ok) {
        return segSt;
    }

    const std::filesystem::path parent = std::filesystem::path(outPath).parent_path();
    if (!parent.empty()) {
        const Status dirSt = ensureDirectory(parent.string());
        if (!dirSt.ok) {
            return dirSt;
        }
    }

    const std::string tmpPath = outPath + ".tmp." + std::to_string(static_cast<long>(::getpid()));
    impl_->tmpGuard = TempFileGuard(tmpPath);
    impl_->outPath = outPath;
    impl_->width = width;
    impl_->height = height;
    impl_->rowsWritten = 0;
    impl_->finished = false;
    impl_->rowPtrs.resize(static_cast<std::size_t>(kJpegWriteChunkRows));

    impl_->st.fp = std::fopen(tmpPath.c_str(), "wb");
    if (impl_->st.fp == nullptr) {
        return mapErrnoToStatus(errno, "Failed to open streaming JPEG temp file " + tmpPath);
    }

    const bool writeJfif = writeJfifWhenNoApp1 && app1Segments.empty();
    StitchErrorCode jpegCode = StitchErrorCode::IO_ERROR;
    std::string jpegErr;
    if (!beginJpegEncodePod(
            impl_->st, width, height, quality, app1Segments, writeJfif, jpegCode, jpegErr)) {
        return Status::failure(jpegCode, jpegErr);
    }

    impl_->opened = true;
    return Status::success();
}

Status StreamingJpegWriter::writeRgbRows(
    const uint8_t* rgbData,
    int32_t numRows,
    int32_t strideBytes
) {
    if (!impl_->opened || impl_->finished) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "StreamingJpegWriter is not writable");
    }
    if (numRows < 0 || impl_->rowsWritten + numRows > impl_->height) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "StreamingJpegWriter row count exceeds image height"
        );
    }
    if (numRows == 0) {
        return Status::success();
    }
    const int32_t minStride = impl_->width * kTileRgbChannels;
    if (rgbData == nullptr || strideBytes < minStride) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "Invalid RGB row buffer or stride");
    }

    StitchErrorCode jpegCode = StitchErrorCode::IO_ERROR;
    std::string jpegErr;
    int32_t offsetRows = 0;
    while (offsetRows < numRows) {
        const int32_t batch = std::min(kJpegWriteChunkRows, numRows - offsetRows);
        for (int32_t k = 0; k < batch; ++k) {
            const uint8_t* rowPtr =
                rgbData + static_cast<std::size_t>(offsetRows + k) * static_cast<std::size_t>(strideBytes);
            impl_->rowPtrs[static_cast<std::size_t>(k)] = const_cast<uint8_t*>(rowPtr);
        }
        if (!writeScanlineBatchPod(
                impl_->st, impl_->rowPtrs.data(), static_cast<JDIMENSION>(batch), jpegCode, jpegErr)) {
            return Status::failure(jpegCode, jpegErr);
        }
        offsetRows += batch;
    }

    impl_->rowsWritten += numRows;
    return Status::success();
}

Status StreamingJpegWriter::finish() {
    if (!impl_->opened || impl_->finished) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "StreamingJpegWriter is not open");
    }
    if (impl_->rowsWritten != impl_->height) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "StreamingJpegWriter finished before writing all rows"
        );
    }

    StitchErrorCode jpegCode = StitchErrorCode::IO_ERROR;
    std::string jpegErr;
    if (!finishJpegEncodePod(impl_->st, jpegCode, jpegErr)) {
        return Status::failure(jpegCode, jpegErr);
    }
    impl_->finished = true;
    return finalizeOutputFile(impl_->st, impl_->tmpGuard, impl_->outPath);
}

}  // namespace spherecam
