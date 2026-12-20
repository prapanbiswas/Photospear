#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/camera_io.hpp"
#include "spherecam/canvas.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/gain.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"
#include "spherecam/warp.hpp"

namespace spherecam {

// Schema version for work/seams.json.
inline constexpr int32_t kSeamsSchemaVersion = 1;

// Minimum fraction of a frame's warped footprint it must own before emitting FRAME_MOSTLY_HIDDEN.
inline constexpr double kMostlyHiddenThresholdFraction = 0.01;

// Minimum linear decode scale and target megapixels when decoding frames for seam/gain stage.
inline constexpr double kMinSeamDecodeScale = 0.05;
inline constexpr double kMinSeamTargetMp = 0.02;

struct SeamFrameInfo {
    int32_t frameId = 0;
    FrameFootprint roi;
    int64_t footprintPixels = 0;
    int64_t ownedPixels = 0;
    std::string maskFile;
};

struct SeamsJsonData {
    int32_t schemaVersion = kSeamsSchemaVersion;
    int32_t seamCanvasW = 0;
    int32_t seamCanvasH = 0;
    double seamScale = 0.0;
    std::string seamFinder = "GRAPH_CUT";
    double coveredFraction = 0.0;
    int64_t unownedPixels = 0;
    double meanSeamLengthPx = 0.0;
    double seamEnergy = 0.0;
    int32_t mostlyHiddenFrameCount = 0;
    std::vector<std::string> warnings;
    std::vector<SeamFrameInfo> frames;
};

struct SeamsResult {
    SeamsJsonData metadata;
    std::vector<FrameGain> gains;
    // Mutually exclusive ownership masks (CV_8UC1, 255/0) matching each frame's ROI.
    std::vector<cv::Mat> seamMasks;
    bool resumedFromCheckpoint = false;
};

// Returns <workDir>/seams.json and <workDir>/seams/sNNN.png paths.
std::string seamsJsonPath(const std::string& workDir);
std::string seamMaskFileName(int32_t frameId);
std::string seamMaskPath(const std::string& workDir, int32_t frameId);

// Core wrap-aware seam estimation on already-warped frames and precomputed per-frame gains.
// Releases temporary image buffers immediately once seams are folded, guarantees 0 unowned covered
// pixels and strictly exclusive ownership, and computes all Prompt 20 quality metrics.
// Note: warpedFrames[i].bgr8 is cleared inside this call to keep peak RSS within budget.
Result<SeamsResult> findSeamsFromWarped(
    std::vector<WarpedFrame>& warpedFrames,
    const std::vector<FrameGain>& gains,
    int32_t seamCanvasW,
    SeamFinderKind finderKind,
    double seamScale = 0.0
);

// Full Stage 5 (SEAMS): checkpointed decode-once -> warp -> linear-light gain compensation ->
// wrap-aware seam finding -> atomic work/gains.bin + work/seams/sNNN.png + work/seams.json.
Result<SeamsResult> findSeams(
    const SessionData& session,
    const std::vector<FrameInfo>& frames,
    const AlignedCamerasFile& cameras,
    const std::string& workDir,
    const MemoryPlan& plan,
    ProgressReporter& reporter,
    CheckpointLedger& ledger
);

// Loads and validates work/seams.json.
Result<SeamsJsonData> loadSeamsJson(const std::string& path);

// Renders a distinct-colour ownership preview with crisp seam outlines to outPngPath (atomic write).
Status renderSeamsPreview(const SeamsResult& result, const std::string& outPngPath);

}  // namespace spherecam
