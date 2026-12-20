#include "spherecam/jpeg_region.hpp"

#include <algorithm>
#include <array>
#include <csetjmp>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

#include <jpeglib.h>
#include <jerror.h>

namespace spherecam {
namespace {

// Full equirectangular horizontal span in degrees.
constexpr double kFullSphereDeg = 360.0;
// Pi and radian->degree conversion factor.
constexpr double kPi = 3.14159265358979323846;
constexpr double kRadToDeg = 180.0 / kPi;
// Candidate DCT denominators ordered largest-reduction-first.
constexpr std::array<int32_t, 4> kScaleDenoms = {8, 4, 2, 1};
// Horizontal extra padding (in scaled pixels, >= 1 iMCU) around the requested region so
// libjpeg-turbo fancy chroma upsampling has identical neighbor context to a full decode.
constexpr int32_t kFancyChromaPadPx = 16;
// Number of bytes per BGR pixel.
constexpr int32_t kBgrChannels = 3;

struct LibjpegErrorMgr {
    jpeg_error_mgr pub;
    std::jmp_buf setjmpBuf;
    char message[JMSG_LENGTH_MAX];
    bool triggered;
};

void onLibjpegErrorExit(j_common_ptr cinfo) {
    auto* err = reinterpret_cast<LibjpegErrorMgr*>(cinfo->err);
    err->triggered = true;
    (*cinfo->err->format_message)(cinfo, err->message);
    std::longjmp(err->setjmpBuf, 1);
}

void onLibjpegEmitMessage(j_common_ptr cinfo, int msgLevel) {
    if (msgLevel >= 0) {
        return;
    }
    // Fail on data-corruption warnings (e.g., truncated streams or invalid Huffman codes),
    // ignoring benign trailing padding after EOI.
    if (cinfo->err->msg_code == JWRN_EXTRANEOUS_DATA) {
        return;
    }
    auto* err = reinterpret_cast<LibjpegErrorMgr*>(cinfo->err);
    err->triggered = true;
    (*cinfo->err->format_message)(cinfo, err->message);
    std::longjmp(err->setjmpBuf, 1);
}

bool isValidScaleDenom(int32_t denom) noexcept {
    return denom == 1 || denom == 2 || denom == 4 || denom == 8;
}

void copyRowToBgr8(
    const uint8_t* srcRow,
    int32_t localSkipPx,
    int32_t widthPx,
    int32_t channels,
    bool isCmyk,
    uint8_t* dstBgr
) noexcept {
    if (!isCmyk && channels == kBgrChannels) {
        std::memcpy(
            dstBgr,
            srcRow + static_cast<std::size_t>(localSkipPx) * kBgrChannels,
            static_cast<std::size_t>(widthPx) * kBgrChannels
        );
        return;
    }
    if (isCmyk && channels == 4) {
        const uint8_t* s = srcRow + static_cast<std::size_t>(localSkipPx) * 4;
        for (int32_t x = 0; x < widthPx; ++x) {
            // Standard inverted CMYK stored by Adobe/Photoshop JPEGs -> RGB -> BGR.
            const uint32_t c = s[x * 4 + 0];
            const uint32_t m = s[x * 4 + 1];
            const uint32_t y = s[x * 4 + 2];
            const uint32_t k = s[x * 4 + 3];
            dstBgr[x * 3 + 2] = static_cast<uint8_t>((c * k + 127U) / 255U);
            dstBgr[x * 3 + 1] = static_cast<uint8_t>((m * k + 127U) / 255U);
            dstBgr[x * 3 + 0] = static_cast<uint8_t>((y * k + 127U) / 255U);
        }
        return;
    }
    const uint8_t* s = srcRow + static_cast<std::size_t>(localSkipPx);
    for (int32_t x = 0; x < widthPx; ++x) {
        const uint8_t g = s[x];
        dstBgr[x * 3 + 0] = g;
        dstBgr[x * 3 + 1] = g;
        dstBgr[x * 3 + 2] = g;
    }
}

struct DecodeStatePod {
    FILE* fp = nullptr;
    jpeg_decompress_struct cinfo{};
    LibjpegErrorMgr jerr{};
    std::vector<uint8_t> rowBuf;
    bool cinfoInitialized = false;

    ~DecodeStatePod() {
        if (cinfoInitialized) {
            jpeg_destroy_decompress(&cinfo);
            cinfoInitialized = false;
        }
        if (fp != nullptr) {
            std::fclose(fp);
            fp = nullptr;
        }
    }
};

bool runJpegDecodePod(
    DecodeStatePod& st,
    const cv::Rect& rectFullRes,
    int32_t scaleDenom,
    bool usePartialCrop,
    DecodedJpegRegion& out,
    std::string& outError,
    StitchErrorCode& outCode
) {
    st.cinfo.err = jpeg_std_error(&st.jerr.pub);
    st.jerr.pub.error_exit = onLibjpegErrorExit;
    st.jerr.pub.emit_message = onLibjpegEmitMessage;
    st.jerr.message[0] = '\0';
    st.jerr.triggered = false;

    if (setjmp(st.jerr.setjmpBuf) != 0) {
        outCode = StitchErrorCode::IO_ERROR;
        outError = st.jerr.message[0] != '\0'
            ? std::string("libjpeg decode error: ") + st.jerr.message
            : std::string("libjpeg decode error");
        return false;
    }

    jpeg_create_decompress(&st.cinfo);
    st.cinfoInitialized = true;
    jpeg_stdio_src(&st.cinfo, st.fp);

    if (jpeg_read_header(&st.cinfo, TRUE) != JPEG_HEADER_OK) {
        outCode = StitchErrorCode::IO_ERROR;
        outError = "Failed to read JPEG header";
        return false;
    }

    const int32_t fullW = static_cast<int32_t>(st.cinfo.image_width);
    const int32_t fullH = static_cast<int32_t>(st.cinfo.image_height);
    if (fullW <= 0 || fullH <= 0) {
        outCode = StitchErrorCode::IO_ERROR;
        outError = "JPEG image has invalid dimensions";
        return false;
    }

    const cv::Rect clampedFull = rectFullRes & cv::Rect(0, 0, fullW, fullH);
    if (clampedFull.empty()) {
        outCode = StitchErrorCode::INVALID_REQUEST;
        outError = "Requested region does not intersect JPEG bounds";
        return false;
    }

    const bool isCmyk =
        (st.cinfo.jpeg_color_space == JCS_CMYK || st.cinfo.jpeg_color_space == JCS_YCCK);
    st.cinfo.out_color_space = isCmyk ? JCS_CMYK : JCS_EXT_BGR;
    st.cinfo.scale_num = 1;
    st.cinfo.scale_denom = static_cast<unsigned int>(scaleDenom);
    st.cinfo.do_fancy_upsampling = TRUE;
    st.cinfo.dct_method = JDCT_ISLOW;

    jpeg_start_decompress(&st.cinfo);

    const int32_t scaledW = static_cast<int32_t>(st.cinfo.output_width);
    const int32_t scaledH = static_cast<int32_t>(st.cinfo.output_height);
    if (scaledW <= 0 || scaledH <= 0) {
        outCode = StitchErrorCode::IO_ERROR;
        outError = "Invalid scaled dimensions from libjpeg-turbo";
        return false;
    }

    const double sx = static_cast<double>(scaledW) / static_cast<double>(fullW);
    const double sy = static_cast<double>(scaledH) / static_cast<double>(fullH);
    const int32_t sx0 = std::clamp(static_cast<int32_t>(std::floor(clampedFull.x * sx)), 0, scaledW - 1);
    const int32_t sy0 = std::clamp(static_cast<int32_t>(std::floor(clampedFull.y * sy)), 0, scaledH - 1);
    const int32_t sx1 = std::clamp(
        static_cast<int32_t>(std::ceil((clampedFull.x + clampedFull.width) * sx)),
        sx0 + 1,
        scaledW
    );
    const int32_t sy1 = std::clamp(
        static_cast<int32_t>(std::ceil((clampedFull.y + clampedFull.height) * sy)),
        sy0 + 1,
        scaledH
    );
    const int32_t sw = sx1 - sx0;
    const int32_t sh = sy1 - sy0;

    int32_t localSkipPx = sx0;
    if (usePartialCrop && st.cinfo.data_precision == 8 && !st.cinfo.raw_data_out) {
        const int32_t reqX = std::max(0, sx0 - kFancyChromaPadPx);
        const int32_t reqEnd = std::min(scaledW, sx1 + kFancyChromaPadPx);
        JDIMENSION cropX = static_cast<JDIMENSION>(reqX);
        JDIMENSION cropW = static_cast<JDIMENSION>(reqEnd - reqX);
        jpeg_crop_scanline(&st.cinfo, &cropX, &cropW);
        localSkipPx = sx0 - static_cast<int32_t>(cropX);
    }

    const int32_t outComp = st.cinfo.output_components;
    const int32_t rowWidth = static_cast<int32_t>(st.cinfo.output_width);
    if (localSkipPx < 0 || localSkipPx + sw > rowWidth) {
        outCode = StitchErrorCode::INTERNAL_ERROR;
        outError = "Scanline crop bounds exceeded output row width";
        return false;
    }

    st.rowBuf.resize(static_cast<std::size_t>(rowWidth) * static_cast<std::size_t>(outComp));
    JSAMPROW rowPtr[1] = {st.rowBuf.data()};

    out.fullSize = cv::Size(fullW, fullH);
    out.scaledFullSize = cv::Size(scaledW, scaledH);
    out.scaledRect = cv::Rect(sx0, sy0, sw, sh);
    out.scaleDenom = scaleDenom;
    out.linearScaleX = sx;
    out.linearScaleY = sy;
    out.bgr8.create(sh, sw, CV_8UC3);

    if (sy0 > 0) {
        if (usePartialCrop && st.cinfo.data_precision == 8) {
            jpeg_skip_scanlines(&st.cinfo, static_cast<JDIMENSION>(sy0));
        } else {
            while (static_cast<int32_t>(st.cinfo.output_scanline) < sy0) {
                if (jpeg_read_scanlines(&st.cinfo, rowPtr, 1) != 1) {
                    outCode = StitchErrorCode::IO_ERROR;
                    outError = "Truncated JPEG scanlines while skipping header rows";
                    return false;
                }
            }
        }
    }

    for (int32_t r = 0; r < sh; ++r) {
        checkCancelled();
        if (jpeg_read_scanlines(&st.cinfo, rowPtr, 1) != 1) {
            outCode = StitchErrorCode::IO_ERROR;
            outError = "Truncated JPEG scanlines while reading target region";
            return false;
        }
        copyRowToBgr8(
            st.rowBuf.data(),
            localSkipPx,
            sw,
            outComp,
            isCmyk,
            out.bgr8.ptr<uint8_t>(r)
        );
    }

    const JDIMENSION remaining = st.cinfo.output_height - st.cinfo.output_scanline;
    if (remaining > 0) {
        if (usePartialCrop && st.cinfo.data_precision == 8) {
            jpeg_skip_scanlines(&st.cinfo, remaining);
        } else {
            while (st.cinfo.output_scanline < st.cinfo.output_height) {
                if (jpeg_read_scanlines(&st.cinfo, rowPtr, 1) != 1) {
                    outCode = StitchErrorCode::IO_ERROR;
                    outError = "Truncated JPEG scanlines while finishing image";
                    return false;
                }
            }
        }
    }

    jpeg_finish_decompress(&st.cinfo);
    return true;
}

}  // namespace

int32_t chooseScaleDenom(
    int32_t canvasWidth,
    int32_t frameWidthPx,
    double frameHFovDeg
) noexcept {
    if (canvasWidth <= 0 || frameWidthPx <= 0 ||
        !std::isfinite(frameHFovDeg) || frameHFovDeg <= 0.0) {
        return 1;
    }
    const double canvasPxPerDeg = static_cast<double>(canvasWidth) / kFullSphereDeg;
    const double minSrcPxPerDeg = kMinSourceResolutionRatio * canvasPxPerDeg;

    for (const int32_t denom : kScaleDenoms) {
        const double srcPxPerDeg =
            (static_cast<double>(frameWidthPx) / static_cast<double>(denom)) / frameHFovDeg;
        if (srcPxPerDeg >= minSrcPxPerDeg) {
            return denom;
        }
    }
    return 1;
}

double computeHFovDeg(int32_t frameWidthPx, double focalFullPx) noexcept {
    if (frameWidthPx <= 0 || !std::isfinite(focalFullPx) || focalFullPx <= 0.0) {
        return 0.0;
    }
    return 2.0 * std::atan((0.5 * static_cast<double>(frameWidthPx)) / focalFullPx) * kRadToDeg;
}

Result<DecodedJpegRegion> decodeRegionWithMeta(
    const std::string& path,
    const cv::Rect& rectFullRes,
    int32_t scaleDenom
) {
    checkCancelled();
    if (path.empty()) {
        return Result<DecodedJpegRegion>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "JPEG path is empty"
        );
    }
    if (!isValidScaleDenom(scaleDenom)) {
        return Result<DecodedJpegRegion>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "scaleDenom must be in {1, 2, 4, 8}"
        );
    }
    if (rectFullRes.width <= 0 || rectFullRes.height <= 0) {
        return Result<DecodedJpegRegion>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "rectFullRes width and height must be > 0"
        );
    }

    DecodeStatePod st;
    st.fp = std::fopen(path.c_str(), "rb");
    if (st.fp == nullptr) {
        return Result<DecodedJpegRegion>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to open JPEG file: " + path
        );
    }

    DecodedJpegRegion result;
    std::string errMsg;
    StitchErrorCode errCode = StitchErrorCode::IO_ERROR;
    if (runJpegDecodePod(st, rectFullRes, scaleDenom, true, result, errMsg, errCode)) {
        return Result<DecodedJpegRegion>::success(std::move(result));
    }
    if (errCode == StitchErrorCode::INVALID_REQUEST) {
        return Result<DecodedJpegRegion>::failure(errCode, errMsg);
    }

    // Fallback: retry once reading full-width rows without jpeg_crop_scanline / skip_scanlines
    // ONLY if the failure came from an unsupported crop configuration (rewind first).
    if (errMsg.find("not implemented") != std::string::npos ||
        errMsg.find("Unsupported") != std::string::npos) {
        if (st.cinfoInitialized) {
            jpeg_destroy_decompress(&st.cinfo);
            st.cinfoInitialized = false;
        }
        std::rewind(st.fp);
        DecodedJpegRegion fallbackResult;
        std::string fallbackErr;
        StitchErrorCode fallbackCode = StitchErrorCode::IO_ERROR;
        if (runJpegDecodePod(
                st, rectFullRes, scaleDenom, false, fallbackResult, fallbackErr, fallbackCode)) {
            return Result<DecodedJpegRegion>::success(std::move(fallbackResult));
        }
        return Result<DecodedJpegRegion>::failure(fallbackCode, fallbackErr + " (" + path + ")");
    }

    return Result<DecodedJpegRegion>::failure(errCode, errMsg + " (" + path + ")");
}

Result<cv::Mat> decodeRegion(
    const std::string& path,
    const cv::Rect& rectFullRes,
    int32_t scaleDenom
) {
    auto res = decodeRegionWithMeta(path, rectFullRes, scaleDenom);
    if (!res.ok) {
        return Result<cv::Mat>::failure(res.errorCode, res.errorMessage);
    }
    return Result<cv::Mat>::success(std::move(res.value.bgr8));
}

}  // namespace spherecam
