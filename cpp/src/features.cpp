#include "spherecam/features.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cctype>
#include <cmath>
#include <filesystem>
#include <numeric>
#include <utility>

#include "spherecam/feature_io.hpp"
#include "spherecam/image_io.hpp"

namespace spherecam {
namespace {

// Lowe / OpenCV SIFT detector defaults required by Prompt 18 (CV_32F descriptors).
constexpr int kSiftNFeatures = 0;
constexpr int kSiftNOctaveLayers = 3;
constexpr double kSiftContrastThreshold = 0.04;
constexpr double kSiftEdgeThreshold = 10.0;
constexpr double kSiftSigma = 1.6;

// Check cancellation periodically inside keypoint bucketing loops.
constexpr std::size_t kCancelCheckInterval = 256;

std::string toUpperAscii(std::string s) {
    for (char& ch : s) {
        ch = static_cast<char>(std::toupper(static_cast<unsigned char>(ch)));
    }
    return s;
}

cv::Ptr<cv::Feature2D> createFeatureDetector(FeatureKind kind) {
    if (kind == FeatureKind::AKAZE) {
        return cv::AKAZE::create();
    }
    return cv::SIFT::create(
        kSiftNFeatures,
        kSiftNOctaveLayers,
        kSiftContrastThreshold,
        kSiftEdgeThreshold,
        kSiftSigma
    );
}

int32_t defaultDescriptorType(FeatureKind kind) noexcept {
    return (kind == FeatureKind::AKAZE) ? CV_8U : CV_32F;
}

}  // namespace

Result<FeatureKind> parseFeatureKind(const std::string& name) {
    const std::string upper = toUpperAscii(name);
    if (upper == "SIFT") {
        return Result<FeatureKind>::success(FeatureKind::SIFT);
    }
    if (upper == "AKAZE") {
        return Result<FeatureKind>::success(FeatureKind::AKAZE);
    }
    return Result<FeatureKind>::failure(
        StitchErrorCode::INVALID_REQUEST,
        "Unsupported featureType (expected SIFT or AKAZE): " + name
    );
}

std::string featureKindToString(FeatureKind kind) {
    return (kind == FeatureKind::AKAZE) ? "AKAZE" : "SIFT";
}

BucketedFeatures bucketKeypointsGrid(
    const std::vector<cv::KeyPoint>& keypoints,
    const cv::Mat& descriptors,
    const cv::Size& imageSize,
    int32_t gridCols,
    int32_t gridRows,
    int32_t maxFeatures
) {
    BucketedFeatures out;
    if (keypoints.empty() || maxFeatures <= 0) {
        return out;
    }

    const bool hasDesc = !descriptors.empty() &&
                         descriptors.rows == static_cast<int>(keypoints.size());

    if (keypoints.size() <= static_cast<std::size_t>(maxFeatures)) {
        out.keypoints = keypoints;
        if (hasDesc) {
            out.descriptors = descriptors.isContinuous() ? descriptors.clone() : descriptors.clone();
        }
        return out;
    }

    const int32_t cols = std::max<int32_t>(1, gridCols);
    const int32_t rows = std::max<int32_t>(1, gridRows);
    const std::size_t numCells = static_cast<std::size_t>(cols) * static_cast<std::size_t>(rows);
    const double cellW = static_cast<double>(std::max<int32_t>(1, imageSize.width)) / static_cast<double>(cols);
    const double cellH = static_cast<double>(std::max<int32_t>(1, imageSize.height)) / static_cast<double>(rows);

    std::vector<std::vector<std::size_t>> cells(numCells);
    for (std::size_t i = 0; i < keypoints.size(); ++i) {
        if ((i % kCancelCheckInterval) == 0) {
            checkCancelled();
        }
        const float px = keypoints[i].pt.x;
        const float py = keypoints[i].pt.y;
        int32_t c = static_cast<int32_t>(std::floor(static_cast<double>(px) / cellW));
        int32_t r = static_cast<int32_t>(std::floor(static_cast<double>(py) / cellH));
        c = std::clamp(c, 0, cols - 1);
        r = std::clamp(r, 0, rows - 1);
        cells[static_cast<std::size_t>(r) * static_cast<std::size_t>(cols) + static_cast<std::size_t>(c)]
            .push_back(i);
    }

    auto byResponseDesc = [&keypoints](std::size_t a, std::size_t b) {
        if (keypoints[a].response != keypoints[b].response) {
            return keypoints[a].response > keypoints[b].response;
        }
        return a < b;
    };

    for (auto& cell : cells) {
        if (cell.size() > 1) {
            std::sort(cell.begin(), cell.end(), byResponseDesc);
        }
    }

    std::vector<bool> picked(keypoints.size(), false);
    std::vector<std::size_t> selected;
    selected.reserve(static_cast<std::size_t>(maxFeatures));

    const std::size_t targetCount = static_cast<std::size_t>(maxFeatures);
    const std::size_t perCellQuota = targetCount / numCells;

    if (perCellQuota > 0) {
        for (const auto& cell : cells) {
            const std::size_t take = std::min(perCellQuota, cell.size());
            for (std::size_t k = 0; k < take && selected.size() < targetCount; ++k) {
                const std::size_t idx = cell[k];
                picked[idx] = true;
                selected.push_back(idx);
            }
        }
    } else {
        // When maxFeatures < numCells, pick at most 1 top keypoint per cell ranked by cell peak response.
        std::vector<std::size_t> cellBest;
        cellBest.reserve(numCells);
        for (const auto& cell : cells) {
            if (!cell.empty()) {
                cellBest.push_back(cell.front());
            }
        }
        std::sort(cellBest.begin(), cellBest.end(), byResponseDesc);
        for (std::size_t idx : cellBest) {
            if (selected.size() >= targetCount) {
                break;
            }
            picked[idx] = true;
            selected.push_back(idx);
        }
    }

    if (selected.size() < targetCount) {
        std::vector<std::size_t> remainder;
        remainder.reserve(keypoints.size() - selected.size());
        for (std::size_t i = 0; i < keypoints.size(); ++i) {
            if (!picked[i]) {
                remainder.push_back(i);
            }
        }
        const std::size_t need = targetCount - selected.size();
        if (remainder.size() > need) {
            std::nth_element(
                remainder.begin(),
                remainder.begin() + static_cast<std::ptrdiff_t>(need),
                remainder.end(),
                byResponseDesc
            );
            remainder.resize(need);
        }
        std::sort(remainder.begin(), remainder.end(), byResponseDesc);
        for (std::size_t idx : remainder) {
            picked[idx] = true;
            selected.push_back(idx);
        }
    }

    out.keypoints.reserve(selected.size());
    if (hasDesc) {
        out.descriptors.create(static_cast<int>(selected.size()), descriptors.cols, descriptors.type());
    }

    for (std::size_t outRow = 0; outRow < selected.size(); ++outRow) {
        if ((outRow % kCancelCheckInterval) == 0) {
            checkCancelled();
        }
        const std::size_t srcRow = selected[outRow];
        out.keypoints.push_back(keypoints[srcRow]);
        if (hasDesc) {
            descriptors.row(static_cast<int>(srcRow))
                .copyTo(out.descriptors.row(static_cast<int>(outRow)));
        }
    }

    return out;
}

Result<FeatureSet> extractFeatures(
    const std::vector<FrameInfo>& frames,
    const std::string& workDir,
    const MemoryPlan& plan,
    FeatureKind featureKind,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const DetectorCallHook& onDetectorCall
) {
    if (workDir.empty()) {
        return Result<FeatureSet>::failure(StitchErrorCode::INVALID_REQUEST, "workDir is empty");
    }
    if (frames.empty()) {
        return Result<FeatureSet>::failure(StitchErrorCode::INVALID_REQUEST, "Frame list is empty");
    }
    if (plan.featureMp <= 0.0) {
        return Result<FeatureSet>::failure(StitchErrorCode::INVALID_REQUEST, "plan.featureMp must be > 0");
    }

    try {
        checkCancelled();

        const std::string featDir = (std::filesystem::path(workDir) / "features").string();
        const Status dirStatus = ensureDirectory(featDir);
        if (!dirStatus.ok) {
            return Result<FeatureSet>::failure(dirStatus.errorCode, dirStatus.errorMessage);
        }

        FeatureSet result;
        result.featureKind = featureKind;
        result.frames.reserve(frames.size());

        // Checkpoint fast-path: verify headers exist cleanly on disk without running detector or holding descriptors.
        if (ledger.isDone(StageId::FEATURES)) {
            bool allHeadersValid = true;
            std::vector<FrameFeatureMeta> cachedMeta;
            cachedMeta.reserve(frames.size());
            int64_t cachedTotalKps = 0;
            int32_t cachedFeatureless = 0;

            for (const FrameInfo& frame : frames) {
                checkCancelled();
                const std::string path = featureFilePath(workDir, frame.id);
                const Result<FrameFeatureHeader> hdr = loadFeatureHeader(path);
                if (!hdr.ok || hdr.value.frameId != frame.id) {
                    allHeadersValid = false;
                    break;
                }
                FrameFeatureMeta meta;
                meta.frameId = hdr.value.frameId;
                meta.featPath = path;
                meta.imgSize = cv::Size(hdr.value.workWidth, hdr.value.workHeight);
                meta.scaleToFull = hdr.value.scaleToFull;
                meta.keypointCount = hdr.value.keypointCount;
                meta.featureless = hdr.value.featureless;
                meta.descriptorType = hdr.value.descriptorType;
                meta.descriptorCols = hdr.value.descriptorCols;
                cachedTotalKps += static_cast<int64_t>(meta.keypointCount);
                if (meta.featureless) {
                    ++cachedFeatureless;
                }
                cachedMeta.push_back(std::move(meta));
            }

            if (allHeadersValid) {
                result.frames = std::move(cachedMeta);
                result.totalKeypoints = cachedTotalKps;
                result.featurelessCount = cachedFeatureless;
                result.resumedFromCheckpoint = true;
                result.detectorCalls = 0;
                reporter.jumpCompletedStage(StageId::FEATURES);
                return Result<FeatureSet>::success(std::move(result));
            }
            const Status inv = ledger.invalidateFrom(StageId::FEATURES);
            if (!inv.ok) {
                return Result<FeatureSet>::failure(inv.errorCode, inv.errorMessage);
            }
        }

        reporter.beginStage(StageId::FEATURES);
        const cv::Ptr<cv::Feature2D> detector = createFeatureDetector(featureKind);
        const int64_t totalFrames = static_cast<int64_t>(frames.size());

        for (std::size_t i = 0; i < frames.size(); ++i) {
            checkCancelled();
            const FrameInfo& frame = frames[i];

            Result<LoadedImage> loaded = loadForWork(frame.path, plan.featureMp);
            if (!loaded.ok) {
                return Result<FeatureSet>::failure(loaded.errorCode, loaded.errorMessage);
            }

            const cv::Size workSize = loaded.value.bgr8.size();
            const double scaleToFull =
                (loaded.value.scale > 0.0) ? (1.0 / loaded.value.scale) : 1.0;

            cv::Mat gray;
            cv::cvtColor(loaded.value.bgr8, gray, cv::COLOR_BGR2GRAY);
            loaded.value.bgr8.release();
            checkCancelled();

            std::vector<cv::KeyPoint> rawKeypoints;
            cv::Mat rawDescriptors;
            detector->detectAndCompute(gray, cv::noArray(), rawKeypoints, rawDescriptors);
            gray.release();

            ++result.detectorCalls;
            if (onDetectorCall) {
                onDetectorCall(frame.id);
            }
            checkCancelled();

            BucketedFeatures bucketed = bucketKeypointsGrid(
                rawKeypoints,
                rawDescriptors,
                workSize,
                kFeatureGridCols,
                kFeatureGridRows,
                kMaxFeaturesPerFrame
            );
            rawDescriptors.release();
            rawKeypoints.clear();
            rawKeypoints.shrink_to_fit();

            const uint32_t kpCount = static_cast<uint32_t>(bucketed.keypoints.size());
            const bool featureless =
                static_cast<int32_t>(kpCount) < kMinFeaturesForMatching;
            const int32_t descType = bucketed.descriptors.empty()
                                         ? defaultDescriptorType(featureKind)
                                         : bucketed.descriptors.type();
            const int32_t descCols = bucketed.descriptors.empty()
                                         ? 0
                                         : bucketed.descriptors.cols;

            const std::string featPath = featureFilePath(workDir, frame.id);
            {
                FrameFeatureData fileData;
                fileData.frameId = frame.id;
                fileData.workWidth = workSize.width;
                fileData.workHeight = workSize.height;
                fileData.scaleToFull = scaleToFull;
                fileData.featureless = featureless;
                fileData.descriptorType = descType;
                fileData.descriptorCols = descCols;
                fileData.keypoints = std::move(bucketed.keypoints);
                fileData.descriptors = std::move(bucketed.descriptors);

                const Status saveSt = saveFeatures(featPath, fileData);
                fileData.descriptors.release();
                fileData.keypoints.clear();
                if (!saveSt.ok) {
                    return Result<FeatureSet>::failure(saveSt.errorCode, saveSt.errorMessage);
                }
            }

            FrameFeatureMeta meta;
            meta.frameId = frame.id;
            meta.featPath = featPath;
            meta.imgSize = workSize;
            meta.scaleToFull = scaleToFull;
            meta.keypointCount = kpCount;
            meta.featureless = featureless;
            meta.descriptorType = descType;
            meta.descriptorCols = descCols;

            result.totalKeypoints += static_cast<int64_t>(kpCount);
            if (featureless) {
                ++result.featurelessCount;
            }
            result.frames.push_back(std::move(meta));

            reporter.update(static_cast<int64_t>(i + 1), totalFrames);
        }

        const Status doneStatus = ledger.markDone(StageId::FEATURES);
        if (!doneStatus.ok) {
            return Result<FeatureSet>::failure(doneStatus.errorCode, doneStatus.errorMessage);
        }
        reporter.endStage();

        return Result<FeatureSet>::success(std::move(result));
    } catch (const CancelledException&) {
        return Result<FeatureSet>::failure(
            StitchErrorCode::CANCELLED,
            "Feature extraction cancelled"
        );
    }
}

Result<FeatureSet> extractFeatures(
    const SessionData& session,
    const std::string& sessionDir,
    const std::string& workDir,
    const MemoryPlan& plan,
    FeatureKind featureKind,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const DetectorCallHook& onDetectorCall
) {
    const Result<std::vector<FrameInfo>> framesRes = buildFrameInfos(session, sessionDir);
    if (!framesRes.ok) {
        return Result<FeatureSet>::failure(framesRes.errorCode, framesRes.errorMessage);
    }
    return extractFeatures(
        framesRes.value,
        workDir,
        plan,
        featureKind,
        reporter,
        ledger,
        onDetectorCall
    );
}

}  // namespace spherecam
