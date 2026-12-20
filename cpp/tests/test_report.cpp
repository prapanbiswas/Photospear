#include <doctest/doctest.h>

#include <filesystem>
#include <fstream>
#include <stdexcept>
#include <string>

#include <nlohmann/json.hpp>

#include "spherecam/memory_plan.hpp"
#include "spherecam/report.hpp"
#include "spherecam/util.hpp"

TEST_CASE("readPeakRssMb parses VmHWM from proc status file and handles missing files") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_report_rss";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const auto statusFile = dir / "status";
    {
        std::ofstream ofs(statusFile);
        ofs << "Name:\tspherecam_tests\n"
            << "VmPeak:\t  204800 kB\n"
            << "VmHWM:\t  131072 kB\n"
            << "VmRSS:\t   98304 kB\n";
    }
    CHECK(spherecam::readPeakRssMb(statusFile.string()) == doctest::Approx(128.0));
    CHECK(spherecam::readPeakRssMb((dir / "missing").string()) == doctest::Approx(0.0));
    CHECK(spherecam::readPeakRssMb() >= 0.0);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("formatStitchReportJson and ScopedReportWriter produce complete valid JSON even on unwind") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_report_write";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const auto planRes = spherecam::planMemory(8192, 28, 4000, 3000, 500, 0, false, 4);
    REQUIRE(planRes.ok);

    const std::string reportPath = (dir / "stitch_report.json").string();
    try {
        spherecam::StitchReport report;
        report.sessionId = "20261122T101530Z_rep";
        report.frameCount = 28;
        report.pairCount = 72;
        report.matchCount = 15400;
        report.inlierCount = 11200;
        report.usedFrameCount = 28;
        report.stageTimingsMs["PREFLIGHT"] = 12.5;
        report.stageTimingsMs["BLEND"] = 4321.0;
        report.totalElapsedMs = 4333.5;
        report.warnings.push_back("Low feature count on nadir frame 27");
        report.effectivePlan = planRes.value;

        spherecam::ScopedReportWriter guard(reportPath, report);
        report.status = "CANCELLED";
        report.errorCode = static_cast<int32_t>(spherecam::StitchErrorCode::CANCELLED);
        report.errorMessage = "User cancelled";
        throw std::runtime_error("simulated unwind");
    } catch (const std::runtime_error&) {
        // Expected unwind so ScopedReportWriter flushes atomically.
    }

    const auto raw = spherecam::readFileString(reportPath);
    REQUIRE(raw.ok);
    const auto doc = nlohmann::json::parse(raw.value);
    CHECK(doc.at("sessionId") == "20261122T101530Z_rep");
    CHECK(doc.at("status") == "CANCELLED");
    CHECK(doc.at("errorCode") == 1);
    CHECK(doc.at("errorMessage") == "User cancelled");
    CHECK(doc.at("frameCount") == 28);
    CHECK(doc.at("pairCount") == 72);
    CHECK(doc.at("matchCount") == 15400);
    CHECK(doc.at("inlierCount") == 11200);
    CHECK(doc.at("usedFrameCount") == 28);
    CHECK(doc.at("stageTimingsMs").at("BLEND") == doctest::Approx(4321.0));
    REQUIRE(doc.at("warnings").size() == 1);
    CHECK(doc.at("effectivePlan").at("effectiveCanvasW") == 8192);
    CHECK(doc.at("effectivePlan").at("estimatedPeakMb").at("BLEND") > 0);

    spherecam::removeDirectoryRecursive(dir.string());
}
