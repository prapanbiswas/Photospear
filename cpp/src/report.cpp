#include "spherecam/report.hpp"

#include <nlohmann/json.hpp>

#include <algorithm>
#include <cctype>
#include <sstream>
#include <string>

namespace spherecam {

namespace {

// Number of kibibytes in one mebibyte (VmHWM in /proc/self/status is reported in kB).
constexpr double kKiBPerMiB = 1024.0;

double parseVmHwmKb(const std::string& procContent) {
    std::istringstream stream(procContent);
    std::string line;
    while (std::getline(stream, line)) {
        if (line.rfind("VmHWM:", 0) != 0) {
            continue;
        }
        const std::string rest = line.substr(6);
        std::size_t idx = 0;
        while (idx < rest.size() && std::isspace(static_cast<unsigned char>(rest[idx]))) {
            ++idx;
        }
        std::size_t endIdx = idx;
        while (endIdx < rest.size() && std::isdigit(static_cast<unsigned char>(rest[endIdx]))) {
            ++endIdx;
        }
        if (endIdx > idx) {
            try {
                return std::stod(rest.substr(idx, endIdx - idx));
            } catch (...) {
                return 0.0;
            }
        }
    }
    return 0.0;
}

nlohmann::json serializePlan(const MemoryPlan& plan) {
    return {
        {"requestedCanvasW", plan.requestedCanvasW},
        {"effectiveCanvasW", plan.effectiveCanvasW},
        {"effectiveCanvasH", plan.effectiveCanvasH},
        {"tileCoreW", plan.tileCoreW},
        {"tileCoreH", plan.tileCoreH},
        {"tileRows", plan.tileRows},
        {"tileCols", plan.tileCols},
        {"margin", plan.margin},
        {"numBands", plan.numBands},
        {"seamFinder", seamFinderToString(plan.seamFinder)},
        {"threads", plan.threads},
        {"featureMp", plan.featureMp},
        {"seamCanvasW", plan.seamCanvasW},
        {"overallPeakMb", plan.overallPeakMb},
        {"estimatedPeakMb", {
            {"PREFLIGHT", plan.estimatedPeakMb.preflight},
            {"HDR_FUSE", plan.estimatedPeakMb.hdrFuse},
            {"FEATURES", plan.estimatedPeakMb.features},
            {"MATCHING", plan.estimatedPeakMb.matching},
            {"ALIGNMENT", plan.estimatedPeakMb.alignment},
            {"SEAMS", plan.estimatedPeakMb.seams},
            {"BLEND", plan.estimatedPeakMb.blend},
            {"ENCODE", plan.estimatedPeakMb.encode},
            {"FINALIZE", plan.estimatedPeakMb.finalize},
        }},
    };
}

}  // namespace

double readPeakRssMb(const std::string& procStatusPath) {
    const Result<std::string> content = readFileString(procStatusPath);
    if (!content.ok) {
        return 0.0;
    }
    const double kb = parseVmHwmKb(content.value);
    return kb > 0.0 ? (kb / kKiBPerMiB) : 0.0;
}

std::string formatStitchReportJson(const StitchReport& report) {
    nlohmann::json timingsObj = nlohmann::json::object();
    for (const auto& [stageName, elapsedMs] : report.stageTimingsMs) {
        timingsObj[stageName] = elapsedMs;
    }

    nlohmann::json root = {
        {"sessionId", report.sessionId},
        {"status", report.status},
        {"errorCode", report.errorCode},
        {"errorMessage", report.errorMessage},
        {"stageTimingsMs", timingsObj},
        {"totalElapsedMs", report.totalElapsedMs},
        {"peakRssMb", report.peakRssMb},
        {"frameCount", report.frameCount},
        {"pairCount", report.pairCount},
        {"matchCount", report.matchCount},
        {"inlierCount", report.inlierCount},
        {"usedFrameCount", report.usedFrameCount},
        {"warnings", report.warnings},
        {"uncoveredFraction", report.uncoveredFraction},
        {"degradeLevel", report.degradeLevel},
        {"software", report.software},
        {"effectivePlan", report.effectivePlan.has_value() ? serializePlan(*report.effectivePlan) : nlohmann::json(nullptr)},
    };
    return root.dump(2);
}

Status writeStitchReport(const std::string& reportPath, const StitchReport& report) {
    if (reportPath.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "reportPath is empty");
    }
    return writeFileAtomic(reportPath, formatStitchReportJson(report));
}

ScopedReportWriter::ScopedReportWriter(std::string reportPath, StitchReport& report) noexcept
    : reportPath_(std::move(reportPath)), report_(&report) {}

ScopedReportWriter::~ScopedReportWriter() noexcept {
    if (dismissed_ || report_ == nullptr || reportPath_.empty()) {
        return;
    }
    try {
        report_->peakRssMb = std::max(report_->peakRssMb, readPeakRssMb());
        writeStitchReport(reportPath_, *report_);
    } catch (...) {
        // Destructor must never throw across stack unwinding.
    }
}

}  // namespace spherecam
