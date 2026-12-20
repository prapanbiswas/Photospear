#include "seams_helpers.hpp"

#include <nlohmann/json.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <filesystem>
#include <map>
#include <string_view>
#include <utility>

#include "spherecam/eval.hpp"

namespace spherecam {
namespace detail {
namespace {

// BGR channel count for preview and composite images.
constexpr int32_t kBgrChannels = 3;
// PNG compression level (0-9; 3 balances fast speed and compact mask files).
constexpr int32_t kPngCompressionLevel = 3;
// Seam border color step scale clamp for float -> uint8 composite before calling seamEnergy.
constexpr float kMaxU8Float = 255.0f;

cv::Mat computeMaskDistanceMap(
    const cv::Mat& mask8,
    const FrameFootprint& roi,
    int32_t canvasW
) {
    cv::Mat dist;
    if (mask8.empty()) {
        return dist;
    }
    if (roi.width >= canvasW) {
        // Horizontal wrap preserves continuous pole masks across columns 0 / Wc-1.
        cv::Mat hWrapped;
        cv::copyMakeBorder(mask8, hWrapped, 0, 0, 1, 1, cv::BORDER_WRAP);
        cv::Mat vPadded;
        cv::copyMakeBorder(hWrapped, vPadded, 1, 1, 0, 0, cv::BORDER_CONSTANT, cv::Scalar(0));
        cv::Mat rawDist;
        cv::distanceTransform(vPadded, rawDist, cv::DIST_L1, 3);
        return rawDist(cv::Rect(1, 1, mask8.cols, mask8.rows)).clone();
    }
    cv::Mat padded;
    cv::copyMakeBorder(mask8, padded, 1, 1, 1, 1, cv::BORDER_CONSTANT, cv::Scalar(0));
    cv::Mat rawDist;
    cv::distanceTransform(padded, rawDist, cv::DIST_L1, 3);
    return rawDist(cv::Rect(1, 1, mask8.cols, mask8.rows)).clone();
}

float lookupDistAtCanvas(
    int32_t frameIdx,
    int32_t cy,
    int32_t cx,
    const std::vector<FrameFootprint>& rois,
    const std::vector<cv::Mat>& origMasks,
    std::vector<cv::Mat>& distCache,
    int32_t canvasW
) {
    const auto idx = static_cast<std::size_t>(frameIdx);
    const FrameFootprint& fp = rois[idx];
    if (cy < fp.y0 || cy >= fp.y0 + fp.height) {
        return -1.0f;
    }
    // Find local x matching canonical canvas column cx.
    int32_t lx = -1;
    const auto slices = splitRoiSlices(fp, canvasW);
    for (const auto& sl : slices) {
        if (cx >= sl.dstX0 && cx < sl.dstX0 + sl.width) {
            lx = sl.srcX0 + (cx - sl.dstX0);
            break;
        }
    }
    if (lx < 0 || lx >= origMasks[idx].cols) {
        return -1.0f;
    }
    const int32_t ly = cy - fp.y0;
    if (origMasks[idx].at<uint8_t>(ly, lx) == 0) {
        return -1.0f;
    }
    if (distCache[idx].empty()) {
        distCache[idx] = computeMaskDistanceMap(origMasks[idx], fp, canvasW);
    }
    return distCache[idx].at<float>(ly, lx);
}

nlohmann::json serializeFootprint(const FrameFootprint& fp) {
    return nlohmann::json{
        {"x0", fp.x0},
        {"y0", fp.y0},
        {"width", fp.width},
        {"height", fp.height},
        {"isPoleFrame", fp.isPoleFrame},
        {"wrapsLeft", fp.wrapsLeft},
        {"wrapsRight", fp.wrapsRight},
    };
}

}  // namespace

Status foldAndReconcileOwnership(
    int32_t canvasW,
    const std::vector<FrameFootprint>& rois,
    const std::vector<cv::Mat>& origMasks,
    const std::vector<SeamInstanceMeta>& instances,
    const std::vector<cv::Mat>& instMasks,
    cv::Mat& outOwnerMap,
    cv::Mat& outCoveredMap,
    std::vector<cv::Mat>& outSeamMasks
) {
    const int32_t canvasH = canvasHeight(canvasW);
    const int32_t nFrames = static_cast<int32_t>(rois.size());
    outOwnerMap = cv::Mat(canvasH, canvasW, CV_32SC1, cv::Scalar(-1));
    outCoveredMap = cv::Mat(canvasH, canvasW, CV_8UC1, cv::Scalar(0));

    std::vector<cv::Mat> distCache(static_cast<std::size_t>(nFrames));

    // Mark all pixels covered by at least one original warped mask.
    for (int32_t i = 0; i < nFrames; ++i) {
        const auto idx = static_cast<std::size_t>(i);
        const FrameFootprint& fp = rois[idx];
        const auto slices = splitRoiSlices(fp, canvasW);
        for (const auto& sl : slices) {
            for (int32_t ly = 0; ly < fp.height; ++ly) {
                const int32_t cy = fp.y0 + ly;
                const uint8_t* mRow = origMasks[idx].ptr<uint8_t>(ly) + sl.srcX0;
                uint8_t* covRow = outCoveredMap.ptr<uint8_t>(cy) + sl.dstX0;
                for (int32_t dx = 0; dx < sl.width; ++dx) {
                    if (mRow[dx] != 0) {
                        covRow[dx] = 255;
                    }
                }
            }
        }
    }

    // Fold only pixels lying inside the MAIN zone [0, canvasW) of each instance.
    for (std::size_t instIdx = 0; instIdx < instances.size(); ++instIdx) {
        const SeamInstanceMeta& meta = instances[instIdx];
        const cv::Mat& resMask = instMasks[instIdx];
        const int32_t mainX0 = std::max(0, meta.corner.x);
        const int32_t mainX1 = std::min(canvasW, meta.corner.x + meta.width);
        if (mainX0 >= mainX1) {
            continue;
        }
        const int32_t startLx = mainX0 - meta.corner.x;
        const int32_t spanW = mainX1 - mainX0;

        for (int32_t ly = 0; ly < meta.height; ++ly) {
            const int32_t cy = meta.corner.y + ly;
            if (cy < 0 || cy >= canvasH) {
                continue;
            }
            const uint8_t* rPtr = resMask.ptr<uint8_t>(ly) + startLx;
            int32_t* ownPtr = outOwnerMap.ptr<int32_t>(cy) + mainX0;
            const uint8_t* covPtr = outCoveredMap.ptr<uint8_t>(cy) + mainX0;

            for (int32_t dx = 0; dx < spanW; ++dx) {
                if (rPtr[dx] == 0 || covPtr[dx] == 0) {
                    continue;
                }
                const int32_t cx = mainX0 + dx;
                const int32_t curOwner = ownPtr[dx];
                if (curOwner < 0) {
                    ownPtr[dx] = meta.frameId;
                } else if (curOwner != meta.frameId) {
                    const float dCur = lookupDistAtCanvas(
                        curOwner, cy, cx, rois, origMasks, distCache, canvasW);
                    const float dNew = lookupDistAtCanvas(
                        meta.frameId, cy, cx, rois, origMasks, distCache, canvasW);
                    if (dNew > dCur || (dNew == dCur && meta.frameId < curOwner)) {
                        ownPtr[dx] = meta.frameId;
                    }
                }
            }
        }
    }

    // Post-pass: any covered pixel left unowned goes to the frame with greatest distance-to-border.
    for (int32_t cy = 0; cy < canvasH; ++cy) {
        const uint8_t* covPtr = outCoveredMap.ptr<uint8_t>(cy);
        int32_t* ownPtr = outOwnerMap.ptr<int32_t>(cy);
        for (int32_t cx = 0; cx < canvasW; ++cx) {
            if (covPtr[cx] == 0 || ownPtr[cx] >= 0) {
                continue;
            }
            int32_t bestFrame = -1;
            float bestDist = -1.0f;
            for (int32_t i = 0; i < nFrames; ++i) {
                const float d = lookupDistAtCanvas(i, cy, cx, rois, origMasks, distCache, canvasW);
                if (d > bestDist) {
                    bestDist = d;
                    bestFrame = i;
                }
            }
            if (bestFrame < 0) {
                return Status::failure(
                    StitchErrorCode::INTERNAL_ERROR,
                    "Covered pixel had no valid frame candidate during ownership reconciliation"
                );
            }
            ownPtr[cx] = bestFrame;
        }
    }

    // Reconstruct per-frame ROI masks directly from ownerMap for strict mutual exclusivity.
    outSeamMasks.resize(static_cast<std::size_t>(nFrames));
    for (int32_t i = 0; i < nFrames; ++i) {
        const auto idx = static_cast<std::size_t>(i);
        const FrameFootprint& fp = rois[idx];
        outSeamMasks[idx] = cv::Mat::zeros(fp.height, fp.width, CV_8UC1);
        const auto slices = splitRoiSlices(fp, canvasW);
        for (const auto& sl : slices) {
            for (int32_t ly = 0; ly < fp.height; ++ly) {
                const int32_t cy = fp.y0 + ly;
                const int32_t* ownPtr = outOwnerMap.ptr<int32_t>(cy) + sl.dstX0;
                uint8_t* dstPtr = outSeamMasks[idx].ptr<uint8_t>(ly) + sl.srcX0;
                for (int32_t dx = 0; dx < sl.width; ++dx) {
                    if (ownPtr[dx] == i) {
                        dstPtr[dx] = 255;
                    }
                }
            }
        }
    }

    return Status::success();
}

Status computeSeamQualityMetrics(
    int32_t canvasW,
    const cv::Mat& ownerMap,
    const cv::Mat& coveredMap,
    const std::vector<FrameFootprint>& rois,
    const std::vector<cv::Mat>& origMasks,
    const std::vector<cv::Mat>& seamMasks,
    const std::vector<cv::Mat>& srcFloatBgr,
    SeamsJsonData& inOutMetadata
) {
    const int32_t canvasH = canvasHeight(canvasW);
    const int64_t totalCanvasPx = static_cast<int64_t>(canvasW) * static_cast<int64_t>(canvasH);
    const int64_t coveredPx = static_cast<int64_t>(cv::countNonZero(coveredMap));

    int64_t unownedPx = 0;
    cv::Mat seamBoundaryMask = cv::Mat::zeros(canvasH, canvasW, CV_8UC1);
    std::map<std::pair<int32_t, int32_t>, int64_t> pairSeamCounts;

    for (int32_t cy = 0; cy < canvasH; ++cy) {
        const uint8_t* covRow = coveredMap.ptr<uint8_t>(cy);
        const int32_t* ownRow = ownerMap.ptr<int32_t>(cy);
        const int32_t* ownNextRow = (cy + 1 < canvasH) ? ownerMap.ptr<int32_t>(cy + 1) : nullptr;
        uint8_t* seamRow = seamBoundaryMask.ptr<uint8_t>(cy);

        for (int32_t cx = 0; cx < canvasW; ++cx) {
            const int32_t own = ownRow[cx];
            if (covRow[cx] != 0 && own < 0) {
                ++unownedPx;
            }
            if (own < 0) {
                continue;
            }
            const int32_t rightCol = (cx + 1 < canvasW) ? (cx + 1) : 0;
            const int32_t ownRight = ownRow[rightCol];
            if (ownRight >= 0 && ownRight != own) {
                seamRow[cx] = 255;
                seamBoundaryMask.ptr<uint8_t>(cy)[rightCol] = 255;
                const auto key = std::minmax(own, ownRight);
                ++pairSeamCounts[key];
            }
            if (ownNextRow != nullptr) {
                const int32_t ownDown = ownNextRow[cx];
                if (ownDown >= 0 && ownDown != own) {
                    seamRow[cx] = 255;
                    seamBoundaryMask.ptr<uint8_t>(cy + 1)[cx] = 255;
                    const auto key = std::minmax(own, ownDown);
                    ++pairSeamCounts[key];
                }
            }
        }
    }

    double meanSeamLength = 0.0;
    if (!pairSeamCounts.empty()) {
        int64_t totalEdgeSteps = 0;
        for (const auto& kv : pairSeamCounts) {
            totalEdgeSteps += kv.second;
        }
        meanSeamLength = static_cast<double>(totalEdgeSteps) / static_cast<double>(pairSeamCounts.size());
    }

    double seamEnergyVal = 0.0;
    if (!srcFloatBgr.empty() && cv::countNonZero(seamBoundaryMask) > 0) {
        cv::Mat composite = cv::Mat::zeros(canvasH, canvasW, CV_8UC3);
        const int32_t nFrames = static_cast<int32_t>(rois.size());
        for (int32_t i = 0; i < nFrames; ++i) {
            const auto idx = static_cast<std::size_t>(i);
            const FrameFootprint& fp = rois[idx];
            if (srcFloatBgr[idx].empty()) {
                continue;
            }
            for (const auto& sl : splitRoiSlices(fp, canvasW)) {
                for (int32_t ly = 0; ly < fp.height; ++ly) {
                    const int32_t cy = fp.y0 + ly;
                    const uint8_t* mPtr = seamMasks[idx].ptr<uint8_t>(ly) + sl.srcX0;
                    const cv::Vec3f* fPtr = srcFloatBgr[idx].ptr<cv::Vec3f>(ly) + sl.srcX0;
                    uint8_t* outPtr = composite.ptr<uint8_t>(cy) + sl.dstX0 * kBgrChannels;
                    for (int32_t dx = 0; dx < sl.width; ++dx) {
                        if (mPtr[dx] != 0) {
                            const int32_t off = dx * kBgrChannels;
                            outPtr[off + 0] = static_cast<uint8_t>(
                                std::clamp(fPtr[dx][0], 0.0f, kMaxU8Float) + 0.5f);
                            outPtr[off + 1] = static_cast<uint8_t>(
                                std::clamp(fPtr[dx][1], 0.0f, kMaxU8Float) + 0.5f);
                            outPtr[off + 2] = static_cast<uint8_t>(
                                std::clamp(fPtr[dx][2], 0.0f, kMaxU8Float) + 0.5f);
                        }
                    }
                }
            }
        }
        const auto energyRes = seamEnergy(composite, seamBoundaryMask);
        if (!energyRes.ok) {
            return Status::failure(energyRes.errorCode, energyRes.errorMessage);
        }
        seamEnergyVal = energyRes.value;
    }

    int32_t mostlyHiddenCount = 0;
    const int32_t nFrames = static_cast<int32_t>(rois.size());
    inOutMetadata.frames.clear();
    inOutMetadata.frames.reserve(static_cast<std::size_t>(nFrames));
    for (int32_t i = 0; i < nFrames; ++i) {
        const auto idx = static_cast<std::size_t>(i);
        const int64_t footPx = static_cast<int64_t>(cv::countNonZero(origMasks[idx]));
        const int64_t ownPx = static_cast<int64_t>(cv::countNonZero(seamMasks[idx]));
        if (footPx > 0 &&
            static_cast<double>(ownPx) < kMostlyHiddenThresholdFraction * static_cast<double>(footPx)) {
            ++mostlyHiddenCount;
        }
        SeamFrameInfo info;
        info.frameId = i;
        info.roi = rois[idx];
        info.footprintPixels = footPx;
        info.ownedPixels = ownPx;
        info.maskFile = "seams/" + seamMaskFileName(i);
        inOutMetadata.frames.push_back(std::move(info));
    }

    inOutMetadata.coveredFraction =
        (totalCanvasPx > 0) ? (static_cast<double>(coveredPx) / static_cast<double>(totalCanvasPx)) : 0.0;
    inOutMetadata.unownedPixels = unownedPx;
    inOutMetadata.meanSeamLengthPx = meanSeamLength;
    inOutMetadata.seamEnergy = seamEnergyVal;
    inOutMetadata.mostlyHiddenFrameCount = mostlyHiddenCount;
    inOutMetadata.warnings.clear();
    if (mostlyHiddenCount > 0) {
        inOutMetadata.warnings.push_back("FRAME_MOSTLY_HIDDEN");
    }

    return Status::success();
}

Status saveSeamsOutputs(
    const std::string& workDir,
    const SeamsJsonData& metadata,
    const std::vector<cv::Mat>& seamMasks
) {
    const Status dirSt = ensureDirectory(workDir + "/seams");
    if (!dirSt.ok) {
        return dirSt;
    }
    const std::vector<int> pngParams = {cv::IMWRITE_PNG_COMPRESSION, kPngCompressionLevel};
    for (std::size_t i = 0; i < seamMasks.size(); ++i) {
        std::vector<uint8_t> encoded;
        if (!cv::imencode(".png", seamMasks[i], encoded, pngParams)) {
            return Status::failure(
                StitchErrorCode::IO_ERROR,
                "Failed to PNG-encode seam mask for frame " + std::to_string(i)
            );
        }
        const Status wr = writeFileAtomic(
            seamMaskPath(workDir, static_cast<int32_t>(i)),
            std::string_view(reinterpret_cast<const char*>(encoded.data()), encoded.size())
        );
        if (!wr.ok) {
            return wr;
        }
    }

    nlohmann::json framesJson = nlohmann::json::array();
    for (const auto& f : metadata.frames) {
        framesJson.push_back(nlohmann::json{
            {"id", f.frameId},
            {"roi", serializeFootprint(f.roi)},
            {"footprintPixels", f.footprintPixels},
            {"ownedPixels", f.ownedPixels},
            {"maskFile", f.maskFile},
        });
    }

    const nlohmann::json root = {
        {"schemaVersion", metadata.schemaVersion},
        {"seamCanvasW", metadata.seamCanvasW},
        {"seamCanvasH", metadata.seamCanvasH},
        {"seamScale", metadata.seamScale},
        {"seamFinder", metadata.seamFinder},
        {"coveredFraction", metadata.coveredFraction},
        {"unownedPixels", metadata.unownedPixels},
        {"meanSeamLengthPx", metadata.meanSeamLengthPx},
        {"seamEnergy", metadata.seamEnergy},
        {"mostlyHiddenFrameCount", metadata.mostlyHiddenFrameCount},
        {"warnings", metadata.warnings},
        {"frames", std::move(framesJson)},
    };
    return writeFileAtomic(seamsJsonPath(workDir), root.dump(2) + "\n");
}

Result<SeamsResult> tryLoadSeamsCheckpoint(
    const std::string& workDir,
    int32_t expectedCanvasW,
    SeamFinderKind expectedFinder,
    int32_t expectedFrameCount
) {
    const auto gainsRes = loadGains(gainsFilePath(workDir));
    if (!gainsRes.ok || static_cast<int32_t>(gainsRes.value.size()) != expectedFrameCount) {
        return Result<SeamsResult>::failure(StitchErrorCode::IO_ERROR, "Missing or invalid gains.bin");
    }
    const auto jsonRes = loadSeamsJson(seamsJsonPath(workDir));
    if (!jsonRes.ok) {
        return Result<SeamsResult>::failure(jsonRes.errorCode, jsonRes.errorMessage);
    }
    const auto& meta = jsonRes.value;
    if (meta.seamCanvasW != expectedCanvasW ||
        meta.seamFinder != seamFinderToString(expectedFinder) ||
        static_cast<int32_t>(meta.frames.size()) != expectedFrameCount) {
        return Result<SeamsResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Cached seams.json parameters do not match active plan"
        );
    }

    SeamsResult out;
    out.metadata = meta;
    out.gains = gainsRes.value;
    out.seamMasks.resize(static_cast<std::size_t>(expectedFrameCount));
    for (int32_t i = 0; i < expectedFrameCount; ++i) {
        const auto idx = static_cast<std::size_t>(i);
        const cv::Mat mask = cv::imread(
            seamMaskPath(workDir, i),
            cv::IMREAD_GRAYSCALE | cv::IMREAD_IGNORE_ORIENTATION
        );
        if (mask.empty() ||
            mask.cols != meta.frames[idx].roi.width ||
            mask.rows != meta.frames[idx].roi.height) {
            return Result<SeamsResult>::failure(
                StitchErrorCode::IO_ERROR,
                "Missing or invalid cached seam mask PNG for frame " + std::to_string(i)
            );
        }
        out.seamMasks[idx] = mask;
    }
    out.resumedFromCheckpoint = true;
    return Result<SeamsResult>::success(std::move(out));
}

}  // namespace detail
}  // namespace spherecam
