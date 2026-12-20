#include "spherecam/progress.hpp"

#include <algorithm>

namespace spherecam {

namespace {

// Total progress range in tenths of a percent (0.0%..100.0% = 0..1000).
constexpr int32_t kMaxTenths = 1000;
// Minimum interval between consecutive throttled callbacks to stay <= 10 calls/second.
constexpr auto kMinEmitInterval = std::chrono::milliseconds(100);

// Non-HDR stage weights in tenths (sum = 1000): CONTRACT `jni_api` / ProgressMap.kt.
constexpr std::array<int32_t, kStageCount> kNonHdrWeights = {
    10, 0, 200, 100, 50, 100, 400, 120, 20,
};

// HDR stage weights in tenths (HDR_FUSE = 200, remaining stages * 0.8; sum = 1000).
constexpr std::array<int32_t, kStageCount> kHdrWeights = {
    8, 200, 160, 80, 40, 80, 320, 96, 16,
};

}  // namespace

std::array<int32_t, kStageCount> defaultStageWeights(bool hdrFusion) noexcept {
    return hdrFusion ? kHdrWeights : kNonHdrWeights;
}

ProgressReporter::ProgressReporter(
    std::array<int32_t, kStageCount> stageWeights,
    Listener listener,
    ClockFn clockFn
)
    : weights_(stageWeights),
      listener_(std::move(listener)),
      clockFn_(std::move(clockFn)) {
    if (!clockFn_) {
        clockFn_ = []() { return std::chrono::steady_clock::now(); };
    }
    for (int32_t& w : weights_) {
        if (w < 0) {
            w = 0;
        }
    }
}

int32_t ProgressReporter::stageStartTenths(std::size_t stageIndex) const noexcept {
    int32_t sum = 0;
    for (std::size_t i = 0; i < stageIndex && i < kStageCount; ++i) {
        sum += weights_[i];
    }
    return std::clamp(sum, 0, kMaxTenths);
}

void ProgressReporter::beginStage(StageId stage) {
    currentStage_ = stage;
    inStage_ = true;
    const auto idx = static_cast<std::size_t>(stage);
    const int32_t startOverall = stageStartTenths(idx);
    emit(static_cast<int32_t>(stage), 0, startOverall, false);
}

void ProgressReporter::update(int64_t current, int64_t total) {
    if (!inStage_) {
        return;
    }
    int32_t stageTenths = 0;
    if (total > 0) {
        const int64_t clampedCurrent = std::clamp<int64_t>(current, 0, total);
        stageTenths = static_cast<int32_t>((clampedCurrent * kMaxTenths) / total);
    } else {
        stageTenths = kMaxTenths;
    }

    const auto idx = static_cast<std::size_t>(currentStage_);
    const int32_t start = stageStartTenths(idx);
    const int32_t weight = (idx < kStageCount) ? weights_[idx] : 0;
    const int32_t contrib = (weight * stageTenths) / kMaxTenths;
    const int32_t overall = std::clamp(start + contrib, 0, kMaxTenths);

    emit(static_cast<int32_t>(currentStage_), stageTenths, overall, false);
}

void ProgressReporter::endStage() {
    if (!inStage_) {
        return;
    }
    const auto idx = static_cast<std::size_t>(currentStage_);
    const int32_t weight = (idx < kStageCount) ? weights_[idx] : 0;
    const int32_t endOverall = std::clamp(stageStartTenths(idx) + weight, 0, kMaxTenths);
    const bool isTerminal = (currentStage_ == StageId::FINALIZE) || (endOverall >= kMaxTenths);

    inStage_ = false;
    emit(static_cast<int32_t>(currentStage_), kMaxTenths, endOverall, isTerminal);
}

void ProgressReporter::jumpCompletedStage(StageId stage) {
    currentStage_ = stage;
    inStage_ = false;
    const auto idx = static_cast<std::size_t>(stage);
    const int32_t weight = (idx < kStageCount) ? weights_[idx] : 0;
    const int32_t endOverall = std::clamp(stageStartTenths(idx) + weight, 0, kMaxTenths);
    const bool isTerminal = (stage == StageId::FINALIZE) || (endOverall >= kMaxTenths);
    emit(static_cast<int32_t>(stage), kMaxTenths, endOverall, isTerminal);
}

void ProgressReporter::emit(
    int32_t stageId,
    int32_t stageTenths,
    int32_t overallTenths,
    bool force
) {
    highWaterOverall_ = std::max(highWaterOverall_, std::clamp(overallTenths, 0, kMaxTenths));
    if (!listener_) {
        return;
    }

    const auto now = clockFn_();
    if (!force && hasLastEmitTime_) {
        if ((now - lastEmitTime_) < kMinEmitInterval) {
            return;
        }
        if (highWaterOverall_ == lastEmittedOverall_) {
            return;
        }
    }
    if (force && lastEmittedOverall_ == highWaterOverall_ && highWaterOverall_ == kMaxTenths) {
        return;
    }

    hasLastEmitTime_ = true;
    lastEmitTime_ = now;
    lastEmittedOverall_ = highWaterOverall_;
    listener_(stageId, std::clamp(stageTenths, 0, kMaxTenths), highWaterOverall_);
}

}  // namespace spherecam
