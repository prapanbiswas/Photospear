#include "spherecam/memory_plan.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <string>

namespace spherecam {

namespace {

// Bytes per pixel during multiband blending (CV_16SC3 Laplacian + CV_32F weights + dst + mask + pyramid): CONTRACT `presets`.
constexpr int64_t kBlendBytesPerPx = 30;
// Bytes per pixel for one warped frame crop (BGR8 source + CV_16SC3/32F warp buffer + XY remap maps): CONTRACT `presets`.
constexpr int64_t kFrameCropWarpBytesPerPx = 14;
// Baseline process + OpenCV static + allocator overhead in MiB.
constexpr int32_t kBaseOverheadMb = 28;
// Feature detection target working megapixels (0.75 MP): CONTRACT `presets`.
constexpr double kFeatureTargetMp = 0.75;
// Feature extraction working bytes per pixel (BGR8 + gray/Gaussian pyramid + SIFT octaves & descriptors).
constexpr int64_t kFeatureBytesPerPx = 60;
// Estimated SIFT keypoints per frame for matching/alignment working set sizing.
constexpr int64_t kEstimatedKeypointsPerFrame = 4000;
// SIFT 128-D float32 descriptor dimension + keypoint metadata (~256 + 64 bytes/kpt amortized in matcher).
constexpr int64_t kMatchBytesPerKeypoint = 320;
// Bundle adjustment Jacobian + camera parameter scratch per keypoint.
constexpr int64_t kAlignBytesPerKeypoint = 128;
// Seam finding working bytes per warped seam pixel (BGR8 image + seam mask + GraphCut/Voronoi node cost).
constexpr int64_t kSeamBytesPerPx = 8;
// Approximate fraction of seam canvas covered by one 66-degree portrait frame.
constexpr double kSeamFrameCoverageFraction = 1.0 / 3.0;
// Tiled Mertens HDR fusion constants matching hdr_fusion.hpp: 1024 core + 192 margin (3 * 2^6).
constexpr int32_t kHdrTileCorePx = 1024;
constexpr int32_t kHdrTileMarginPx = 192;
constexpr double kHdrFloatBufferChannels = 3.0;
constexpr double kHdrFloatBytesPerChannel = 4.0;
constexpr double kHdrDecodeTileCount = 3.0;
constexpr double kHdrDecodeTileChannels = 3.0;
// Maximum canvas width allowed on degradation level 3: CONTRACT `presets`.
constexpr int32_t kDegrade3MaxCanvasW = 6144;
// Maximum seam/compensation canvas width: CONTRACT `presets`.
constexpr int32_t kSeamMaxCanvasW = 2048;
// Maximum studio equirectangular reference width used to compute frame decode downscaling ratio.
constexpr double kReferenceStudioCanvasW = 12288.0;
// Minimum frame decode scale factor (equivalent to OpenCV IMREAD_REDUCED_COLOR_4 linear scale).
constexpr double kMinFrameDecodeScale = 0.25;
// Number of JPEG scanline rows held in streaming encoder strip buffer (16-px MCU height * 16).
constexpr int32_t kEncodeStripRows = 256;
// Viewer proxy maximum dimensions per CONTRACT `presets` (4096 x 2048 RGB8).
constexpr int32_t kProxyMaxW = 4096;
constexpr int32_t kProxyMaxH = 2048;
// Tile core rounding/alignment quantum: CONTRACT `presets`.
constexpr int32_t kTileQuantumPx = 16;
// One mebibyte in bytes.
constexpr int64_t kBytesPerMib = 1024LL * 1024LL;
// Minimum number of frames required by session schema.
constexpr int32_t kMinSessionFrames = 3;

// Candidate tile core sizes ordered largest-first (all multiples of 16): Prompt 16 spec.
constexpr std::array<int32_t, 7> kCandidateTileCores = {
    2048, 1536, 1024, 768, 512, 384, 256,
};

struct LadderProfile {
    double blendBudgetFactor;
    int32_t numBands;
    SeamFinderKind seamFinder;
    int32_t threads;
    int32_t effectiveCanvasW;
};

int32_t ceilBytesToMb(double bytes) noexcept {
    if (bytes <= 0.0) {
        return 0;
    }
    return static_cast<int32_t>(std::ceil(bytes / static_cast<double>(kBytesPerMib)));
}

LadderProfile resolveLadder(int32_t canvasW, int32_t degradeLevel, int32_t maxThreads) noexcept {
    const int32_t clampedMaxThreads = std::max(1, maxThreads);
    switch (degradeLevel) {
        case 0:
            // Ladder level 0: 1.0 budget factor, 5 bands, GraphCut, maxThreads.
            return {1.0, 5, SeamFinderKind::GRAPH_CUT, clampedMaxThreads, canvasW};
        case 1:
            // Ladder level 1: 0.6 budget factor, 4 bands, GraphCut, maxThreads - 1.
            return {0.6, 4, SeamFinderKind::GRAPH_CUT, std::max(1, clampedMaxThreads - 1), canvasW};
        case 2:
            // Ladder level 2: 0.4 budget factor, 3 bands, Voronoi, 2 threads (clamped by maxThreads).
            return {0.4, 3, SeamFinderKind::VORONOI, std::min(clampedMaxThreads, 2), canvasW};
        case 3:
        default:
            // Ladder level 3: 0.3 budget factor, 3 bands, Voronoi, 1 thread, <= 6144 canvas cap.
            return {0.3, 3, SeamFinderKind::VORONOI, 1, std::min(canvasW, kDegrade3MaxCanvasW)};
    }
}

}  // namespace

int32_t computeTileMarginPx(int32_t numBands) noexcept {
    if (numBands <= 0) {
        return kTileQuantumPx;
    }
    const int32_t rawMargin = 3 * (1 << numBands);
    return ((rawMargin + kTileQuantumPx - 1) / kTileQuantumPx) * kTileQuantumPx;
}

std::vector<TileRect> buildTileGrid(
    int32_t canvasW,
    int32_t canvasH,
    int32_t tileCoreW,
    int32_t tileCoreH
) {
    std::vector<TileRect> grid;
    if (canvasW <= 0 || canvasH <= 0 || tileCoreW <= 0 || tileCoreH <= 0) {
        return grid;
    }

    int32_t row = 0;
    for (int32_t y = 0; y < canvasH; y += tileCoreH, ++row) {
        const int32_t h = std::min(tileCoreH, canvasH - y);
        int32_t col = 0;
        for (int32_t x = 0; x < canvasW; x += tileCoreW, ++col) {
            const int32_t w = std::min(tileCoreW, canvasW - x);
            grid.push_back(TileRect{row, col, x, y, w, h});
        }
    }
    return grid;
}

Result<MemoryPlan> planMemory(
    int32_t canvasW,
    int32_t nFrames,
    int32_t maxFrameW,
    int32_t maxFrameH,
    int32_t budgetMb,
    int32_t degradeLevel,
    bool hdr,
    int32_t maxThreads
) {
    if (canvasW < 256 || (canvasW % 32) != 0) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "canvasW must be >= 256 and divisible by 32 so 2:1 height is a multiple of 16"
        );
    }
    if (nFrames < kMinSessionFrames) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "nFrames must be >= 3"
        );
    }
    if (maxFrameW <= 0 || maxFrameH <= 0) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "maxFrameW and maxFrameH must be > 0"
        );
    }
    if (budgetMb <= 0) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "budgetMb must be > 0"
        );
    }
    if (degradeLevel < 0 || degradeLevel > 3) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "degradeLevel must be in [0, 3]"
        );
    }

    const LadderProfile ladder = resolveLadder(canvasW, degradeLevel, maxThreads);
    const int32_t effW = ladder.effectiveCanvasW;
    const int32_t effH = effW / 2;
    const int32_t margin = computeTileMarginPx(ladder.numBands);

    // One decoded work/crop source image scaled proportionally to the effective output width.
    const double canvasScale = std::clamp(
        static_cast<double>(effW) / kReferenceStudioCanvasW,
        kMinFrameDecodeScale,
        1.0
    );
    const double scaledFramePixels =
        static_cast<double>(maxFrameW) * static_cast<double>(maxFrameH) * canvasScale;
    const double oneDecodedFrameBytes = scaledFramePixels * 3.0;  // BGR8 = 3 bytes/pixel.

    StageMemoryMb stages;
    stages.preflight = kBaseOverheadMb;
    const double hdrPaddedEdge = static_cast<double>(kHdrTileCorePx + 2 * kHdrTileMarginPx);
    const double hdrPaddedTilePx = hdrPaddedEdge * hdrPaddedEdge;
    const double hdrFloatPyramidBytes =
        3.0 * hdrPaddedTilePx * kHdrFloatBufferChannels * kHdrFloatBytesPerChannel;
    const double hdrDecodeTilesBytes =
        kHdrDecodeTileCount * hdrPaddedTilePx * kHdrDecodeTileChannels;
    const double hdrEncodeBandBytes =
        static_cast<double>(maxFrameW) *
        static_cast<double>(std::min(maxFrameH, kHdrTileCorePx)) *
        kHdrDecodeTileChannels;
    stages.hdrFuse = hdr
        ? kBaseOverheadMb + ceilBytesToMb(hdrFloatPyramidBytes + hdrDecodeTilesBytes + hdrEncodeBandBytes)
        : 0;
    stages.features = kBaseOverheadMb + ceilBytesToMb(
        kFeatureTargetMp * 1'000'000.0 * static_cast<double>(kFeatureBytesPerPx)
    );
    stages.matching = kBaseOverheadMb + ceilBytesToMb(
        static_cast<double>(nFrames) *
        static_cast<double>(kEstimatedKeypointsPerFrame * kMatchBytesPerKeypoint)
    );
    stages.alignment = kBaseOverheadMb + ceilBytesToMb(
        static_cast<double>(nFrames) *
        static_cast<double>(kEstimatedKeypointsPerFrame * kAlignBytesPerKeypoint)
    );

    const int32_t seamCanvasW = std::min(kSeamMaxCanvasW, effW / 2);
    const int32_t seamCanvasH = std::max(1, seamCanvasW / 2);
    const double seamPixelsPerFrame =
        static_cast<double>(seamCanvasW) * static_cast<double>(seamCanvasH) * kSeamFrameCoverageFraction;
    stages.seams = kBaseOverheadMb + ceilBytesToMb(
        static_cast<double>(nFrames) * seamPixelsPerFrame * static_cast<double>(kSeamBytesPerPx)
    );

    // Streamed encode holds at most one MCU strip of canvas RGB8 + the 4K viewer proxy RGB8 buffer.
    const double encodeStripBytes =
        static_cast<double>(effW) * static_cast<double>(std::min(effH, kEncodeStripRows)) * 3.0;
    const double proxyRgbBytes =
        static_cast<double>(std::min(effW, kProxyMaxW)) *
        static_cast<double>(std::min(effH, kProxyMaxH)) * 3.0;
    stages.encode = kBaseOverheadMb + ceilBytesToMb(encodeStripBytes + proxyRgbBytes);
    stages.finalize = kBaseOverheadMb;

    const int32_t nonBlendPeakMb = std::max({
        stages.preflight,
        stages.hdrFuse,
        stages.features,
        stages.matching,
        stages.alignment,
        stages.seams,
        stages.encode,
        stages.finalize,
    });
    if (nonBlendPeakMb > budgetMb) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::BUDGET_INFEASIBLE,
            "Estimated non-blend stage peak " + std::to_string(nonBlendPeakMb) +
            " MB exceeds budget " + std::to_string(budgetMb) + " MB"
        );
    }

    const int32_t blendBudgetLimitMb = static_cast<int32_t>(
        std::floor(static_cast<double>(budgetMb) * ladder.blendBudgetFactor)
    );

    int32_t chosenCore = 0;
    int32_t chosenBlendMb = 0;
    for (const int32_t candidate : kCandidateTileCores) {
        const int32_t cw = std::min(candidate, effW);
        const int32_t ch = std::min(candidate, effH);
        const int64_t paddedW = static_cast<int64_t>(cw) + 2LL * margin;
        const int64_t paddedH = static_cast<int64_t>(ch) + 2LL * margin;
        const double paddedPx = static_cast<double>(paddedW) * static_cast<double>(paddedH);
        const double blendBytes = paddedPx * static_cast<double>(kBlendBytesPerPx);
        const double cropWarpBytes = paddedPx * static_cast<double>(kFrameCropWarpBytesPerPx);
        // Active output row strip for assembling completed BGR8 tiles cleanly for one tile row.
        const double stripOutBytes =
            static_cast<double>(effW) * static_cast<double>(ch) * 3.0 * 0.5;

        const int32_t blendEstMb = kBaseOverheadMb + ceilBytesToMb(
            blendBytes + cropWarpBytes + oneDecodedFrameBytes + stripOutBytes
        );
        if (blendEstMb <= blendBudgetLimitMb && blendEstMb <= budgetMb) {
            chosenCore = candidate;
            chosenBlendMb = blendEstMb;
            break;
        }
    }

    if (chosenCore == 0) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::BUDGET_INFEASIBLE,
            "No candidate tile core (>= 256) fits within blend budget " +
            std::to_string(blendBudgetLimitMb) + " MB"
        );
    }

    const int32_t tileCoreW = std::min(chosenCore, effW);
    const int32_t tileCoreH = std::min(chosenCore, effH);
    stages.blend = chosenBlendMb;

    MemoryPlan plan;
    plan.requestedCanvasW = canvasW;
    plan.effectiveCanvasW = effW;
    plan.effectiveCanvasH = effH;
    plan.tileCoreW = tileCoreW;
    plan.tileCoreH = tileCoreH;
    plan.tileCols = (effW + tileCoreW - 1) / tileCoreW;
    plan.tileRows = (effH + tileCoreH - 1) / tileCoreH;
    plan.margin = margin;
    plan.numBands = ladder.numBands;
    plan.seamFinder = ladder.seamFinder;
    plan.threads = ladder.threads;
    plan.featureMp = kFeatureTargetMp;
    plan.seamCanvasW = seamCanvasW;
    plan.estimatedPeakMb = stages;
    plan.overallPeakMb = std::max(nonBlendPeakMb, chosenBlendMb);

    if (plan.overallPeakMb > budgetMb) {
        return Result<MemoryPlan>::failure(
            StitchErrorCode::BUDGET_INFEASIBLE,
            "Overall peak " + std::to_string(plan.overallPeakMb) +
            " MB exceeds budget " + std::to_string(budgetMb) + " MB"
        );
    }

    return Result<MemoryPlan>::success(std::move(plan));
}

std::string seamFinderToString(SeamFinderKind kind) {
    switch (kind) {
        case SeamFinderKind::GRAPH_CUT:
            return "GRAPH_CUT";
        case SeamFinderKind::VORONOI:
            return "VORONOI";
    }
    return "GRAPH_CUT";
}

}  // namespace spherecam
