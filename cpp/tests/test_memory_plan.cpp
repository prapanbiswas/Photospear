#include <doctest/doctest.h>

#include <array>
#include <cstdint>

#include "spherecam/memory_plan.hpp"

TEST_CASE("computeTileMarginPx matches CONTRACT presets rounding up 3 * 2^bands to 16") {
    CHECK(spherecam::computeTileMarginPx(5) == 96);
    CHECK(spherecam::computeTileMarginPx(4) == 48);
    CHECK(spherecam::computeTileMarginPx(3) == 32);
}

TEST_CASE("buildTileGrid partitions canvas exactly with multiple-of-16 cores") {
    const auto grid = spherecam::buildTileGrid(8192, 4096, 1536, 1536);
    // 6 columns (5*1536 + 512 = 8192) x 3 rows (2*1536 + 1024 = 4096) = 18 tiles.
    REQUIRE(grid.size() == 18);

    int64_t areaSum = 0;
    for (const auto& t : grid) {
        CHECK(t.width > 0);
        CHECK(t.height > 0);
        CHECK((t.width % 16) == 0);
        CHECK((t.height % 16) == 0);
        areaSum += static_cast<int64_t>(t.width) * static_cast<int64_t>(t.height);
    }
    CHECK(areaSum == 8192LL * 4096LL);
}

TEST_CASE("planMemory is monotonic with respect to budgetMb and respects level 3 cap") {
    const auto p300 = spherecam::planMemory(8192, 28, 4000, 3000, 300, 0, false, 4);
    const auto p500 = spherecam::planMemory(8192, 28, 4000, 3000, 500, 0, false, 4);
    const auto p900 = spherecam::planMemory(8192, 28, 4000, 3000, 900, 0, false, 4);

    REQUIRE(p300.ok);
    REQUIRE(p500.ok);
    REQUIRE(p900.ok);

    CHECK(p300.value.tileCoreW <= p500.value.tileCoreW);
    CHECK(p500.value.tileCoreW <= p900.value.tileCoreW);
    CHECK(p300.value.overallPeakMb <= 300);
    CHECK(p500.value.overallPeakMb <= 500);
    CHECK(p900.value.overallPeakMb <= 900);

    // Level 3 caps STUDIO (12288) to <= 6144 and uses 1 thread + Voronoi + 3 bands.
    const auto lvl3 = spherecam::planMemory(12288, 28, 4000, 3000, 900, 3, false, 8);
    REQUIRE(lvl3.ok);
    CHECK(lvl3.value.effectiveCanvasW == 6144);
    CHECK(lvl3.value.effectiveCanvasH == 3072);
    CHECK(lvl3.value.threads == 1);
    CHECK(lvl3.value.numBands == 3);
    CHECK(lvl3.value.margin == 32);
    CHECK(lvl3.value.seamFinder == spherecam::SeamFinderKind::VORONOI);
}

TEST_CASE("planMemory checks all profile x level x preset combinations") {
    constexpr std::array<int32_t, 3> kBudgets = {300, 500, 900};
    constexpr std::array<int32_t, 4> kPresets = {4096, 6144, 8192, 12288};

    for (const int32_t budget : kBudgets) {
        for (int32_t level = 0; level <= 3; ++level) {
            for (const int32_t presetW : kPresets) {
                const auto res = spherecam::planMemory(
                    presetW, 28, 4000, 3000, budget, level, false, 4
                );
                if (res.ok) {
                    CHECK(res.value.overallPeakMb <= budget);
                    CHECK((res.value.tileCoreW % 16) == 0);
                    CHECK((res.value.tileCoreH % 16) == 0);
                    const auto grid = spherecam::buildTileGrid(
                        res.value.effectiveCanvasW,
                        res.value.effectiveCanvasH,
                        res.value.tileCoreW,
                        res.value.tileCoreH
                    );
                    CHECK(static_cast<int32_t>(grid.size()) ==
                          res.value.tileRows * res.value.tileCols);
                } else {
                    CHECK(res.errorCode == spherecam::StitchErrorCode::BUDGET_INFEASIBLE);
                }
            }
        }
    }

    // STUDIO at 300 MB level 0 is heavily tiled (1536x1536, 8x4 = 32 tiles, 215 MB peak <= 300).
    const auto studio300 = spherecam::planMemory(12288, 28, 4000, 3000, 300, 0, false, 4);
    REQUIRE(studio300.ok);
    CHECK(studio300.value.tileCoreW <= 1536);
    CHECK(studio300.value.tileRows * studio300.value.tileCols >= 32);
    CHECK(studio300.value.overallPeakMb <= 300);

    // Impossible budget (50 MB) must return BUDGET_INFEASIBLE cleanly.
    const auto tiny = spherecam::planMemory(8192, 28, 4000, 3000, 50, 0, false, 4);
    CHECK_FALSE(tiny.ok);
    CHECK(tiny.errorCode == spherecam::StitchErrorCode::BUDGET_INFEASIBLE);
}

TEST_CASE("planMemory models bounded tiled HDR_FUSE budget cleanly on all profiles") {
    const auto nonHdr = spherecam::planMemory(8192, 28, 4000, 3000, 300, 0, false, 4);
    REQUIRE(nonHdr.ok);
    CHECK(nonHdr.value.estimatedPeakMb.hdrFuse == 0);

    for (const int32_t budget : {300, 500, 900}) {
        const auto hdrPlan = spherecam::planMemory(12288, 28, 4000, 3000, budget, 0, true, 4);
        REQUIRE(hdrPlan.ok);
        CHECK(hdrPlan.value.estimatedPeakMb.hdrFuse > 0);
        // Bounded by tile (1024 + 2*192)^2 Mertens buffers (~125 MB for 4000px wide), fits 300 MB.
        CHECK(hdrPlan.value.estimatedPeakMb.hdrFuse <= 160);
        CHECK(hdrPlan.value.estimatedPeakMb.hdrFuse <= budget);
        CHECK(hdrPlan.value.overallPeakMb <= budget);
    }
}
