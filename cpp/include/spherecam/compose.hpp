#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/camera_io.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/seams.hpp"
#include "spherecam/session.hpp"
#include "spherecam/tiles.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Schema version for work/blend.json summary metadata.
inline constexpr int32_t kBlendSummarySchemaVersion = 1;

// Default maximum preview width for stitch_cli --stage preview (Requirement 7).
inline constexpr int32_t kDefaultBlendPreviewMaxWidth = 2048;

struct ComposeOptions {
    // Optional override for tests (e.g., 1-tile reference equivalence test); empty/0 uses plan.
    int32_t overrideCoreW = 0;
    int32_t overrideCoreH = 0;
    // Optional seam-mask scale/ownership check toggle (verified in tests).
    bool verifyNoCoveredUnowned = false;
};

struct BlendResult {
    TileGridSpec grid;
    int32_t scaleDenom = 1;
    int32_t tilesTotal = 0;
    int32_t tilesComputed = 0;
    int32_t tilesResumed = 0;
    int64_t totalCorePixels = 0;
    int64_t uncoveredPixels = 0;
    double uncoveredFraction = 0.0;
    int64_t unownedCoveredCheckPixels = 0;
    bool resumedFromCheckpoint = false;
    std::string blendKey;
};

// Computes deterministic FNV-1a hex hash of loaded per-frame gains for the BLEND checkpoint key.
std::string computeGainsHash(const std::vector<FrameGain>& gains);

// Stage 6 (BLEND): tile-by-tile multiband blending into work/tiles/t_rRR_cCC.rgb + grid.json.
// Supports per-tile checkpoint resume, fractional per-frame progress, and clean cancellation.
Result<BlendResult> composeTiles(
    const SessionData& session,
    const std::vector<FrameInfo>& frames,
    const AlignedCamerasFile& cameras,
    const SeamsResult& seams,
    const std::string& workDir,
    const MemoryPlan& plan,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const ComposeOptions& options = {}
);

// Streams completed RGB8 tile files row by row into a downscaled PNG preview (<= maxWidth wide).
Status assembleBlendPreview(
    const std::string& workDir,
    const std::string& outPngPath,
    int32_t maxWidth = kDefaultBlendPreviewMaxWidth
);

}  // namespace spherecam
