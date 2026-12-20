#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>

#include "spherecam/api.hpp"
#include "spherecam/compose.hpp"
#include "spherecam/jpeg_writer.hpp"
#include "spherecam/log.hpp"
#include "spherecam/request.hpp"

namespace spherecam {

// Thread-safe cancellation token passed to runPipeline and synchronized with cancel.hpp.
class CancelFlag {
public:
    void cancel() noexcept;
    void reset() noexcept;
    bool isCancelled() const noexcept;

private:
    std::atomic<bool> cancelled_{false};
};

// Native progress + log observer interface matching CONTRACT `jni_api`.
class ProgressListener {
public:
    virtual ~ProgressListener() = default;

    // overallTenths is 0..1000; current/total represent stage item progress (0/0 when N/A).
    virtual void onProgress(
        int32_t stageId,
        int32_t overallTenths,
        int32_t current,
        int32_t total
    ) {
        (void)stageId;
        (void)overallTenths;
        (void)current;
        (void)total;
    }

    virtual void onLog(LogLevel level, const std::string& message) {
        (void)level;
        (void)message;
    }
};

class NoOpProgressListener final : public ProgressListener {};

class CallbackProgressListener final : public ProgressListener {
public:
    using ProgressFn = std::function<void(int32_t stageId, int32_t overallTenths, int32_t current, int32_t total)>;
    using LogFn = std::function<void(LogLevel level, const std::string& message)>;

    explicit CallbackProgressListener(ProgressFn progressFn, LogFn logFn = nullptr)
        : progressFn_(std::move(progressFn)), logFn_(std::move(logFn)) {}

    void onProgress(
        int32_t stageId,
        int32_t overallTenths,
        int32_t current,
        int32_t total
    ) override {
        if (progressFn_) {
            progressFn_(stageId, overallTenths, current, total);
        }
    }

    void onLog(LogLevel level, const std::string& message) override {
        if (logFn_) {
            logFn_(level, message);
        }
    }

private:
    ProgressFn progressFn_;
    LogFn logFn_;
};

struct PipelineOptions {
    FreeSpaceFn freeSpaceFn;
    bool cleanWorkDir = false;
    std::string workDirOverride;
    ComposeOptions composeOptions;
};

// Executes the complete 9-stage native stitching pipeline (PREFLIGHT -> FEATURES -> MATCHING ->
// ALIGNMENT -> SEAMS -> BLEND -> ENCODE -> FINALIZE) with checkpoints, rate-limited progress,
// cancellation, single exception->error boundary, and guaranteed stitch_report.json emission.
StitchErrorCode runPipeline(
    const StitchRequest& request,
    ProgressListener& listener,
    CancelFlag& cancel,
    const PipelineOptions& options = {}
);

}  // namespace spherecam
