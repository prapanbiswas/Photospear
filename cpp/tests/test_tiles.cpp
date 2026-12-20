#include <doctest/doctest.h>

#include <algorithm>
#include <cstdint>
#include <filesystem>
#include <set>
#include <string>
#include <vector>

#include "spherecam/memory_plan.hpp"
#include "spherecam/tiles.hpp"
#include "spherecam/util.hpp"

TEST_CASE("tile constants and margin formula match CONTRACT presets") {
    CHECK(spherecam::BLEND_BYTES_PER_PX == 30);
    CHECK(spherecam::TILE_MARGIN_PX == 96);

    CHECK(spherecam::tileMarginPx(1) == 16);
    CHECK(spherecam::tileMarginPx(2) == 16);
    CHECK(spherecam::tileMarginPx(3) == 32);
    CHECK(spherecam::tileMarginPx(4) == 48);
    CHECK(spherecam::tileMarginPx(5) == 96);
    CHECK(spherecam::tileMarginPx(6) == 192);
}

TEST_CASE("buildBlendTileGrid partitions 4096/6144/8192/12288 across all candidate cores") {
    const std::vector<int32_t> canvasWidths = {4096, 6144, 8192, 12288};
    const std::vector<int32_t> candidateCores = {2048, 1536, 1024, 768, 512, 384, 256};

    for (int32_t canvasW : canvasWidths) {
        const int32_t canvasH = canvasW / 2;
        for (int32_t candCore : candidateCores) {
            const int32_t coreW = std::min(candCore, canvasW);
            const int32_t coreH = std::min(candCore, canvasH);
            const auto gridRes = spherecam::buildBlendTileGrid(
                canvasW, canvasH, coreW, coreH, 5, "GRAPH_CUT", "test_key"
            );
            REQUIRE(gridRes.ok);
            const spherecam::TileGridSpec& grid = gridRes.value;
            CHECK(grid.margin == 96);
            CHECK(grid.blendBytesPerPx == 30);
            CHECK(!grid.tiles.empty());

            // Verify exact non-overlapping core coverage using row/col slice accounting.
            std::vector<int32_t> colStarts;
            std::vector<int32_t> colWidths;
            std::vector<int32_t> rowStarts;
            std::vector<int32_t> rowHeights;

            int64_t areaSum = 0;
            for (const spherecam::BlendTile& t : grid.tiles) {
                CHECK(t.core.width > 0);
                CHECK(t.core.height > 0);
                CHECK((t.core.width % 2) == 0);
                CHECK((t.core.height % 2) == 0);
                if (t.col < grid.tileCols - 1) {
                    CHECK((t.core.width % 16) == 0);
                }
                if (t.row < grid.tileRows - 1) {
                    CHECK((t.core.height % 16) == 0);
                }
                CHECK(t.core.x >= 0);
                CHECK(t.core.y >= 0);
                CHECK(t.core.x + t.core.width <= canvasW);
                CHECK(t.core.y + t.core.height <= canvasH);
                areaSum += static_cast<int64_t>(t.core.width) * static_cast<int64_t>(t.core.height);

                // Unwrapped horizontal work bounds, clamped vertical work bounds.
                CHECK(t.work.x == t.core.x - grid.margin);
                CHECK(t.work.x + t.work.width == t.core.x + t.core.width + grid.margin);
                if (t.col == 0) {
                    CHECK(t.work.x < 0);
                }
                if (t.col == grid.tileCols - 1) {
                    CHECK(t.work.x + t.work.width > canvasW);
                }
                CHECK(t.work.y >= 0);
                CHECK(t.work.y + t.work.height <= canvasH);
                if (t.row == 0) {
                    CHECK(t.work.y == 0);
                }
                if (t.row == grid.tileRows - 1) {
                    CHECK(t.work.y + t.work.height == canvasH);
                }
                if (t.row == 0) {
                    colStarts.push_back(t.core.x);
                    colWidths.push_back(t.core.width);
                }
                if (t.col == 0) {
                    rowStarts.push_back(t.core.y);
                    rowHeights.push_back(t.core.height);
                }
            }

            CHECK(areaSum == static_cast<int64_t>(canvasW) * static_cast<int64_t>(canvasH));
            REQUIRE(static_cast<int32_t>(colStarts.size()) == grid.tileCols);
            REQUIRE(static_cast<int32_t>(rowStarts.size()) == grid.tileRows);
            int32_t xCursor = 0;
            for (int32_t c = 0; c < grid.tileCols; ++c) {
                CHECK(colStarts[static_cast<std::size_t>(c)] == xCursor);
                xCursor += colWidths[static_cast<std::size_t>(c)];
            }
            CHECK(xCursor == canvasW);
            int32_t yCursor = 0;
            for (int32_t r = 0; r < grid.tileRows; ++r) {
                CHECK(rowStarts[static_cast<std::size_t>(r)] == yCursor);
                yCursor += rowHeights[static_cast<std::size_t>(r)];
            }
            CHECK(yCursor == canvasH);
        }
    }
}

TEST_CASE("buildBlendTileGrid handles non-divisible edges cleanly and round-trips grid.json") {
    const auto planRes = spherecam::planMemory(4096, 20, 4000, 3000, 300, 1, false, 4);
    REQUIRE(planRes.ok);
    const auto gridRes = spherecam::buildBlendTileGrid(planRes.value, "deadbeef1234");
    REQUIRE(gridRes.ok);
    CHECK(gridRes.value.margin == 48);  // degrade level 1 -> 4 bands -> margin 48
    CHECK(gridRes.value.numBands == 4);

    // Check unique deterministic t_rRR_cCC.rgb filenames.
    std::set<std::string> names;
    for (const auto& t : gridRes.value.tiles) {
        CHECK(t.fileName == spherecam::tileFileName(t.row, t.col));
        CHECK(names.insert(t.fileName).second);
    }

    const auto tmpDir = std::filesystem::temp_directory_path() / "spherecam_test_tiles";
    spherecam::removeDirectoryRecursive(tmpDir.string());
    REQUIRE(spherecam::ensureDirectory(tmpDir.string()).ok);

    const std::string gPath = spherecam::tileGridJsonPath(tmpDir.string());
    REQUIRE(spherecam::saveTileGridJson(gPath, gridRes.value).ok);

    const auto loadedRes = spherecam::loadTileGridJson(gPath);
    REQUIRE(loadedRes.ok);
    CHECK(loadedRes.value.canvasW == gridRes.value.canvasW);
    CHECK(loadedRes.value.canvasH == gridRes.value.canvasH);
    CHECK(loadedRes.value.tileCoreW == gridRes.value.tileCoreW);
    CHECK(loadedRes.value.tileCoreH == gridRes.value.tileCoreH);
    CHECK(loadedRes.value.margin == gridRes.value.margin);
    CHECK(loadedRes.value.numBands == gridRes.value.numBands);
    CHECK(loadedRes.value.blendKey == "deadbeef1234");
    REQUIRE(loadedRes.value.tiles.size() == gridRes.value.tiles.size());
    CHECK(loadedRes.value.tiles.front().work == gridRes.value.tiles.front().work);
    CHECK(loadedRes.value.tiles.back().core == gridRes.value.tiles.back().core);

    spherecam::removeDirectoryRecursive(tmpDir.string());
}

TEST_CASE("buildBlendTileGrid rejects invalid dimensions") {
    CHECK(!spherecam::buildBlendTileGrid(4096, 2048, 250, 256, 5).ok);  // non-multiple of 16
    CHECK(!spherecam::buildBlendTileGrid(0, 2048, 256, 256, 5).ok);
    CHECK(!spherecam::buildBlendTileGrid(4096, 2048, 256, 256, 0).ok);
}
