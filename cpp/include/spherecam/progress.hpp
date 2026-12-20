#pragma once

#include <array>
#include <chrono>
#include <cstdint>
#include <functional>

namespace spherecam {

inline constexpr std::size_t kStageCount = 9;

enum class StageId : int32_t {
    PREFLIGHT = 0,
    HDR_FUSE = 1,
    FEATURES = 2,
    MATCHING = 3,
    ALIGNMENT = 4,
    SEAMS = 5,
    BLEND = 6,
    ENCODE = 7,
    FINALIZE = 8,
};

// Returns CONTRACT `jni_api` integer weights (summing to 1000 tenths) for non-HDR or HDR mode.
std::array<int32_t, kStageCount> defaultStageWeights(bool hdrFusion) noexcept;

// Reports monotonic overall tenths (0..1000) rate-limited to <= 10 updates/s (>= 100 ms),
// while guaranteeing delivery of the final 1000 tenths on completion of FINALIZE.
class ProgressReporter {
public:
    using ClockFn = std::function<std::chrono::steady_clock::time_point()>;
    using Listener = std::function<void(int32_t stageId, int32_t stageTenths, int32_t overallTenths)>;

    ProgressReporter(
        std::array<int32_t, kStageCount> stageWeights,
        Listener listener,
        ClockFn clockFn = nullptr
    );

    void beginStage(StageId stage);
    void update(int64_t current, int64_t total);
    void endStage();

    // Advances cumulative progress past an already-checkpointed stage during resume.
    void jumpCompletedStage(StageId stage);

    int32_t lastEmittedOverallTenths() const noexcept { return lastEmittedOverall_; }
    int32_t currentStageId() const noexcept { return static_cast<int32_t>(currentStage_); }

private:
    void emit(int32_t stageId, int32_t stageTenths, int32_t overallTenths, bool force);
    int32_t stageStartTenths(std::size_t stageIndex) const noexcept;

    std::array<int32_t, kStageCount> weights_;
    Listener listener_;
    ClockFn clockFn_;

    StageId currentStage_ = StageId::PREFLIGHT;
    bool inStage_ = false;
    int32_t highWaterOverall_ = 0;
    int32_t lastEmittedOverall_ = -1;
    bool hasLastEmitTime_ = false;
    std::chrono::steady_clock::time_point lastEmitTime_{};
};

}  // namespace spherecam
