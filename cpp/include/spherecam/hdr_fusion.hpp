#pragma once

#include <opencv2/core.hpp>

#include <array>
#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/checkpoint.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/jpeg_writer.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Core tile width and height processed at once during Mertens fusion (bounded memory).
inline constexpr int32_t kHdrTileCorePx = 1024;
// Mertens Laplacian pyramid depth assumed for tile overlap margin (3 * 2^6 = 192 px).
inline constexpr int32_t kHdrMertensLevels = 6;
// Overlap margin decoded around each 1024x1024 tile core to eliminate tile seam halos.
inline constexpr int32_t kHdrTileMarginPx = 3 * (1 << kHdrMertensLevels);
// Maximum per-axis translation shift tolerated by AlignMTB at the ~1 MP working resolution.
inline constexpr int32_t kHdrMaxAlignShiftPx = 4;
// JPEG quality used for fused work/fused/fNNN.jpg outputs (>= 95 forces 4:4:4 sampling).
inline constexpr int32_t kHdrFusedJpegQuality = 95;
// Warning emitted in stitch_report.json when an HDR session contains unbracketed frames.
inline constexpr const char* kMixedHdrSessionWarning = "MIXED_HDR_SESSION_FALLBACK";

struct HdrFusionResult {
    std::vector<FrameInfo> frames;
    std::vector<std::string> warnings;
    int32_t fusedCount = 0;
    int32_t fallbackCount = 0;
    int32_t skippedCachedCount = 0;
};

// Returns <workDir>/fused.
std::string fusedFramesDirPath(const std::string& workDir);

// Returns <workDir>/fused/fNNN.jpg for frameId.
std::string fusedFramePath(const std::string& workDir, int32_t frameId);

// Resolves ordered bracket paths [m2, 0ev, p2] from FrameInfo, or empty when frame is unbracketed.
std::vector<std::string> resolveFrameBracketPaths(const FrameInfo& frame);

// Computes global integer translation shifts relative to paths[1] (0 EV) on a ~1 MP downscale
// using cv::createAlignMTB() clamped to +-4 px at the working level, scaled back to full res.
Result<std::array<cv::Point, 3>> computeBracketGlobalShifts(
    const std::array<std::string, 3>& paths,
    int32_t fullWidth,
    int32_t fullHeight
);

// Fuses 3 bracketed JPEGs [m2, 0ev, p2] in bounded memory using 1024x1024 tiles (+192 px margin),
// AlignMTB global alignment, Mertens (1,1,1) clamped once to [0,1]*255, and band-streamed JPEG.
Status fuseBracketedFrameTiled(
    const std::array<std::string, 3>& paths,
    int32_t width,
    int32_t height,
    const std::string& outPath,
    const CancelCheckFn& cancelCheck = nullptr
);

// Executes Stage 1 (HDR_FUSE) across all frames with per-frame checkpointing and tile cancellation.
// Updates FrameInfo::path cleanly for fused frames and records warnings for mixed sessions.
Result<HdrFusionResult> runHdrFusion(
    const std::vector<FrameInfo>& frames,
    const std::string& workDir,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const CancelCheckFn& cancelCheck = nullptr
);

}  // namespace spherecam
