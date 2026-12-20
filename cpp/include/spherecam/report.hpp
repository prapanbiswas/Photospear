#pragma once

#include <cstdint>
#include <map>
#include <optional>
#include <string>
#include <vector>

#include "spherecam/memory_plan.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

struct StitchReport {
    std::string sessionId;
    std::string status = "FAILED";
    int32_t errorCode = static_cast<int32_t>(StitchErrorCode::INTERNAL_ERROR);
    std::string errorMessage;
    std::map<std::string, double> stageTimingsMs;
    double totalElapsedMs = 0.0;
    double peakRssMb = 0.0;
    int32_t frameCount = 0;
    int32_t pairCount = 0;
    int32_t matchCount = 0;
    int32_t inlierCount = 0;
    int32_t usedFrameCount = 0;
    std::vector<std::string> warnings;
    double uncoveredFraction = 0.0;
    int32_t degradeLevel = 0;
    std::string software;
    std::optional<MemoryPlan> effectivePlan;
};

// Reads current process peak RSS (VmHWM in /proc/self/status) converted to MiB.
// Returns 0.0 cleanly on platforms/environments where /proc/self/status is unavailable.
double readPeakRssMb(const std::string& procStatusPath = "/proc/self/status");

// Serializes StitchReport to JSON matching CONTRACT `runtime_files` stitch_report.json.
std::string formatStitchReportJson(const StitchReport& report);

// Atomically writes stitch_report.json using writeFileAtomic.
Status writeStitchReport(const std::string& reportPath, const StitchReport& report);

// Crash-safe RAII writer ensuring stitch_report.json is flushed even on early return or throw.
class ScopedReportWriter {
public:
    ScopedReportWriter(std::string reportPath, StitchReport& report) noexcept;
    ~ScopedReportWriter() noexcept;

    ScopedReportWriter(const ScopedReportWriter&) = delete;
    ScopedReportWriter& operator=(const ScopedReportWriter&) = delete;

    void dismiss() noexcept { dismissed_ = true; }

private:
    std::string reportPath_;
    StitchReport* report_;
    bool dismissed_ = false;
};

}  // namespace spherecam
