#include "spherecam/proxy.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <utility>
#include <vector>

#include "spherecam/frames.hpp"
#include "spherecam/jpeg_region.hpp"
#include "spherecam/jpeg_writer.hpp"
#include "spherecam/xmp.hpp"

namespace spherecam {
namespace {

// Supported libjpeg-turbo DCT reduction denominators ordered largest-reduction-first.
constexpr std::array<int32_t, 4> kDctReductions = {8, 4, 2, 1};

}  // namespace

int32_t chooseProxyDecodeScaleDenom(int32_t fullWidth) noexcept {
    if (fullWidth <= kMaxViewerProxyWidth) {
        return 1;
    }
    const int32_t targetMinW = kMaxViewerProxyWidth;
    for (const int32_t denom : kDctReductions) {
        // libjpeg output_width for 1/denom rounds up: (fullWidth + denom - 1) / denom.
        const int32_t scaledW = (fullWidth + denom - 1) / denom;
        if (scaledW >= targetMinW) {
            return denom;
        }
    }
    return 1;
}

Result<ProxyGenerationResult> generateProxyAndThumb(
    const std::string& panoJpegPath,
    const std::string& viewerProxyPath,
    const std::string& thumbPath,
    const std::string& software,
    int32_t sourcePhotosCount,
    std::optional<double> poseHeadingDeg
) {
    if (panoJpegPath.empty() || viewerProxyPath.empty() || thumbPath.empty()) {
        return Result<ProxyGenerationResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Proxy/thumbnail paths must be non-empty"
        );
    }

    const Result<JpegDimensions> dimRes = jpegSize(panoJpegPath);
    if (!dimRes.ok) {
        return Result<ProxyGenerationResult>::failure(dimRes.errorCode, dimRes.errorMessage);
    }
    const int32_t fullW = dimRes.value.width;
    const int32_t fullH = dimRes.value.height;
    if (fullW <= 0 || fullH <= 0 || (fullW % 2) != 0 || fullH != fullW / 2) {
        return Result<ProxyGenerationResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Panorama JPEG dimensions must be 2:1 even integers"
        );
    }

    const int32_t scaleDenom = chooseProxyDecodeScaleDenom(fullW);
    Result<cv::Mat> decRes = decodeRegion(
        panoJpegPath,
        cv::Rect(0, 0, fullW, fullH),
        scaleDenom
    );
    if (!decRes.ok) {
        return Result<ProxyGenerationResult>::failure(decRes.errorCode, decRes.errorMessage);
    }

    const int32_t proxyW = std::min(fullW, kMaxViewerProxyWidth);
    const int32_t proxyH = proxyW / 2;

    cv::Mat proxyBgr;
    if (decRes.value.cols == proxyW && decRes.value.rows == proxyH) {
        proxyBgr = std::move(decRes.value);
    } else {
        cv::resize(decRes.value, proxyBgr, cv::Size(proxyW, proxyH), 0.0, 0.0, cv::INTER_AREA);
    }
    decRes.value.release();

    GpanoXmpParams xmpParams;
    xmpParams.canvasWidth = proxyW;
    xmpParams.canvasHeight = proxyH;
    xmpParams.software = software;
    xmpParams.sourcePhotosCount = sourcePhotosCount;
    xmpParams.poseHeadingDeg = poseHeadingDeg;
    const auto xmpRes = buildGpanoXmpApp1Payload(xmpParams);
    if (!xmpRes.ok) {
        return Result<ProxyGenerationResult>::failure(xmpRes.errorCode, xmpRes.errorMessage);
    }

    const std::vector<App1Segment> proxySegments = {App1Segment{xmpRes.value}};
    const Status proxySt = encodeImageToJpeg(
        proxyBgr,
        true,
        viewerProxyPath,
        kViewerProxyJpegQuality,
        proxySegments
    );
    if (!proxySt.ok) {
        return Result<ProxyGenerationResult>::failure(proxySt.errorCode, proxySt.errorMessage);
    }

    cv::Mat thumbBgr;
    cv::resize(proxyBgr, thumbBgr, cv::Size(kThumbnailWidth, kThumbnailHeight), 0.0, 0.0, cv::INTER_AREA);
    proxyBgr.release();

    const Status thumbSt = encodeImageToJpeg(
        thumbBgr,
        true,
        thumbPath,
        kThumbnailJpegQuality
    );
    thumbBgr.release();
    if (!thumbSt.ok) {
        return Result<ProxyGenerationResult>::failure(thumbSt.errorCode, thumbSt.errorMessage);
    }

    ProxyGenerationResult out;
    out.proxyWidth = proxyW;
    out.proxyHeight = proxyH;
    out.thumbWidth = kThumbnailWidth;
    out.thumbHeight = kThumbnailHeight;
    out.decodeScaleDenom = scaleDenom;
    return Result<ProxyGenerationResult>::success(std::move(out));
}

}  // namespace spherecam
