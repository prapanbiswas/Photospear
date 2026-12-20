#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/memory_plan.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Blend bytes per pixel (CV_16SC3 Laplacian + CV_32F/16S weights + dst + mask + pyramid): CONTRACT `presets`.
inline constexpr int32_t BLEND_BYTES_PER_PX = 30;

// Default multiband tile margin at 5 bands (3 * 2^5 = 96 px): CONTRACT `presets`.
inline constexpr int32_t TILE_MARGIN_PX = 96;

// Schema version for work/tiles/grid.json.
inline constexpr int32_t kTileGridSchemaVersion = 1;

// Tile core alignment quantum in pixels: CONTRACT `presets`.
inline constexpr int32_t kTileCoreAlignmentPx = 16;

// Raw RGB8 byte channels per pixel written to work/tiles/t_rRR_cCC.rgb.
inline constexpr int32_t kTileRgbChannels = 3;

struct BlendTile {
    int32_t row = 0;
    int32_t col = 0;
    cv::Rect core;       // Non-overlapping canvas partition [0, canvasW) x [0, canvasH)
    cv::Rect work;       // Unwrapped horizontal core +/- margin; vertical clamped to [0, canvasH)
    std::string fileName;
};

struct TileGridSpec {
    int32_t schemaVersion = kTileGridSchemaVersion;
    int32_t canvasW = 0;
    int32_t canvasH = 0;
    int32_t tileCoreW = 0;
    int32_t tileCoreH = 0;
    int32_t tileRows = 0;
    int32_t tileCols = 0;
    int32_t margin = 0;
    int32_t numBands = 0;
    int32_t blendBytesPerPx = BLEND_BYTES_PER_PX;
    std::string seamFinder = "GRAPH_CUT";
    std::string blendKey;
    std::vector<BlendTile> tiles;
};

// Computes ceil(3 * 2^numBands / 16) * 16 per CONTRACT `presets` (>= 96 at 5 bands).
int32_t tileMarginPx(int32_t numBands) noexcept;

// Returns <workDir>/tiles, <workDir>/tiles/grid.json, t_rRR_cCC.rgb, and full tile file path.
std::string tilesDirPath(const std::string& workDir);
std::string tileGridJsonPath(const std::string& workDir);
std::string tileFileName(int32_t row, int32_t col);
std::string tileFilePath(const std::string& workDir, const BlendTile& tile);

// Builds an exact-partition BlendTile grid with horizontally unwrapped margins and vertically clamped bounds.
Result<TileGridSpec> buildBlendTileGrid(
    int32_t canvasW,
    int32_t canvasH,
    int32_t coreW,
    int32_t coreH,
    int32_t numBands,
    const std::string& seamFinder = "GRAPH_CUT",
    const std::string& blendKey = ""
);

Result<TileGridSpec> buildBlendTileGrid(
    const MemoryPlan& plan,
    const std::string& blendKey = ""
);

// Atomically persists and loads work/tiles/grid.json.
Status saveTileGridJson(const std::string& path, const TileGridSpec& grid);
Result<TileGridSpec> loadTileGridJson(const std::string& path);

}  // namespace spherecam
