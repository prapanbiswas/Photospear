#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include "spherecam/camera_io.hpp"
#include "spherecam/eval.hpp"
#include "spherecam/finalize.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/pipeline.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/request.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace {

std::string synthDirOrEmpty() {
    const char* env = std::getenv("SPHERECAM_SYNTH_DIR");
    return (env != nullptr && *env != '\0') ? std::string(env) : std::string{};
}

spherecam::StitchRequest makeTestRequest(
    const std::filesystem::path& sessionDir,
    const std::filesystem::path& outDir,
    int32_t canvasW = 2048,
    int32_t quality = 92,
    int32_t budgetMb = 600,
    int32_t maxThreads = 2
) {
    spherecam::StitchRequest req;
    req.schemaVersion = 1;
    req.sessionDir = sessionDir.string();
    req.outputJpegPath = (outDir / "pano.jpg").string();
    req.viewerProxyPath = (outDir / "pano_view.jpg").string();
    req.thumbPath = (outDir / "pano_thumb.jpg").string();
    req.reportPath = (outDir / "stitch_report.json").string();
    req.canvasWidth = canvasW;
    req.canvasHeight = canvasW / 2;
    req.jpegQuality = quality;
    req.featureType = "SIFT";
    req.memoryBudgetMb = budgetMb;
    req.maxThreads = maxThreads;
    req.degradeLevel = 0;
    req.hdrFusion = false;
    req.software = "SphereCam 1.0.0";
    req.exif.make = "SphereCam";
    req.exif.model = "TestRig";
    req.exif.dateTimeOriginal = "2026:11:22 10:15:30";
    return req;
}

void copyDirectoryClean(const std::filesystem::path& src, const std::filesystem::path& dst) {
    spherecam::removeDirectoryRecursive(dst.string());
    REQUIRE(spherecam::ensureDirectory(dst.string()).ok);
    std::filesystem::copy(
        src,
        dst,
        std::filesystem::copy_options::recursive | std::filesystem::copy_options::overwrite_existing
    );
}

struct RecordingListener final : public spherecam::ProgressListener {
    std::vector<int32_t> overallHistory;
    std::vector<int32_t> stageHistory;
    std::vector<std::string> logs;

    void onProgress(int32_t stageId, int32_t overallTenths, int32_t, int32_t) override {
        stageHistory.push_back(stageId);
        overallHistory.push_back(overallTenths);
    }

    void onLog(spherecam::LogLevel, const std::string& message) override {
        logs.push_back(message);
    }
};

}  // namespace

TEST_CASE("Pipeline with hdrFusion=true validates missing session cleanly and writes report") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_pipeline_hdr";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    spherecam::StitchRequest req = makeTestRequest(dir / "sess", dir / "out");
    req.hdrFusion = true;

    RecordingListener listener;
    spherecam::CancelFlag cancel;
    const auto code = spherecam::runPipeline(req, listener, cancel);
    CHECK(code == spherecam::StitchErrorCode::IO_ERROR);

    const auto repRaw = spherecam::readFileString(req.reportPath);
    REQUIRE(repRaw.ok);
    const auto doc = nlohmann::json::parse(repRaw.value);
    CHECK(doc.at("status") == "FAILED");
    CHECK(doc.at("errorCode") == static_cast<int32_t>(spherecam::StitchErrorCode::IO_ERROR));

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("Pipeline returns CANCELLED cleanly when CancelFlag is already raised") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_pipeline_precancel";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    spherecam::StitchRequest req = makeTestRequest(dir / "sess", dir / "out");
    RecordingListener listener;
    spherecam::CancelFlag cancel;
    cancel.cancel();

    const auto code = spherecam::runPipeline(req, listener, cancel);
    CHECK(code == spherecam::StitchErrorCode::CANCELLED);

    const auto repRaw = spherecam::readFileString(req.reportPath);
    REQUIRE(repRaw.ok);
    const auto doc = nlohmann::json::parse(repRaw.value);
    CHECK(doc.at("status") == "CANCELLED");
    CHECK(doc.at("errorCode") == static_cast<int32_t>(spherecam::StitchErrorCode::CANCELLED));

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("Full synthetic pipeline end-to-end suite (run when SPHERECAM_SYNTH_DIR is set)") {
    const std::string synthRoot = synthDirOrEmpty();
    if (synthRoot.empty()) {
        MESSAGE("Skipping synthetic pipeline tests (SPHERECAM_SYNTH_DIR not set)");
        return;
    }

    const auto baseWork = std::filesystem::temp_directory_path() / "spherecam_test_pipeline_e2e";
    spherecam::removeDirectoryRecursive(baseWork.string());
    REQUIRE(spherecam::ensureDirectory(baseWork.string()).ok);

    // 1. Clean scenario: alignment < 0.3 deg, PSNR >= 25 dB, JPEG/EXIF/XMP/proxy/thumb valid.
    std::string uninterruptedPanoBytes;
    {
        const auto sessDir = baseWork / "clean_sess";
        const auto outDir = baseWork / "clean_out";
        copyDirectoryClean(std::filesystem::path(synthRoot) / "clean", sessDir);

        const auto req = makeTestRequest(sessDir, outDir, 2048, 92, 600, 2);
        RecordingListener listener;
        spherecam::CancelFlag cancel;
        REQUIRE(spherecam::runPipeline(req, listener, cancel) == spherecam::StitchErrorCode::OK);

        // Monotonic progress ending at 1000.
        REQUIRE(!listener.overallHistory.empty());
        CHECK(listener.overallHistory.back() == 1000);
        for (std::size_t i = 1; i < listener.overallHistory.size(); ++i) {
            CHECK(listener.overallHistory[i] >= listener.overallHistory[i - 1]);
        }

        // Verify frames/ and work/ are preserved (Kotlin handles keepRawFrames).
        CHECK(std::filesystem::exists(sessDir / "frames"));
        CHECK(std::filesystem::exists(sessDir / "work"));

        // Verify alignment accuracy < 0.3 deg against ground truth.
        const auto gtRes = spherecam::loadGroundTruth((sessDir / "ground_truth.json").string());
        REQUIRE(gtRes.ok);
        const auto camRes = spherecam::loadCameras((sessDir / "work" / "cameras.json").string());
        REQUIRE(camRes.ok);
        std::vector<cv::Matx33d> estR, trueR;
        for (std::size_t i = 0; i < camRes.value.cameras.size(); ++i) {
            estR.push_back(camRes.value.cameras[i].R);
            trueR.push_back(gtRes.value.frames[i].trueRCv);
        }
        const auto errRes = spherecam::alignmentErrorDeg(estR, trueR);
        REQUIRE(errRes.ok);
        MESSAGE("Clean pipeline alignment mean=" << errRes.value.meanDeg
                << " deg, rms=" << errRes.value.rmsDeg << " deg");
        CHECK(errRes.value.meanDeg < 0.3);

        // Verify PSNR >= 25 dB and OpenCV decode dimensions + EXIF + XMP.
        const auto panoVerify = spherecam::verifyOutputJpeg(req.outputJpegPath, 2048, 1024);
        REQUIRE(panoVerify.ok);
        const cv::Mat decoded = cv::imread(req.outputJpegPath, cv::IMREAD_COLOR);
        REQUIRE(!decoded.empty());
        CHECK(decoded.cols == 2048);
        CHECK(decoded.rows == 1024);

        const auto psnrRes = spherecam::compareToWorld(req.outputJpegPath, gtRes.value);
        REQUIRE(psnrRes.ok);
        MESSAGE("Clean pipeline compareToWorld PSNR=" << psnrRes.value.psnrDb << " dB");
        CHECK(psnrRes.value.psnrDb >= 25.0);

        const auto bytesRes = spherecam::readFileString(req.outputJpegPath);
        REQUIRE(bytesRes.ok);
        uninterruptedPanoBytes = bytesRes.value;

        // Preflight NO_SPACE with injected free-space function.
        const auto noSpaceOut = baseWork / "nospace_out";
        auto noSpaceReq = makeTestRequest(sessDir, noSpaceOut, 2048, 92, 600, 2);
        spherecam::PipelineOptions noSpaceOpts;
        noSpaceOpts.freeSpaceFn = [](const std::string&) {
            return spherecam::Result<uint64_t>::success(1024ULL);
        };
        RecordingListener nsListener;
        spherecam::CancelFlag nsCancel;
        CHECK(spherecam::runPipeline(noSpaceReq, nsListener, nsCancel, noSpaceOpts) ==
              spherecam::StitchErrorCode::NO_SPACE);
        const auto nsRep = nlohmann::json::parse(spherecam::readFileString(noSpaceReq.reportPath).value);
        CHECK(nsRep.at("errorCode") == static_cast<int32_t>(spherecam::StitchErrorCode::NO_SPACE));

        // Preflight BUDGET_INFEASIBLE early check.
        auto tightReq = makeTestRequest(sessDir, baseWork / "tight_out", 12288, 98, 128, 2);
        RecordingListener tightListener;
        spherecam::CancelFlag tightCancel;
        CHECK(spherecam::runPipeline(tightReq, tightListener, tightCancel) ==
              spherecam::StitchErrorCode::BUDGET_INFEASIBLE);
    }

    // 2. Remaining scenarios: noisy, exposure, featureless-zenith, missing-frames.
    for (const char* scenario : {"noisy", "exposure", "featureless-zenith", "missing-frames"}) {
        const auto sessDir = baseWork / (std::string(scenario) + "_sess");
        const auto outDir = baseWork / (std::string(scenario) + "_out");
        copyDirectoryClean(std::filesystem::path(synthRoot) / scenario, sessDir);

        const auto req = makeTestRequest(sessDir, outDir, 2048, 92, 600, 2);
        RecordingListener listener;
        spherecam::CancelFlag cancel;
        CHECK_MESSAGE(
            spherecam::runPipeline(req, listener, cancel) == spherecam::StitchErrorCode::OK,
            "Scenario failed: " << scenario
        );

        const auto repDoc = nlohmann::json::parse(spherecam::readFileString(req.reportPath).value);
        CHECK(repDoc.at("status") == "SUCCEEDED");
        if (std::string(scenario) == "missing-frames") {
            CHECK(repDoc.at("uncoveredFraction").get<double>() > 0.0);
            CHECK(!repDoc.at("warnings").empty());
        }
    }

    // 2b. Bright-sun HDR scenario (when generated via `synth.py --scenario bright-sun --hdr`).
    const auto brightSunSrc = std::filesystem::path(synthRoot) / "bright-sun";
    if (std::filesystem::exists(brightSunSrc / "session.json")) {
        const auto sessDir = baseWork / "bright_sun_sess";
        const auto outDir = baseWork / "bright_sun_out";
        copyDirectoryClean(brightSunSrc, sessDir);

        auto reqHdr = makeTestRequest(sessDir, outDir, 2048, 92, 600, 2);
        reqHdr.hdrFusion = true;
        RecordingListener hdrListener;
        spherecam::CancelFlag hdrCancel;
        REQUIRE(spherecam::runPipeline(reqHdr, hdrListener, hdrCancel) == spherecam::StitchErrorCode::OK);
        CHECK(std::filesystem::exists(sessDir / "work" / "fused" / "f000.jpg"));
        const auto repDoc = nlohmann::json::parse(spherecam::readFileString(reqHdr.reportPath).value);
        CHECK(repDoc.at("stageTimingsMs").contains("HDR_FUSE"));
    }

    // 3. Cancellation at FEATURES, BLEND, ENCODE (< 1 s) and determinism after resume.
    for (int32_t targetStage : {
             static_cast<int32_t>(spherecam::StageId::FEATURES),
             static_cast<int32_t>(spherecam::StageId::BLEND),
             static_cast<int32_t>(spherecam::StageId::ENCODE)}) {
        const auto sessDir = baseWork / ("cancel_stage_" + std::to_string(targetStage));
        const auto outDir = baseWork / ("cancel_out_" + std::to_string(targetStage));
        copyDirectoryClean(std::filesystem::path(synthRoot) / "clean", sessDir);

        const auto req = makeTestRequest(sessDir, outDir, 2048, 92, 600, 2);
        spherecam::CancelFlag cancel;
        std::chrono::steady_clock::time_point cancelAt;
        bool triggered = false;
        spherecam::CallbackProgressListener cancelListener(
            [&](int32_t stageId, int32_t, int32_t, int32_t) {
                if (!triggered && stageId == targetStage) {
                    triggered = true;
                    cancelAt = std::chrono::steady_clock::now();
                    cancel.cancel();
                }
            }
        );

        const auto cancelCode = spherecam::runPipeline(req, cancelListener, cancel);
        CHECK(cancelCode == spherecam::StitchErrorCode::CANCELLED);
        if (triggered) {
            const double stopSec =
                std::chrono::duration<double>(std::chrono::steady_clock::now() - cancelAt).count();
            CHECK(stopSec < 1.0);
        }

        // Re-run with a fresh CancelFlag -> completes cleanly via checkpoint resume.
        cancel.reset();
        RecordingListener resumeListener;
        REQUIRE(spherecam::runPipeline(req, resumeListener, cancel) == spherecam::StitchErrorCode::OK);
        REQUIRE(!resumeListener.overallHistory.empty());
        CHECK(resumeListener.overallHistory.back() == 1000);
        for (std::size_t i = 1; i < resumeListener.overallHistory.size(); ++i) {
            CHECK(resumeListener.overallHistory[i] >= resumeListener.overallHistory[i - 1]);
        }

        // Resuming from BLEND produces byte-for-byte identical pano.jpg as uninterrupted run.
        if (targetStage == static_cast<int32_t>(spherecam::StageId::BLEND)) {
            const auto resumedBytes = spherecam::readFileString(req.outputJpegPath);
            REQUIRE(resumedBytes.ok);
            CHECK(resumedBytes.value == uninterruptedPanoBytes);
        }
    }

    spherecam::removeDirectoryRecursive(baseWork.string());
}
