#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/util.hpp"

namespace spherecam {

enum class SeamFinderKind : int32_t {
    GRAPH_CUT = 0,
    VORONOI = 1,
};

struct StageMemoryMb {
    int32_t preflight = 0;
    int32_t hdrFuse = 0;
    int32_t features = 0;
    int32_t matching = 0;
    int32_t alignment = 0;
    int32_t seams = 0;
    int32_t blend = 0;
    int32_t encode = 0;
    int32_t finalize = 0;
};

struct TileRect {
    int32_t row = 0;
    int32_t col = 0;
    int32_t x = 0;
    int32_t y = 0;
    int32_t width = 0;
    int32_t height = 0;
};

struct MemoryPlan {
    int32_t requestedCanvasW = 0;
    int32_t effectiveCanvasW = 0;
    int32_t effectiveCanvasH = 0;
    int32_t tileCoreW = 0;
    int32_t tileCoreH = 0;
    int32_t tileRows = 0;
    int32_t tileCols = 0;
    int32_t margin = 0;
    int32_t numBands = 0;
    SeamFinderKind seamFinder = SeamFinderKind::GRAPH_CUT;
    int32_t threads = 1;
    double featureMp = 0.75;
    int32_t seamCanvasW = 0;
    StageMemoryMb estimatedPeakMb;
    int32_t overallPeakMb = 0;
};

// Computes ceil(3 * 2^numBands) rounded up to a multiple of 16 (CONTRACT presets).
int32_t computeTileMarginPx(int32_t numBands) noexcept;

// Builds a grid of non-overlapping tiles whose cores exactly partition the canvas.
std::vector<TileRect> buildTileGrid(
    int32_t canvasW,
    int32_t canvasH,
    int32_t tileCoreW,
    int32_t tileCoreH
);

// Plans tiling, bands, seam finder, thread count, and stage RAM estimates before allocation.
// Returns BUDGET_INFEASIBLE when even the smallest candidate tile (256) or stage exceeds budgetMb.
Result<MemoryPlan> planMemory(
    int32_t canvasW,
    int32_t nFrames,
    int32_t maxFrameW,
    int32_t maxFrameH,
    int32_t budgetMb,
    int32_t degradeLevel,
    bool hdr,
    int32_t maxThreads = 4
);

std::string seamFinderToString(SeamFinderKind kind);

}  // namespace spherecam
