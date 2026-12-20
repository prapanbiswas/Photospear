#include "spherecam/hdr_fusion.hpp"

#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <filesystem>
#include <string>
#include <vector>

#include "spherecam/jpeg_region.hpp"
#include "spherecam/log.hpp"

namespace spherecam {
namespace {

// ~1 MP working resolution at which AlignMTB computes the per-bracket global shift once per frame.
constexpr double kHdrAlignTargetPixels = 1'000'000.0;
// Slack factor above 1 MP before applying an extra cv::resize downscale for AlignMTB.
constexpr double kHdrAlignResizeTriggerFactor = 1.15;
// Bit depth passed to cv::createAlignMTB (max_bits=3 reaches +-7 px, then clamped to +-4 px).
constexpr int32_t kHdrAlignMaxBits = 3;
// AlignMTB median-threshold exclusion noise range.
constexpr int32_t kHdrAlignExcludeRange = 4;
// Cut out MTB median tolerance pixels cleanly.
constexpr bool kHdrAlignCut = true;

// Equal Mertens fusion weights: contrast = 1, saturation = 1, exposedness = 1.
constexpr float kHdrMertensContrastWeight = 1.0f;
constexpr float kHdrMertensSaturationWeight = 1.0f;
constexpr float kHdrMertensExposureWeight = 1.0f;

// Single float->8-bit conversion multiplier from Mertens [0, 1] output range.
constexpr double kHdrFloatTo8BitScale = 255.0;
// Expected minimum exposure files per bracketed frame (m2 + p2, or full triplet).
constexpr std::size_t kMinBracketExtraFiles = 2;
// File name storing the active HDR_FUSE checkpoint key inside work/fused/.
constexpr const char* kHdrKeyFileName = ".hdr_key";
// Candidate libjpeg scale denominators ordered largest reduction first.
constexpr std::array<int32_t, 4> kAlignScaleDenoms = {8, 4, 2, 1};

std::string formatFusedFileName(int32_t frameId) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "f%03d.jpg", frameId);
    return std::string(buf);
}

bool checkCancelledWithFn(const CancelCheckFn& cancelCheck) {
    if (cancelCheck && cancelCheck()) {
        return true;
    }
    checkCancelled();
    return false;
}

Result<cv::Mat> loadGrayForAlignMtb(
    const std::string& path,
    int32_t fullWidth,
    int32_t fullHeight,
    int32_t scaleDenom,
    cv::Size& outWorkSize
) {
    const cv::Rect fullRect(0, 0, fullWidth, fullHeight);
    auto decRes = decodeRegion(path, fullRect, scaleDenom);
    if (!decRes.ok) {
        return Result<cv::Mat>::failure(decRes.errorCode, decRes.errorMessage);
    }

    cv::Mat gray;
    cv::cvtColor(decRes.value, gray, cv::COLOR_BGR2GRAY);
    // Drop the larger BGR matrix immediately after extracting grayscale.
    decRes.value.release();

    const double decPixels =
        static_cast<double>(gray.cols) * static_cast<double>(gray.rows);
    if (decPixels > kHdrAlignTargetPixels * kHdrAlignResizeTriggerFactor) {
        const double ratio = std::sqrt(kHdrAlignTargetPixels / decPixels);
        const int32_t targetW = std::max(1, static_cast<int32_t>(std::lround(gray.cols * ratio)));
        const int32_t targetH = std::max(1, static_cast<int32_t>(std::lround(gray.rows * ratio)));
        cv::Mat resized;
        cv::resize(gray, resized, cv::Size(targetW, targetH), 0.0, 0.0, cv::INTER_AREA);
        gray = std::move(resized);
    }

    outWorkSize = gray.size();
    return Result<cv::Mat>::success(std::move(gray));
}

int32_t chooseAlignScaleDenom(int32_t fullWidth, int32_t fullHeight) noexcept {
    const double totalPx =
        static_cast<double>(fullWidth) * static_cast<double>(fullHeight);
    if (totalPx <= kHdrAlignTargetPixels) {
        return 1;
    }
    for (const int32_t denom : kAlignScaleDenoms) {
        const double approxW = static_cast<double>(fullWidth) / static_cast<double>(denom);
        const double approxH = static_cast<double>(fullHeight) / static_cast<double>(denom);
        if ((approxW * approxH) >= kHdrAlignTargetPixels) {
            return denom;
        }
    }
    return 1;
}

Result<cv::Mat> decodeShiftedTilePadded(
    const std::string& path,
    int32_t fullWidth,
    int32_t fullHeight,
    const cv::Rect& refPaddedRect,
    const cv::Point& shiftFromRef
) {
    // OpenCV AlignMTB shift convention: dst(x, y) reads src(x - shift.x, y - shift.y).
    const cv::Rect srcReqRect(
        refPaddedRect.x - shiftFromRef.x,
        refPaddedRect.y - shiftFromRef.y,
        refPaddedRect.width,
        refPaddedRect.height
    );
    const cv::Rect imageBounds(0, 0, fullWidth, fullHeight);
    const cv::Rect validSrc = srcReqRect & imageBounds;
    if (validSrc.empty()) {
        return Result<cv::Mat>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Shifted HDR tile does not intersect image bounds"
        );
    }

    auto decRes = decodeRegion(path, validSrc, 1);
    if (!decRes.ok) {
        return Result<cv::Mat>::failure(decRes.errorCode, decRes.errorMessage);
    }

    if (validSrc == srcReqRect) {
        return Result<cv::Mat>::success(std::move(decRes.value));
    }

    const int32_t topPad = validSrc.y - srcReqRect.y;
    const int32_t leftPad = validSrc.x - srcReqRect.x;
    const int32_t bottomPad = srcReqRect.height - validSrc.height - topPad;
    const int32_t rightPad = srcReqRect.width - validSrc.width - leftPad;

    cv::Mat padded;
    cv::copyMakeBorder(
        decRes.value,
        padded,
        std::max(0, topPad),
        std::max(0, bottomPad),
        std::max(0, leftPad),
        std::max(0, rightPad),
        cv::BORDER_REPLICATE
    );
    return Result<cv::Mat>::success(std::move(padded));
}

void cleanupStrayTemps(const std::string& fusedDir) {
    std::error_code ec;
    for (const auto& entry : std::filesystem::directory_iterator(fusedDir, ec)) {
        if (ec) {
            break;
        }
        const std::string name = entry.path().filename().string();
        if (name.find(".tmp.") != std::string::npos ||
            (name.size() >= 4 && name.compare(name.size() - 4, 4, ".tmp") == 0)) {
            std::filesystem::remove(entry.path(), ec);
        }
    }
}

bool isValidFusedJpeg(const std::string& path, int32_t expectedW, int32_t expectedH) {
    std::error_code ec;
    if (!std::filesystem::exists(path, ec)) {
        return false;
    }
    const auto sz = jpegSize(path);
    return sz.ok && sz.value.width == expectedW && sz.value.height == expectedH;
}

}  // namespace

std::string fusedFramesDirPath(const std::string& workDir) {
    return (std::filesystem::path(workDir) / "fused").string();
}

std::string fusedFramePath(const std::string& workDir, int32_t frameId) {
    return (std::filesystem::path(fusedFramesDirPath(workDir)) / formatFusedFileName(frameId)).string();
}

std::vector<std::string> resolveFrameBracketPaths(const FrameInfo& frame) {
    if (frame.exposurePaths.size() >= 3) {
        return {
            frame.exposurePaths[0],
            frame.exposurePaths[1],
            frame.exposurePaths[2],
        };
    }
    if (frame.exposurePaths.size() == kMinBracketExtraFiles) {
        return {
            frame.exposurePaths[0],
            frame.path,
            frame.exposurePaths[1],
        };
    }
    return {};
}

Result<std::array<cv::Point, 3>> computeBracketGlobalShifts(
    const std::array<std::string, 3>& paths,
    int32_t fullWidth,
    int32_t fullHeight
) {
    if (fullWidth <= 0 || fullHeight <= 0) {
        return Result<std::array<cv::Point, 3>>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid dimensions for bracket alignment"
        );
    }

    const int32_t denom = chooseAlignScaleDenom(fullWidth, fullHeight);
    cv::Size workSize0, workSize1, workSize2;

    const auto gray0Res = loadGrayForAlignMtb(paths[0], fullWidth, fullHeight, denom, workSize0);
    if (!gray0Res.ok) {
        return Result<std::array<cv::Point, 3>>::failure(gray0Res.errorCode, gray0Res.errorMessage);
    }
    const auto gray1Res = loadGrayForAlignMtb(paths[1], fullWidth, fullHeight, denom, workSize1);
    if (!gray1Res.ok) {
        return Result<std::array<cv::Point, 3>>::failure(gray1Res.errorCode, gray1Res.errorMessage);
    }
    const auto gray2Res = loadGrayForAlignMtb(paths[2], fullWidth, fullHeight, denom, workSize2);
    if (!gray2Res.ok) {
        return Result<std::array<cv::Point, 3>>::failure(gray2Res.errorCode, gray2Res.errorMessage);
    }

    if (workSize0 != workSize1 || workSize2 != workSize1 ||
        workSize1.width <= 0 || workSize1.height <= 0) {
        return Result<std::array<cv::Point, 3>>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Bracketed exposure images must match in dimensions"
        );
    }

    auto mtb = cv::createAlignMTB(kHdrAlignMaxBits, kHdrAlignExcludeRange, kHdrAlignCut);
    const cv::Point rawShiftDark = mtb->calculateShift(gray1Res.value, gray0Res.value);
    const cv::Point rawShiftBright = mtb->calculateShift(gray1Res.value, gray2Res.value);

    const double scaleToFullX =
        static_cast<double>(fullWidth) / static_cast<double>(workSize1.width);
    const double scaleToFullY =
        static_cast<double>(fullHeight) / static_cast<double>(workSize1.height);

    auto scaleClamped = [&](const cv::Point& workShift) -> cv::Point {
        const int32_t clampedX = std::clamp(workShift.x, -kHdrMaxAlignShiftPx, kHdrMaxAlignShiftPx);
        const int32_t clampedY = std::clamp(workShift.y, -kHdrMaxAlignShiftPx, kHdrMaxAlignShiftPx);
        return cv::Point(
            static_cast<int32_t>(std::lround(static_cast<double>(clampedX) * scaleToFullX)),
            static_cast<int32_t>(std::lround(static_cast<double>(clampedY) * scaleToFullY))
        );
    };

    const std::array<cv::Point, 3> shifts = {
        scaleClamped(rawShiftDark),
        cv::Point(0, 0),
        scaleClamped(rawShiftBright),
    };
    return Result<std::array<cv::Point, 3>>::success(shifts);
}

Status fuseBracketedFrameTiled(
    const std::array<std::string, 3>& paths,
    int32_t width,
    int32_t height,
    const std::string& outPath,
    const CancelCheckFn& cancelCheck
) {
    if (width <= 0 || height <= 0 || outPath.empty()) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid HDR frame fusion parameters"
        );
    }
    for (const std::string& p : paths) {
        const auto dims = jpegSize(p);
        if (!dims.ok) {
            return Status::failure(dims.errorCode, dims.errorMessage);
        }
        if (dims.value.width != width || dims.value.height != height) {
            return Status::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Bracket exposure dimensions mismatch for " + p
            );
        }
    }

    if (checkCancelledWithFn(cancelCheck)) {
        return Status::failure(StitchErrorCode::CANCELLED, "HDR fusion cancelled");
    }

    const auto shiftsRes = computeBracketGlobalShifts(paths, width, height);
    if (!shiftsRes.ok) {
        return Status::failure(shiftsRes.errorCode, shiftsRes.errorMessage);
    }
    const std::array<cv::Point, 3>& shifts = shiftsRes.value;

    StreamingJpegWriter writer;
    const Status openSt = writer.open(
        outPath,
        width,
        height,
        kHdrFusedJpegQuality,
        {},
        true
    );
    if (!openSt.ok) {
        return openSt;
    }

    auto mertens = cv::createMergeMertens(
        kHdrMertensContrastWeight,
        kHdrMertensSaturationWeight,
        kHdrMertensExposureWeight
    );

    // Single reusable horizontal band RGB8 buffer streamed band-by-band into libjpeg-turbo.
    const int32_t maxBandH = std::min(kHdrTileCorePx, height);
    cv::Mat bandRgbBuf(maxBandH, width, CV_8UC3);

    for (int32_t y0 = 0; y0 < height; y0 += kHdrTileCorePx) {
        const int32_t bandH = std::min(kHdrTileCorePx, height - y0);
        for (int32_t x0 = 0; x0 < width; x0 += kHdrTileCorePx) {
            if (checkCancelledWithFn(cancelCheck)) {
                return Status::failure(StitchErrorCode::CANCELLED, "HDR fusion cancelled");
            }

            const int32_t coreW = std::min(kHdrTileCorePx, width - x0);
            const int32_t padX0 = std::max(0, x0 - kHdrTileMarginPx);
            const int32_t padY0 = std::max(0, y0 - kHdrTileMarginPx);
            const int32_t padX1 = std::min(width, x0 + coreW + kHdrTileMarginPx);
            const int32_t padY1 = std::min(height, y0 + bandH + kHdrTileMarginPx);
            const cv::Rect paddedRect(padX0, padY0, padX1 - padX0, padY1 - padY0);

            std::vector<cv::Mat> bracketTiles;
            bracketTiles.reserve(3);
            for (std::size_t k = 0; k < 3; ++k) {
                auto tileRes = decodeShiftedTilePadded(
                    paths[k],
                    width,
                    height,
                    paddedRect,
                    shifts[k]
                );
                if (!tileRes.ok) {
                    return Status::failure(tileRes.errorCode, tileRes.errorMessage);
                }
                bracketTiles.push_back(std::move(tileRes.value));
            }

            cv::Mat fused32f;
            mertens->process(bracketTiles, fused32f);
            bracketTiles.clear();

            const cv::Rect localCoreRect(x0 - padX0, y0 - padY0, coreW, bandH);
            cv::Mat core32f = fused32f(localCoreRect);
            // Mertens outputs float in nominal [0, 1]; clamp and scale * 255 exactly once.
            cv::min(core32f, 1.0, core32f);
            cv::max(core32f, 0.0, core32f);

            cv::Mat coreBgr8;
            core32f.convertTo(coreBgr8, CV_8UC3, kHdrFloatTo8BitScale);

            cv::Mat bandTargetRgb = bandRgbBuf(cv::Rect(x0, 0, coreW, bandH));
            cv::cvtColor(coreBgr8, bandTargetRgb, cv::COLOR_BGR2RGB);
        }

        const Status rowSt = writer.writeRgbRows(
            bandRgbBuf.data,
            bandH,
            static_cast<int32_t>(bandRgbBuf.step)
        );
        if (!rowSt.ok) {
            return rowSt;
        }
    }

    return writer.finish();
}

Result<HdrFusionResult> runHdrFusion(
    const std::vector<FrameInfo>& frames,
    const std::string& workDir,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const CancelCheckFn& cancelCheck
) {
    if (workDir.empty()) {
        return Result<HdrFusionResult>::failure(StitchErrorCode::INVALID_REQUEST, "workDir is empty");
    }
    if (frames.empty()) {
        return Result<HdrFusionResult>::failure(StitchErrorCode::INVALID_REQUEST, "Frame list is empty");
    }

    checkCancelledWithFn(cancelCheck);

    const std::string fusedDir = fusedFramesDirPath(workDir);
    const std::string keyPath = (std::filesystem::path(fusedDir) / kHdrKeyFileName).string();
    const std::string expectedKey = ledger.stageKey(StageId::HDR_FUSE);

    HdrFusionResult result;
    result.frames = frames;

    bool hasFallback = false;
    for (const auto& f : frames) {
        if (resolveFrameBracketPaths(f).size() != 3) {
            hasFallback = true;
            ++result.fallbackCount;
        }
    }
    if (hasFallback) {
        result.warnings.push_back(kMixedHdrSessionWarning);
        logMessage(LogLevel::Warn, "HDR session contains unbracketed frames; using single 0 EV fallback");
    }

    // Fast-path: stage is DONE and all bracketed fused JPEGs exist with valid headers & matching key.
    if (ledger.isDone(StageId::HDR_FUSE)) {
        const auto storedKey = readFileString(keyPath);
        bool allValid = storedKey.ok && storedKey.value == expectedKey;
        std::vector<FrameInfo> cachedFrames = frames;
        int32_t cachedCount = 0;

        if (allValid) {
            for (std::size_t i = 0; i < frames.size(); ++i) {
                if (resolveFrameBracketPaths(frames[i]).size() != 3) {
                    continue;
                }
                const std::string dstPath = fusedFramePath(workDir, frames[i].id);
                if (!isValidFusedJpeg(dstPath, frames[i].width, frames[i].height)) {
                    allValid = false;
                    break;
                }
                cachedFrames[i].path = dstPath;
                ++cachedCount;
            }
        }

        if (allValid) {
            result.frames = std::move(cachedFrames);
            result.skippedCachedCount = cachedCount;
            reporter.jumpCompletedStage(StageId::HDR_FUSE);
            return Result<HdrFusionResult>::success(std::move(result));
        }

        const Status invSt = ledger.invalidateFrom(StageId::HDR_FUSE);
        if (!invSt.ok) {
            return Result<HdrFusionResult>::failure(invSt.errorCode, invSt.errorMessage);
        }
    }

    const Status dirSt = ensureDirectory(fusedDir);
    if (!dirSt.ok) {
        return Result<HdrFusionResult>::failure(dirSt.errorCode, dirSt.errorMessage);
    }

    const auto existingKey = readFileString(keyPath);
    if (!existingKey.ok || existingKey.value != expectedKey) {
        removeDirectoryRecursive(fusedDir);
        const Status recreateSt = ensureDirectory(fusedDir);
        if (!recreateSt.ok) {
            return Result<HdrFusionResult>::failure(recreateSt.errorCode, recreateSt.errorMessage);
        }
        const Status writeKeySt = writeFileAtomic(keyPath, expectedKey);
        if (!writeKeySt.ok) {
            return Result<HdrFusionResult>::failure(writeKeySt.errorCode, writeKeySt.errorMessage);
        }
    } else {
        cleanupStrayTemps(fusedDir);
    }

    reporter.beginStage(StageId::HDR_FUSE);
    const int64_t total = static_cast<int64_t>(frames.size());
    result.fallbackCount = 0;

    for (std::size_t i = 0; i < frames.size(); ++i) {
        if (checkCancelledWithFn(cancelCheck)) {
            return Result<HdrFusionResult>::failure(StitchErrorCode::CANCELLED, "HDR fusion cancelled");
        }

        const FrameInfo& f = frames[i];
        const std::vector<std::string> bracket = resolveFrameBracketPaths(f);
        if (bracket.size() != 3) {
            ++result.fallbackCount;
            reporter.update(static_cast<int64_t>(i + 1), total);
            continue;
        }

        const std::string outPath = fusedFramePath(workDir, f.id);
        if (isValidFusedJpeg(outPath, f.width, f.height)) {
            result.frames[i].path = outPath;
            ++result.skippedCachedCount;
            reporter.update(static_cast<int64_t>(i + 1), total);
            continue;
        }

        const std::array<std::string, 3> triplet = {bracket[0], bracket[1], bracket[2]};
        const Status fuseSt = fuseBracketedFrameTiled(
            triplet,
            f.width,
            f.height,
            outPath,
            cancelCheck
        );
        if (!fuseSt.ok) {
            return Result<HdrFusionResult>::failure(fuseSt.errorCode, fuseSt.errorMessage);
        }

        result.frames[i].path = outPath;
        ++result.fusedCount;
        reporter.update(static_cast<int64_t>(i + 1), total);
    }

    const Status markSt = ledger.markDone(StageId::HDR_FUSE);
    if (!markSt.ok) {
        return Result<HdrFusionResult>::failure(markSt.errorCode, markSt.errorMessage);
    }
    reporter.endStage();
    return Result<HdrFusionResult>::success(std::move(result));
}

}  // namespace spherecam
