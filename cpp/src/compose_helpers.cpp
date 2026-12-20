#include "compose_helpers.hpp"

#include <nlohmann/json.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <filesystem>
#include <limits>
#include <string_view>

namespace spherecam {
namespace detail {
namespace {

// Minimum forward camera z when projecting canvas rays back into source pixel coordinates.
constexpr double kMinProjZ = 1e-4;
// Bilinear upsample threshold matching Requirement 3 (threshold at 128 on [0..255] scale).
constexpr double kMaskUpsampleThreshold = 128.0;
// Seam mask dilation kernel dimensions (3x3 -> >= 1 px overlap).
constexpr int32_t kMaskDilateKernelPx = 3;
// Max float clamp before casting gain-scaled BGR values to int16_t.
constexpr double kMaxSigned16Clamp = 32767.0;
// JSON indent width for blend.json.
constexpr int kBlendJsonIndent = 2;

}  // namespace

int64_t expectedTileByteSize(const BlendTile& tile) noexcept {
    return static_cast<int64_t>(tile.core.width) *
           static_cast<int64_t>(tile.core.height) *
           static_cast<int64_t>(kTileRgbChannels);
}

bool isTileFileComplete(const std::string& path, const BlendTile& tile) noexcept {
    std::error_code ec;
    if (!std::filesystem::is_regular_file(path, ec)) {
        return false;
    }
    const auto sz = std::filesystem::file_size(path, ec);
    if (ec) {
        return false;
    }
    return static_cast<int64_t>(sz) == expectedTileByteSize(tile);
}

void cleanupStaleTileTemps(const std::string& tilesDir) noexcept {
    std::error_code ec;
    if (!std::filesystem::is_directory(tilesDir, ec)) {
        return;
    }
    for (const auto& entry : std::filesystem::directory_iterator(tilesDir, ec)) {
        if (ec) {
            break;
        }
        const std::string name = entry.path().filename().string();
        if (name.find(".tmp.") != std::string::npos) {
            std::filesystem::remove(entry.path(), ec);
        }
    }
}

std::string blendSummaryPath(const std::string& workDir) {
    return workDir + "/blend.json";
}

Status saveBlendSummary(const std::string& workDir, const BlendResult& result) {
    const nlohmann::json root = {
        {"schemaVersion", kBlendSummarySchemaVersion},
        {"blendKey", result.blendKey},
        {"scaleDenom", result.scaleDenom},
        {"tilesTotal", result.tilesTotal},
        {"tilesComputed", result.tilesComputed},
        {"tilesResumed", result.tilesResumed},
        {"totalCorePixels", result.totalCorePixels},
        {"uncoveredPixels", result.uncoveredPixels},
        {"uncoveredFraction", result.uncoveredFraction},
        {"unownedCoveredCheckPixels", result.unownedCoveredCheckPixels},
    };
    return writeFileAtomic(blendSummaryPath(workDir), root.dump(kBlendJsonIndent) + "\n");
}

Result<BlendResult> loadBlendSummary(const std::string& path) {
    const auto raw = readFileString(path);
    if (!raw.ok) {
        return Result<BlendResult>::failure(raw.errorCode, raw.errorMessage);
    }
    const nlohmann::json root = nlohmann::json::parse(raw.value, nullptr, false);
    if (root.is_discarded() || !root.is_object()) {
        return Result<BlendResult>::failure(StitchErrorCode::IO_ERROR, "Malformed blend.json");
    }
    BlendResult out;
    out.blendKey = root.value("blendKey", std::string{});
    out.scaleDenom = root.value("scaleDenom", 1);
    out.tilesTotal = root.value("tilesTotal", 0);
    out.tilesComputed = root.value("tilesComputed", 0);
    out.tilesResumed = root.value("tilesResumed", 0);
    out.totalCorePixels = root.value("totalCorePixels", int64_t{0});
    out.uncoveredPixels = root.value("uncoveredPixels", int64_t{0});
    out.uncoveredFraction = root.value("uncoveredFraction", 0.0);
    out.unownedCoveredCheckPixels = root.value("unownedCoveredCheckPixels", int64_t{0});
    return Result<BlendResult>::success(std::move(out));
}

cv::Rect computeSourceBoundingBox(
    const cv::detail::CameraParams& fullCam,
    const cv::Size& fullImgSize,
    int32_t canvasW,
    const cv::Rect& interRect,
    int32_t padPx
) {
    if (interRect.width <= 0 || interRect.height <= 0 ||
        fullImgSize.width <= 0 || fullImgSize.height <= 0 || fullCam.focal <= 0.0) {
        return cv::Rect();
    }

    cv::Mat r64;
    fullCam.R.convertTo(r64, CV_64F);
    cv::Matx33d rMat = cv::Matx33d::eye();
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            rMat(r, c) = r64.at<double>(r, c);
        }
    }
    const cv::Matx33d rt = rMat.t();
    const double fx = fullCam.focal;
    const double fy = fullCam.focal * fullCam.aspect;
    const double ppx = fullCam.ppx;
    const double ppy = fullCam.ppy;

    double minU = std::numeric_limits<double>::infinity();
    double maxU = -std::numeric_limits<double>::infinity();
    double minV = std::numeric_limits<double>::infinity();
    double maxV = -std::numeric_limits<double>::infinity();
    bool anyForward = false;

    const double maxImgX = static_cast<double>(fullImgSize.width - 1);
    const double maxImgY = static_cast<double>(fullImgSize.height - 1);
    const double marginClamp = static_cast<double>(std::max(fullImgSize.width, fullImgSize.height));

    auto recordSample = [&](double px, double py) {
        const cv::Vec3d dirW = canvasToDir(px, py, canvasW);
        const cv::Vec3d c = rt * dirW;
        if (c[2] <= kMinProjZ) {
            return;
        }
        anyForward = true;
        const double u = std::clamp(fx * (c[0] / c[2]) + ppx, -marginClamp, maxImgX + marginClamp);
        const double v = std::clamp(fy * (c[1] / c[2]) + ppy, -marginClamp, maxImgY + marginClamp);
        minU = std::min(minU, u);
        maxU = std::max(maxU, u);
        minV = std::min(minV, v);
        maxV = std::max(maxV, v);
    };

    const double x0 = static_cast<double>(interRect.x);
    const double y0 = static_cast<double>(interRect.y);
    const double x1 = static_cast<double>(interRect.x + interRect.width - 1);
    const double y1 = static_cast<double>(interRect.y + interRect.height - 1);

    const int32_t edgeN = kSourceBboxEdgeSamples;
    for (int32_t i = 0; i <= edgeN; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(edgeN);
        const double px = x0 + t * (x1 - x0);
        const double py = y0 + t * (y1 - y0);
        recordSample(px, y0);
        recordSample(px, y1);
        recordSample(x0, py);
        recordSample(x1, py);
    }

    const int32_t gridN = kSourceBboxInteriorGrid;
    for (int32_t gy = 1; gy < gridN; ++gy) {
        const double ty = static_cast<double>(gy) / static_cast<double>(gridN);
        const double py = y0 + ty * (y1 - y0);
        for (int32_t gx = 1; gx < gridN; ++gx) {
            const double tx = static_cast<double>(gx) / static_cast<double>(gridN);
            recordSample(x0 + tx * (x1 - x0), py);
        }
    }

    if (!anyForward || maxU < 0.0 || minU > maxImgX || maxV < 0.0 || minV > maxImgY) {
        return cv::Rect();
    }

    const int32_t ix0 = std::clamp(static_cast<int32_t>(std::floor(minU)) - padPx, 0, fullImgSize.width - 1);
    const int32_t iy0 = std::clamp(static_cast<int32_t>(std::floor(minV)) - padPx, 0, fullImgSize.height - 1);
    const int32_t ix1 = std::clamp(static_cast<int32_t>(std::ceil(maxU)) + padPx + 1, ix0 + 1, fullImgSize.width);
    const int32_t iy1 = std::clamp(static_cast<int32_t>(std::ceil(maxV)) + padPx + 1, iy0 + 1, fullImgSize.height);
    return cv::Rect(ix0, iy0, ix1 - ix0, iy1 - iy0);
}

cv::Mat dilateSeamMask3x3(
    const cv::Mat& seamMask,
    const FrameFootprint& seamRoi,
    int32_t seamCanvasW
) {
    if (seamMask.empty()) {
        return cv::Mat();
    }
    const cv::Mat kernel = cv::getStructuringElement(
        cv::MORPH_RECT, cv::Size(kMaskDilateKernelPx, kMaskDilateKernelPx)
    );
    if (seamRoi.width >= seamCanvasW) {
        // Horizontal wrap preserves seamless 3x3 dilation across column 0 / Ws-1 on pole frames.
        cv::Mat hWrapped;
        cv::copyMakeBorder(seamMask, hWrapped, 0, 0, 1, 1, cv::BORDER_WRAP);
        cv::Mat vPadded;
        cv::copyMakeBorder(hWrapped, vPadded, 1, 1, 0, 0, cv::BORDER_CONSTANT, cv::Scalar(0));
        cv::Mat dilated;
        cv::dilate(vPadded, dilated, kernel, cv::Point(-1, -1), 1, cv::BORDER_CONSTANT, cv::Scalar(0));
        return dilated(cv::Rect(1, 1, seamMask.cols, seamMask.rows)).clone();
    }
    cv::Mat dilated;
    cv::dilate(seamMask, dilated, kernel, cv::Point(-1, -1), 1, cv::BORDER_CONSTANT, cv::Scalar(0));
    return dilated;
}

cv::Mat buildUpsampledBlendMask(
    const cv::Mat& dilatedSeamMask,
    const FrameFootprint& seamRoi,
    int32_t seamCanvasW,
    int32_t seamCanvasH,
    int32_t canvasW,
    int32_t canvasH,
    const cv::Rect& targetRect,
    int32_t shiftWc,
    const cv::Mat& warpedValidMask
) {
    if (dilatedSeamMask.empty() || targetRect.width <= 0 || targetRect.height <= 0 ||
        warpedValidMask.size() != targetRect.size()) {
        return cv::Mat::zeros(targetRect.size(), CV_8UC1);
    }

    // Expand by 1 px so canvas-scale 3x3 dilation is boundary-exact along tile/inter borders.
    const int32_t expX0 = targetRect.x - 1;
    const int32_t expW = targetRect.width + 2;
    const int32_t expY0 = std::max(0, targetRect.y - 1);
    const int32_t expY1 = std::min(canvasH, targetRect.y + targetRect.height + 1);
    const int32_t expH = expY1 - expY0;
    const int32_t cropTop = targetRect.y - expY0;

    const double scaleX = static_cast<double>(seamCanvasW) / static_cast<double>(canvasW);
    const double scaleY = static_cast<double>(seamCanvasH) / static_cast<double>(canvasH);
    const bool wrapFullWidth = (seamRoi.width >= seamCanvasW);
    const int32_t shiftWs = (shiftWc < 0) ? -seamCanvasW : ((shiftWc > 0) ? seamCanvasW : 0);

    const int32_t smW = dilatedSeamMask.cols;
    const int32_t smH = dilatedSeamMask.rows;

    struct SampleCol {
        int32_t x0 = 0;
        int32_t x1 = 0;
        double fx0 = 0.0;
        double fx1 = 0.0;
        bool inside = false;
    };
    std::vector<SampleCol> cols(static_cast<std::size_t>(expW));
    for (int32_t dx = 0; dx < expW; ++dx) {
        const double cx = static_cast<double>(expX0 + dx);
        const double globalSx = (cx + 0.5) * scaleX - 0.5;
        SampleCol sc;
        if (wrapFullWidth) {
            double wrappedSx = std::fmod(globalSx, static_cast<double>(smW));
            if (wrappedSx < 0.0) wrappedSx += static_cast<double>(smW);
            const int32_t ix0 = static_cast<int32_t>(std::floor(wrappedSx));
            const double fx = wrappedSx - static_cast<double>(ix0);
            sc.x0 = (ix0 % smW + smW) % smW;
            sc.x1 = (sc.x0 + 1) % smW;
            sc.fx1 = fx;
            sc.fx0 = 1.0 - fx;
            sc.inside = true;
        } else {
            const double lx = globalSx - static_cast<double>(seamRoi.x0 + shiftWs);
            if (lx > -1.0 && lx < static_cast<double>(smW)) {
                const int32_t ix0 = static_cast<int32_t>(std::floor(lx));
                const double fx = lx - static_cast<double>(ix0);
                sc.x0 = ix0;
                sc.x1 = ix0 + 1;
                sc.fx1 = fx;
                sc.fx0 = 1.0 - fx;
                sc.inside = true;
            }
        }
        cols[static_cast<std::size_t>(dx)] = sc;
    }

    cv::Mat upsampled(expH, expW, CV_8UC1, cv::Scalar(0));
    for (int32_t dy = 0; dy < expH; ++dy) {
        const double cy = static_cast<double>(expY0 + dy);
        const double ly = (cy + 0.5) * scaleY - 0.5 - static_cast<double>(seamRoi.y0);
        if (ly <= -1.0 || ly >= static_cast<double>(smH)) {
            continue;
        }
        const int32_t iy0 = static_cast<int32_t>(std::floor(ly));
        const int32_t iy1 = iy0 + 1;
        const double fy1 = ly - static_cast<double>(iy0);
        const double fy0 = 1.0 - fy1;

        const uint8_t* r0 = (iy0 >= 0 && iy0 < smH) ? dilatedSeamMask.ptr<uint8_t>(iy0) : nullptr;
        const uint8_t* r1 = (iy1 >= 0 && iy1 < smH) ? dilatedSeamMask.ptr<uint8_t>(iy1) : nullptr;
        uint8_t* dst = upsampled.ptr<uint8_t>(dy);

        for (int32_t dx = 0; dx < expW; ++dx) {
            const SampleCol& sc = cols[static_cast<std::size_t>(dx)];
            if (!sc.inside) continue;
            const double p00 = (r0 != nullptr && sc.x0 >= 0 && sc.x0 < smW) ? static_cast<double>(r0[sc.x0]) : 0.0;
            const double p01 = (r0 != nullptr && sc.x1 >= 0 && sc.x1 < smW) ? static_cast<double>(r0[sc.x1]) : 0.0;
            const double p10 = (r1 != nullptr && sc.x0 >= 0 && sc.x0 < smW) ? static_cast<double>(r1[sc.x0]) : 0.0;
            const double p11 = (r1 != nullptr && sc.x1 >= 0 && sc.x1 < smW) ? static_cast<double>(r1[sc.x1]) : 0.0;
            const double topVal = sc.fx0 * p00 + sc.fx1 * p01;
            const double botVal = sc.fx0 * p10 + sc.fx1 * p11;
            const double interpVal = fy0 * topVal + fy1 * botVal;
            if (interpVal >= kMaskUpsampleThreshold) {
                dst[dx] = 255;
            }
        }
    }

    // Dilate by 1 px (3x3) at canvas scale before ANDing with valid mask to prevent seam holes.
    const cv::Mat kernel = cv::getStructuringElement(
        cv::MORPH_RECT, cv::Size(kMaskDilateKernelPx, kMaskDilateKernelPx)
    );
    cv::Mat dilatedCanvas;
    cv::dilate(upsampled, dilatedCanvas, kernel, cv::Point(-1, -1), 1, cv::BORDER_CONSTANT, cv::Scalar(0));

    cv::Mat cropped = dilatedCanvas(cv::Rect(1, cropTop, targetRect.width, targetRect.height)).clone();
    cv::bitwise_and(cropped, warpedValidMask, cropped);
    return cropped;
}

cv::Mat convertBgr8WithGainTo16S(
    const cv::Mat& bgr8,
    const cv::Mat& mask8,
    const std::array<double, 3>& gammaBgr
) {
    cv::Mat out(bgr8.size(), CV_16SC3, cv::Scalar(0, 0, 0));
    const double gb = gammaBgr[0];
    const double gg = gammaBgr[1];
    const double gr = gammaBgr[2];

    for (int32_t y = 0; y < bgr8.rows; ++y) {
        const uint8_t* src = bgr8.ptr<uint8_t>(y);
        const uint8_t* m = mask8.empty() ? nullptr : mask8.ptr<uint8_t>(y);
        int16_t* dst = out.ptr<int16_t>(y);
        for (int32_t x = 0; x < bgr8.cols; ++x) {
            if (m != nullptr && m[x] == 0) {
                continue;
            }
            const int32_t off = x * 3;
            dst[off + 0] = static_cast<int16_t>(std::llround(
                std::clamp(static_cast<double>(src[off + 0]) * gb, 0.0, kMaxSigned16Clamp)));
            dst[off + 1] = static_cast<int16_t>(std::llround(
                std::clamp(static_cast<double>(src[off + 1]) * gg, 0.0, kMaxSigned16Clamp)));
            dst[off + 2] = static_cast<int16_t>(std::llround(
                std::clamp(static_cast<double>(src[off + 2]) * gr, 0.0, kMaxSigned16Clamp)));
        }
    }
    return out;
}

}  // namespace detail
}  // namespace spherecam
