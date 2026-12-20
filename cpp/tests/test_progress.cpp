#include <doctest/doctest.h>

#include <chrono>
#include <numeric>
#include <vector>

#include "spherecam/progress.hpp"

TEST_CASE("defaultStageWeights sum to 1000 tenths in both non-HDR and HDR modes") {
    const auto nonHdr = spherecam::defaultStageWeights(false);
    const auto hdr = spherecam::defaultStageWeights(true);
    CHECK(std::accumulate(nonHdr.begin(), nonHdr.end(), 0) == 1000);
    CHECK(std::accumulate(hdr.begin(), hdr.end(), 0) == 1000);
    CHECK(nonHdr[static_cast<std::size_t>(spherecam::StageId::HDR_FUSE)] == 0);
    CHECK(hdr[static_cast<std::size_t>(spherecam::StageId::HDR_FUSE)] == 200);
    CHECK(nonHdr[static_cast<std::size_t>(spherecam::StageId::BLEND)] == 400);
    CHECK(hdr[static_cast<std::size_t>(spherecam::StageId::BLEND)] == 320);
}

TEST_CASE("ProgressReporter enforces monotonic progress, rate limit <= 10/s, and final 1000 delivery") {
    struct Event {
        int32_t stageId;
        int32_t stageTenths;
        int32_t overallTenths;
    };
    std::vector<Event> events;

    auto fakeNow = std::chrono::steady_clock::time_point{};
    spherecam::ProgressReporter reporter(
        spherecam::defaultStageWeights(false),
        [&](int32_t s, int32_t st, int32_t ov) { events.push_back({s, st, ov}); },
        [&]() { return fakeNow; }
    );

    reporter.beginStage(spherecam::StageId::BLEND);  // start = 10 + 0 + 200 + 100 + 50 + 100 = 460
    REQUIRE(events.size() == 1);
    CHECK(events.back().overallTenths == 460);

    // Burst 100 updates separated by 10 ms (= 1.0 second) -> at most ~10 emitted callbacks.
    for (int i = 1; i <= 100; ++i) {
        fakeNow += std::chrono::milliseconds(10);
        reporter.update(i, 100);
    }
    CHECK(events.size() <= 11);

    // Even if FINALIZE finishes only 1 ms after previous emission, final 1000 MUST be delivered.
    fakeNow += std::chrono::milliseconds(200);
    reporter.beginStage(spherecam::StageId::ENCODE);
    reporter.endStage();  // Not forced unless terminal, check below after finalize.

    fakeNow += std::chrono::milliseconds(150);
    reporter.beginStage(spherecam::StageId::FINALIZE);
    fakeNow += std::chrono::milliseconds(1);
    reporter.endStage();

    REQUIRE_FALSE(events.empty());
    CHECK(events.back().overallTenths == 1000);
    CHECK(events.back().stageId == static_cast<int32_t>(spherecam::StageId::FINALIZE));

    // Verify monotonicity across all emitted events.
    for (std::size_t i = 1; i < events.size(); ++i) {
        CHECK(events[i].overallTenths >= events[i - 1].overallTenths);
    }
}

TEST_CASE("ProgressReporter jumpCompletedStage advances cleanly on checkpoint resume") {
    std::vector<int32_t> overalls;
    auto fakeNow = std::chrono::steady_clock::time_point{};
    spherecam::ProgressReporter reporter(
        spherecam::defaultStageWeights(true),
        [&](int32_t, int32_t, int32_t ov) { overalls.push_back(ov); },
        [&]() { return fakeNow; }
    );

    // Suppose PREFLIGHT(8) + HDR_FUSE(200) + FEATURES(160) were already checkpointed.
    reporter.jumpCompletedStage(spherecam::StageId::FEATURES);
    REQUIRE_FALSE(overalls.empty());
    CHECK(overalls.back() == 8 + 200 + 160);

    fakeNow += std::chrono::milliseconds(150);
    reporter.beginStage(spherecam::StageId::MATCHING);
    fakeNow += std::chrono::milliseconds(150);
    reporter.update(1, 2);  // 50% of 80 = +40 => 368 + 40 = 408.
    CHECK(overalls.back() == 408);

    // Calling an earlier stage must never decrease overallTenths.
    fakeNow += std::chrono::milliseconds(150);
    reporter.beginStage(spherecam::StageId::PREFLIGHT);
    CHECK(overalls.back() >= 408);
}
