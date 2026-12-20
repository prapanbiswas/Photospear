#include "spherecam/seams.hpp"

#include <nlohmann/json.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <array>
#include <cmath>
#include <iomanip>
#include <sstream>
#include <string_view>
#include <utility>
#include <vector>

#include "spherecam/canvas.hpp"

namespace spherecam {
namespace {

// Golden-angle hue increment (degrees) maximizing perceptual separation between adjacent frame IDs.
constexpr double kPreviewGoldenHueStepDeg = 137.50776405003785;
// HSV saturation and value for seams_preview.png regions (0..255 OpenCV HSV scale).
constexpr uint8_t kPreviewSat = 210;
constexpr uint8_t kPreviewVal = 230;
// Seam outline color in seams_preview.png (high-contrast near-black).
constexpr uint8_t kSeamOutlineBgr = 18;
// PNG compression for seams_preview.png.
constexpr int32_t kPreviewPngCompression = 3;

std::array<uint8_t, 3> framePreviewColorBgr(int32_t frameId) {
    const double hueDeg = std::fmod(static_cast<double>(frameId) * kPreviewGoldenHueStepDeg, 360.0);
    cv::Mat hsv(1, 1, CV_8UC3, cv::Scalar(hueDeg * 0.5, kPreviewSat, kPreviewVal));
    cv::Mat bgr;
    cv::cvtColor(hsv, bgr, cv::COLOR_HSV2BGR);
    const cv::Vec3b c = bgr.at<cv::Vec3b>(0, 0);
    return {c[0], c[1], c[2]};
}

}  // namespace

std::string seamsJsonPath(const std::string& workDir) {
    return workDir + "/seams.json";
}

std::string seamMaskFileName(int32_t frameId) {
    std::ostringstream oss;
    oss << 's' << std::setw(3) << std::setfill('0') << frameId << ".png";
    return oss.str();
}

std::string seamMaskPath(const std::string& workDir, int32_t frameId) {
    return workDir + "/seams/" + seamMaskFileName(frameId);
}

Result<SeamsJsonData> loadSeamsJson(const std::string& path) {
    const auto raw = readFileString(path);
    if (!raw.ok) {
        return Result<SeamsJsonData>::failure(raw.errorCode, raw.errorMessage);
    }
    const nlohmann::json root = nlohmann::json::parse(raw.value, nullptr, false);
    if (root.is_discarded() || !root.is_object() ||
        !root.contains("frames") || !root.at("frames").is_array()) {
        return Result<SeamsJsonData>::failure(
            StitchErrorCode::IO_ERROR,
            "Malformed seams.json: " + path
        );
    }

    SeamsJsonData out;
    out.schemaVersion = root.value("schemaVersion", kSeamsSchemaVersion);
    out.seamCanvasW = root.value("seamCanvasW", 0);
    out.seamCanvasH = root.value("seamCanvasH", 0);
    out.seamScale = root.value("seamScale", 0.0);
    out.seamFinder = root.value("seamFinder", std::string("GRAPH_CUT"));
    out.coveredFraction = root.value("coveredFraction", 0.0);
    out.unownedPixels = root.value("unownedPixels", int64_t{0});
    out.meanSeamLengthPx = root.value("meanSeamLengthPx", 0.0);
    out.seamEnergy = root.value("seamEnergy", 0.0);
    out.mostlyHiddenFrameCount = root.value("mostlyHiddenFrameCount", 0);
    if (root.contains("warnings") && root.at("warnings").is_array()) {
        for (const auto& w : root.at("warnings")) {
            if (w.is_string()) {
                out.warnings.push_back(w.get<std::string>());
            }
        }
    }

    for (const auto& jf : root.at("frames")) {
        if (!jf.is_object() || !jf.contains("roi") || !jf.at("roi").is_object()) {
            return Result<SeamsJsonData>::failure(
                StitchErrorCode::IO_ERROR,
                "Invalid frame entry in seams.json"
            );
        }
        const auto& jr = jf.at("roi");
        SeamFrameInfo info;
        info.frameId = jf.value("id", 0);
        info.roi.x0 = jr.value("x0", 0);
        info.roi.y0 = jr.value("y0", 0);
        info.roi.width = jr.value("width", 0);
        info.roi.height = jr.value("height", 0);
        info.roi.isPoleFrame = jr.value("isPoleFrame", false);
        info.roi.wrapsLeft = jr.value("wrapsLeft", false);
        info.roi.wrapsRight = jr.value("wrapsRight", false);
        info.footprintPixels = jf.value("footprintPixels", int64_t{0});
        info.ownedPixels = jf.value("ownedPixels", int64_t{0});
        info.maskFile = jf.value("maskFile", std::string{});
        out.frames.push_back(std::move(info));
    }

    return Result<SeamsJsonData>::success(std::move(out));
}

Status renderSeamsPreview(const SeamsResult& result, const std::string& outPngPath) {
    const int32_t w = result.metadata.seamCanvasW;
    const int32_t h = result.metadata.seamCanvasH;
    if (w <= 0 || h <= 0 || result.metadata.frames.size() != result.seamMasks.size()) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid SeamsResult for preview rendering"
        );
    }

    cv::Mat ownerMap(h, w, CV_32SC1, cv::Scalar(-1));
    cv::Mat preview = cv::Mat::zeros(h, w, CV_8UC3);

    for (std::size_t i = 0; i < result.seamMasks.size(); ++i) {
        const auto color = framePreviewColorBgr(static_cast<int32_t>(i));
        const FrameFootprint& fp = result.metadata.frames[i].roi;
        const cv::Mat& mask = result.seamMasks[i];
        if (mask.empty()) {
            continue;
        }
        for (const auto& sl : splitRoiSlices(fp, w)) {
            for (int32_t ly = 0; ly < fp.height; ++ly) {
                const int32_t cy = fp.y0 + ly;
                if (cy < 0 || cy >= h) continue;
                const uint8_t* mPtr = mask.ptr<uint8_t>(ly) + sl.srcX0;
                int32_t* ownPtr = ownerMap.ptr<int32_t>(cy) + sl.dstX0;
                uint8_t* dstPtr = preview.ptr<uint8_t>(cy) + sl.dstX0 * 3;
                for (int32_t dx = 0; dx < sl.width; ++dx) {
                    if (mPtr[dx] != 0) {
                        ownPtr[dx] = static_cast<int32_t>(i);
                        dstPtr[dx * 3 + 0] = color[0];
                        dstPtr[dx * 3 + 1] = color[1];
                        dstPtr[dx * 3 + 2] = color[2];
                    }
                }
            }
        }
    }

    // Draw dark 1-px outline along genuine seam boundaries (including wrap edge 0 <-> w-1).
    for (int32_t cy = 0; cy < h; ++cy) {
        const int32_t* ownRow = ownerMap.ptr<int32_t>(cy);
        const int32_t* ownNext = (cy + 1 < h) ? ownerMap.ptr<int32_t>(cy + 1) : nullptr;
        uint8_t* pRow = preview.ptr<uint8_t>(cy);
        for (int32_t cx = 0; cx < w; ++cx) {
            const int32_t o = ownRow[cx];
            if (o < 0) continue;
            const int32_t oRight = ownRow[(cx + 1 < w) ? (cx + 1) : 0];
            const bool diffRight = (oRight >= 0 && oRight != o);
            const bool diffDown = (ownNext != nullptr && ownNext[cx] >= 0 && ownNext[cx] != o);
            if (diffRight || diffDown) {
                pRow[cx * 3 + 0] = kSeamOutlineBgr;
                pRow[cx * 3 + 1] = kSeamOutlineBgr;
                pRow[cx * 3 + 2] = kSeamOutlineBgr;
            }
        }
    }

    std::vector<uint8_t> encoded;
    if (!cv::imencode(".png", preview, encoded, {cv::IMWRITE_PNG_COMPRESSION, kPreviewPngCompression})) {
        return Status::failure(StitchErrorCode::IO_ERROR, "Failed to PNG-encode seams preview");
    }
    return writeFileAtomic(
        outPngPath,
        std::string_view(reinterpret_cast<const char*>(encoded.data()), encoded.size())
    );
}

}  // namespace spherecam
