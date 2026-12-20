#include "spherecam/tiles.hpp"

#include <nlohmann/json.hpp>

#include <algorithm>
#include <iomanip>
#include <sstream>
#include <string_view>

namespace spherecam {
namespace {

// JSON formatting indentation for work/tiles/grid.json.
constexpr int kGridJsonIndent = 2;

// Minimum zero-pad width for row/col indices in t_rRR_cCC.rgb.
constexpr int kTileNamePadWidth = 2;

// Even-dimension alignment check for edge tiles (Requirement 1).
constexpr int32_t kEdgeTileEvenAlign = 2;

std::string computeBlendKey(
    const std::string& seamsKey,
    int32_t canvasW,
    int32_t numBands,
    std::string_view gainsHash
) {
    uint64_t h = 14695981039346656037ULL;
    auto add = [&](std::string_view tag, std::string_view val) {
        h = fnv1a64Append(h, tag);
        h = fnv1a64Append(h, "=");
        h = fnv1a64Append(h, val);
        h = fnv1a64Append(h, ";");
    };
    add("stage", "BLEND");
    add("prev", seamsKey);
    add("bands", std::to_string(numBands));
    add("canvasW", std::to_string(canvasW));
    if (!gainsHash.empty()) {
        add("gains", gainsHash);
    }
    return toHex64(h);
}

}  // namespace

int32_t tileMarginPx(int32_t numBands) noexcept {
    return computeTileMarginPx(numBands);
}

std::string tilesDirPath(const std::string& workDir) {
    return workDir + "/tiles";
}

std::string tileGridJsonPath(const std::string& workDir) {
    return tilesDirPath(workDir) + "/grid.json";
}

std::string tileFileName(int32_t row, int32_t col) {
    std::ostringstream oss;
    oss << "t_r" << std::setw(kTileNamePadWidth) << std::setfill('0') << row
        << "_c" << std::setw(kTileNamePadWidth) << std::setfill('0') << col << ".rgb";
    return oss.str();
}

std::string tileFilePath(const std::string& workDir, const BlendTile& tile) {
    return tilesDirPath(workDir) + "/" + tile.fileName;
}

Result<TileGridSpec> buildBlendTileGrid(
    int32_t canvasW,
    int32_t canvasH,
    int32_t coreW,
    int32_t coreH,
    int32_t numBands,
    const std::string& seamFinder,
    const std::string& blendKey
) {
    if (canvasW <= 0 || canvasH <= 0 || (canvasW % kEdgeTileEvenAlign) != 0 ||
        (canvasH % kEdgeTileEvenAlign) != 0) {
        return Result<TileGridSpec>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Canvas dimensions must be positive even integers"
        );
    }
    if (coreW <= 0 || coreH <= 0 ||
        (coreW % kTileCoreAlignmentPx) != 0 || (coreH % kTileCoreAlignmentPx) != 0) {
        return Result<TileGridSpec>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Tile core dimensions must be positive multiples of 16"
        );
    }
    if (numBands < 0 || numBands > 8) {
        return Result<TileGridSpec>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "numBands must be in [0, 8]"
        );
    }

    const int32_t margin = (numBands <= 1) ? kTileCoreAlignmentPx : tileMarginPx(numBands);
    const std::vector<TileRect> rawCores = buildTileGrid(canvasW, canvasH, coreW, coreH);

    TileGridSpec spec;
    spec.schemaVersion = kTileGridSchemaVersion;
    spec.canvasW = canvasW;
    spec.canvasH = canvasH;
    spec.tileCoreW = std::min(coreW, canvasW);
    spec.tileCoreH = std::min(coreH, canvasH);
    spec.tileCols = (canvasW + coreW - 1) / coreW;
    spec.tileRows = (canvasH + coreH - 1) / coreH;
    spec.margin = margin;
    spec.numBands = numBands;
    spec.blendBytesPerPx = BLEND_BYTES_PER_PX;
    spec.seamFinder = seamFinder;
    spec.blendKey = blendKey;
    spec.tiles.reserve(rawCores.size());

    for (const TileRect& c : rawCores) {
        if ((c.width % kEdgeTileEvenAlign) != 0 || (c.height % kEdgeTileEvenAlign) != 0) {
            return Result<TileGridSpec>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Edge tile core dimensions must remain multiples of 2"
            );
        }
        BlendTile tile;
        tile.row = c.row;
        tile.col = c.col;
        tile.core = cv::Rect(c.x, c.y, c.width, c.height);

        // Horizontal work range stays unwrapped (may be < 0 or > canvasW across 0/360 seam).
        const int32_t workX0 = c.x - margin;
        const int32_t workX1 = c.x + c.width + margin;
        // Vertical work range clamps strictly to [0, canvasH).
        const int32_t workY0 = std::max(0, c.y - margin);
        const int32_t workY1 = std::min(canvasH, c.y + c.height + margin);
        tile.work = cv::Rect(workX0, workY0, workX1 - workX0, workY1 - workY0);
        tile.fileName = tileFileName(c.row, c.col);
        spec.tiles.push_back(std::move(tile));
    }

    if (spec.blendKey.empty()) {
        spec.blendKey = computeBlendKey("", canvasW, numBands, "");
    }
    return Result<TileGridSpec>::success(std::move(spec));
}

Result<TileGridSpec> buildBlendTileGrid(
    const MemoryPlan& plan,
    const std::string& blendKey
) {
    return buildBlendTileGrid(
        plan.effectiveCanvasW,
        plan.effectiveCanvasH,
        plan.tileCoreW,
        plan.tileCoreH,
        plan.numBands,
        seamFinderToString(plan.seamFinder),
        blendKey
    );
}

Status saveTileGridJson(const std::string& path, const TileGridSpec& grid) {
    if (path.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "grid.json path is empty");
    }

    nlohmann::json tilesArr = nlohmann::json::array();
    for (const auto& t : grid.tiles) {
        tilesArr.push_back(nlohmann::json{
            {"row", t.row},
            {"col", t.col},
            {"file", t.fileName},
            {"core", {
                {"x", t.core.x},
                {"y", t.core.y},
                {"width", t.core.width},
                {"height", t.core.height},
            }},
            {"work", {
                {"x", t.work.x},
                {"y", t.work.y},
                {"width", t.work.width},
                {"height", t.work.height},
            }},
        });
    }

    const nlohmann::json root = {
        {"schemaVersion", grid.schemaVersion},
        {"canvasW", grid.canvasW},
        {"canvasH", grid.canvasH},
        {"tileCoreW", grid.tileCoreW},
        {"tileCoreH", grid.tileCoreH},
        {"tileRows", grid.tileRows},
        {"tileCols", grid.tileCols},
        {"margin", grid.margin},
        {"numBands", grid.numBands},
        {"blendBytesPerPx", grid.blendBytesPerPx},
        {"seamFinder", grid.seamFinder},
        {"blendKey", grid.blendKey},
        {"tiles", std::move(tilesArr)},
    };
    return writeFileAtomic(path, root.dump(kGridJsonIndent) + "\n");
}

Result<TileGridSpec> loadTileGridJson(const std::string& path) {
    const auto raw = readFileString(path);
    if (!raw.ok) {
        return Result<TileGridSpec>::failure(raw.errorCode, raw.errorMessage);
    }
    const nlohmann::json root = nlohmann::json::parse(raw.value, nullptr, false);
    if (root.is_discarded() || !root.is_object() ||
        !root.contains("tiles") || !root.at("tiles").is_array()) {
        return Result<TileGridSpec>::failure(
            StitchErrorCode::IO_ERROR,
            "Malformed tiles grid.json: " + path
        );
    }

    TileGridSpec grid;
    grid.schemaVersion = root.value("schemaVersion", kTileGridSchemaVersion);
    grid.canvasW = root.value("canvasW", 0);
    grid.canvasH = root.value("canvasH", 0);
    grid.tileCoreW = root.value("tileCoreW", 0);
    grid.tileCoreH = root.value("tileCoreH", 0);
    grid.tileRows = root.value("tileRows", 0);
    grid.tileCols = root.value("tileCols", 0);
    grid.margin = root.value("margin", 0);
    grid.numBands = root.value("numBands", 0);
    grid.blendBytesPerPx = root.value("blendBytesPerPx", BLEND_BYTES_PER_PX);
    grid.seamFinder = root.value("seamFinder", std::string("GRAPH_CUT"));
    grid.blendKey = root.value("blendKey", std::string{});

    for (const auto& jt : root.at("tiles")) {
        if (!jt.is_object() || !jt.contains("core") || !jt.contains("work") ||
            !jt.at("core").is_object() || !jt.at("work").is_object()) {
            return Result<TileGridSpec>::failure(
                StitchErrorCode::IO_ERROR,
                "Invalid tile entry in grid.json"
            );
        }
        const auto& jc = jt.at("core");
        const auto& jw = jt.at("work");
        BlendTile t;
        t.row = jt.value("row", 0);
        t.col = jt.value("col", 0);
        t.fileName = jt.value("file", std::string{});
        t.core = cv::Rect(
            jc.value("x", 0), jc.value("y", 0),
            jc.value("width", 0), jc.value("height", 0)
        );
        t.work = cv::Rect(
            jw.value("x", 0), jw.value("y", 0),
            jw.value("width", 0), jw.value("height", 0)
        );
        if (t.core.width <= 0 || t.core.height <= 0 ||
            t.work.width <= 0 || t.work.height <= 0 || t.fileName.empty()) {
            return Result<TileGridSpec>::failure(
                StitchErrorCode::IO_ERROR,
                "Invalid tile rectangle or filename in grid.json"
            );
        }
        grid.tiles.push_back(std::move(t));
    }

    if (grid.canvasW <= 0 || grid.canvasH <= 0 || grid.tiles.empty()) {
        return Result<TileGridSpec>::failure(
            StitchErrorCode::IO_ERROR,
            "Invalid canvas or empty tiles list in grid.json"
        );
    }
    return Result<TileGridSpec>::success(std::move(grid));
}

}  // namespace spherecam
