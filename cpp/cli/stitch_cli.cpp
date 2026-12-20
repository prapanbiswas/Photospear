#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <iomanip>
#include <iostream>
#include <sstream>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "spherecam/alignment.hpp"
#include "spherecam/api.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/compose.hpp"
#include "spherecam/exif.hpp"
#include "spherecam/features.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/gain.hpp"
#include "spherecam/hdr_fusion.hpp"
#include "spherecam/matching.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/pipeline.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/report.hpp"
#include "spherecam/request.hpp"
#include "spherecam/seams.hpp"
#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace {

// Default CLI export parameters matching CONTRACT `presets` HIGH profile.
constexpr int32_t kDefaultCanvasWidth = 6144;
constexpr int32_t kDefaultJpegQuality = 95;
constexpr int32_t kDefaultMemoryBudgetMb = 600;
constexpr int32_t kDefaultMaxThreads = 4;

struct CliArgs {
    std::string sessionDir;
    std::string stage;
    std::string featureName = "SIFT";
    std::string workDir;
    std::string outDir;
    int32_t canvasW = kDefaultCanvasWidth;
    int32_t quality = kDefaultJpegQuality;
    int32_t budgetMb = kDefaultMemoryBudgetMb;
    int32_t degradeLevel = 0;
    int32_t maxThreads = kDefaultMaxThreads;
    bool clean = false;
    bool hasHeading = false;
    double poseHeadingDeg = 0.0;
};

const char* hostAbiName() {
#if defined(__aarch64__) || defined(_M_ARM64)
    return "arm64-v8a";
#elif defined(__x86_64__) || defined(_M_X64)
    return "x86_64";
#else
    return "host";
#endif
}

const char* stageLabel(int32_t stageId) {
    switch (stageId) {
        case 0: return "PREFLIGHT";
        case 1: return "HDR_FUSE";
        case 2: return "FEATURES";
        case 3: return "MATCHING";
        case 4: return "ALIGNMENT";
        case 5: return "SEAMS";
        case 6: return "BLEND";
        case 7: return "ENCODE";
        case 8: return "FINALIZE";
        default: return "UNKNOWN";
    }
}

void printUsage() {
    std::cout << spherecam::nativeVersionString() << '\n'
              << "Usage:\n"
              << "  stitch_cli --version\n"
              << "  stitch_cli --selftest\n"
              << "  stitch_cli --session <dir> [--width 4096] [--quality 92] "
              << "[--feature SIFT|AKAZE] [--budget 600] [--degrade 0] [--threads 4] "
              << "[--out <dir>] [--heading <deg>] [--resume | --clean]\n"
              << "  stitch_cli --session <dir> --stage hdr_fuse|features|matching|alignment|seams|blend|preview "
              << "[--feature SIFT|AKAZE] [--work-dir <dir>] [--width <w>] [--budget <mb>] [--degrade <0..3>]\n";
}

spherecam::CheckpointInputs makeCheckpointInputs(
    const spherecam::SessionData& session,
    const std::vector<spherecam::FrameInfo>& frames,
    const std::string& featureType,
    const spherecam::MemoryPlan& plan,
    const std::string& workDir
) {
    spherecam::CheckpointInputs ci;
    ci.sessionId = session.sessionId;
    ci.featureType = featureType;
    ci.canvasWidth = plan.effectiveCanvasW;
    ci.jpegQuality = kDefaultJpegQuality;
    ci.seamFinder = spherecam::seamFinderToString(plan.seamFinder);
    ci.numBands = plan.numBands;
    ci.hdrFusion = session.capture.hdr;
    const auto gRes = spherecam::loadGains(spherecam::gainsFilePath(workDir));
    if (gRes.ok) {
        ci.gainsHash = spherecam::computeGainsHash(gRes.value);
    }
    for (const auto& f : frames) {
        spherecam::CheckpointFrameInput cfi;
        cfi.file = session.frames[static_cast<std::size_t>(f.id)].file;
        cfi.width = f.width;
        cfi.height = f.height;
        cfi.exposureFiles = session.frames[static_cast<std::size_t>(f.id)].exposureFiles;
        ci.frames.push_back(std::move(cfi));
    }
    return ci;
}

int runStageMode(const CliArgs& args) {
    const std::string workDir = args.workDir.empty()
        ? (std::filesystem::path(args.sessionDir) / "work").string()
        : args.workDir;

    if (args.stage == "preview") {
        const auto t0 = std::chrono::steady_clock::now();
        const std::string outPng = (std::filesystem::path(workDir) / "blend_preview.png").string();
        const auto st = spherecam::assembleBlendPreview(workDir, outPng);
        if (!st.ok) {
            std::cerr << "assembleBlendPreview failed: " << st.errorMessage << '\n';
            return 1;
        }
        const double sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        std::cout << std::fixed << std::setprecision(3)
                  << "Blend Preview: " << outPng << " (" << sec << " s, RSS="
                  << spherecam::readPeakRssMb() << " MiB)\n";
        return 0;
    }

    const auto kindRes = spherecam::parseFeatureKind(args.featureName);
    if (!kindRes.ok) {
        std::cerr << "Error: " << kindRes.errorMessage << '\n';
        return 1;
    }
    const auto sessionRes = spherecam::loadSession(args.sessionDir, true);
    if (!sessionRes.ok) {
        std::cerr << "loadSession failed: " << sessionRes.errorMessage << '\n';
        return 1;
    }
    const auto framesRes = spherecam::buildFrameInfos(sessionRes.value, args.sessionDir);
    if (!framesRes.ok) {
        std::cerr << "buildFrameInfos failed: " << framesRes.errorMessage << '\n';
        return 1;
    }

    int32_t maxW = sessionRes.value.camera.imageWidth;
    int32_t maxH = sessionRes.value.camera.imageHeight;
    for (const auto& f : framesRes.value) {
        maxW = std::max(maxW, f.width);
        maxH = std::max(maxH, f.height);
    }

    const auto planRes = spherecam::planMemory(
        args.canvasW, static_cast<int32_t>(framesRes.value.size()),
        maxW, maxH, args.budgetMb, args.degradeLevel, sessionRes.value.capture.hdr, args.maxThreads
    );
    if (!planRes.ok) {
        std::cerr << "planMemory failed: " << planRes.errorMessage << '\n';
        return 1;
    }

    auto ledgerRes = spherecam::CheckpointLedger::loadOrRecover(
        workDir,
        makeCheckpointInputs(
            sessionRes.value, framesRes.value,
            spherecam::featureKindToString(kindRes.value), planRes.value, workDir
        )
    );
    if (!ledgerRes.ok) {
        std::cerr << "CheckpointLedger failed: " << ledgerRes.errorMessage << '\n';
        return 1;
    }

    spherecam::ProgressReporter reporter(spherecam::defaultStageWeights(sessionRes.value.capture.hdr), nullptr);
    std::vector<spherecam::FrameInfo> workFrames = framesRes.value;
    if (sessionRes.value.capture.hdr || args.stage == "hdr_fuse") {
        const auto hRes = spherecam::runHdrFusion(
            framesRes.value, workDir, reporter, ledgerRes.value
        );
        if (!hRes.ok) {
            std::cerr << "runHdrFusion failed: " << hRes.errorMessage << '\n';
            return 1;
        }
        workFrames = hRes.value.frames;
    }

    const bool runBlend = (args.stage == "blend");
    const bool runSeams = (args.stage == "seams" || runBlend);
    const bool runAlignment = (args.stage == "alignment" || runSeams);
    const bool runMatching = (args.stage == "matching" || runAlignment);
    const bool runFeatures = (args.stage != "hdr_fuse");

    spherecam::FeatureSet featOut;
    if (runFeatures) {
        const auto featRes = spherecam::extractFeatures(
            workFrames, workDir, planRes.value, kindRes.value, reporter, ledgerRes.value
        );
        if (!featRes.ok) {
            std::cerr << "extractFeatures failed: " << featRes.errorMessage << '\n';
            return 1;
        }
        featOut = featRes.value;
    }

    spherecam::MatchingResult matchOut;
    if (runMatching) {
        const auto mRes = spherecam::matchNeighbors(
            sessionRes.value, featOut, workDir, planRes.value, reporter, ledgerRes.value
        );
        if (!mRes.ok) {
            std::cerr << "matchNeighbors failed: " << mRes.errorMessage << '\n';
            return 1;
        }
        matchOut = mRes.value;
    }

    spherecam::AlignmentResult alignOut;
    if (runAlignment) {
        const auto aRes = spherecam::alignCameras(
            sessionRes.value, featOut, matchOut, workDir, planRes.value, reporter, ledgerRes.value
        );
        if (!aRes.ok) {
            std::cerr << "alignCameras failed: " << aRes.errorMessage << '\n';
            return 1;
        }
        alignOut = aRes.value;
    }

    spherecam::SeamsResult seamsOut;
    if (runSeams) {
        const auto sRes = spherecam::findSeams(
            sessionRes.value, workFrames, alignOut.camerasFile, workDir, planRes.value, reporter, ledgerRes.value
        );
        if (!sRes.ok) {
            std::cerr << "findSeams failed: " << sRes.errorMessage << '\n';
            return 1;
        }
        seamsOut = sRes.value;
        if (!runBlend) {
            const std::string pPath = (std::filesystem::path(workDir) / "seams_preview.png").string();
            const auto st = spherecam::renderSeamsPreview(seamsOut, pPath);
            if (!st.ok) {
                std::cerr << "renderSeamsPreview failed: " << st.errorMessage << '\n';
                return 1;
            }
        }
    }

    if (runBlend) {
        const auto bRes = spherecam::composeTiles(
            sessionRes.value, workFrames, alignOut.camerasFile, seamsOut,
            workDir, planRes.value, reporter, ledgerRes.value
        );
        if (!bRes.ok) {
            std::cerr << "composeTiles failed: " << bRes.errorMessage << '\n';
            return 1;
        }
    }

    std::cout << "Stage '" << args.stage << "' completed cleanly (RSS="
              << spherecam::readPeakRssMb() << " MiB).\n";
    return 0;
}

class CliProgressPrinter final : public spherecam::ProgressListener {
public:
    void onProgress(int32_t stageId, int32_t overallTenths, int32_t current, int32_t total) override {
        const double pct = static_cast<double>(overallTenths) / 10.0;
        std::cout << std::fixed << std::setprecision(1)
                  << "[" << std::setw(5) << pct << "%] " << stageLabel(stageId);
        if (total > 0) {
            std::cout << " (" << current << "/" << total << ")";
        }
        std::cout << '\n';
    }

    void onLog(spherecam::LogLevel level, const std::string& message) override {
        if (level == spherecam::LogLevel::Warn || level == spherecam::LogLevel::Error) {
            std::cerr << "[native] " << message << '\n';
        }
    }
};

int runFullPipelineCli(const CliArgs& args) {
    std::error_code ec;
    const std::filesystem::path absSession = std::filesystem::weakly_canonical(args.sessionDir, ec);
    const std::string sessionPath = (!ec && !absSession.empty())
        ? absSession.string()
        : std::filesystem::absolute(args.sessionDir).string();

    const std::filesystem::path outBase = args.outDir.empty()
        ? (std::filesystem::path(sessionPath) / "out")
        : std::filesystem::absolute(args.outDir);

    const std::string panoPath = (outBase / "pano.jpg").string();
    const std::string proxyPath = (outBase / "pano_view.jpg").string();
    const std::string thumbPath = (outBase / "pano_thumb.jpg").string();
    const std::string reportPath = (std::filesystem::path(sessionPath) / "stitch_report.json").string();

    std::string makeStr = "SphereCam";
    std::string modelStr = "DesktopCLI";
    bool hdrFusion = false;
    const auto sessionPeek = spherecam::loadSession(sessionPath, false);
    if (sessionPeek.ok) {
        hdrFusion = sessionPeek.value.capture.hdr;
        if (sessionPeek.value.device.manufacturer.has_value() &&
            !sessionPeek.value.device.manufacturer->empty()) {
            makeStr = *sessionPeek.value.device.manufacturer;
        }
        if (sessionPeek.value.device.model.has_value() &&
            !sessionPeek.value.device.model->empty()) {
            modelStr = *sessionPeek.value.device.model;
        }
    }

    nlohmann::json reqJson = {
        {"schemaVersion", 1},
        {"sessionDir", sessionPath},
        {"outputJpegPath", panoPath},
        {"viewerProxyPath", proxyPath},
        {"thumbPath", thumbPath},
        {"reportPath", reportPath},
        {"canvasWidth", args.canvasW},
        {"jpegQuality", args.quality},
        {"featureType", args.featureName},
        {"memoryBudgetMb", args.budgetMb},
        {"maxThreads", args.maxThreads},
        {"degradeLevel", args.degradeLevel},
        {"hdrFusion", hdrFusion},
        {"software", "SphereCam " + std::string(spherecam::kEngineVersion)},
        {"exif", {
            {"make", makeStr},
            {"model", modelStr},
            {"dateTimeOriginal", spherecam::currentUtcExifDateTime()},
            {"gps", nullptr},
        }},
        {"poseHeadingDeg", args.hasHeading ? nlohmann::json(args.poseHeadingDeg) : nlohmann::json(nullptr)},
    };

    const auto parsedReq = spherecam::parseRequest(reqJson.dump());
    if (!parsedReq.ok) {
        std::cerr << "Invalid CLI stitch parameters: " << parsedReq.errorMessage << '\n';
        return 1;
    }

    spherecam::PipelineOptions opts;
    opts.cleanWorkDir = args.clean;
    opts.workDirOverride = args.workDir;

    CliProgressPrinter listener;
    spherecam::CancelFlag cancelFlag;
    const spherecam::StitchErrorCode code =
        spherecam::runPipeline(parsedReq.value, listener, cancelFlag, opts);

    std::cout << "\nSphereCam Pipeline Summary\n"
              << "----------------------------------------\n"
              << "Result      : " << (code == spherecam::StitchErrorCode::OK ? "OK" : "FAILED")
              << " (code=" << static_cast<int32_t>(code) << ")\n"
              << "Report      : " << reportPath << '\n';

    const auto repRaw = spherecam::readFileString(reportPath);
    if (repRaw.ok) {
        const auto doc = nlohmann::json::parse(repRaw.value, nullptr, false);
        if (!doc.is_discarded() && doc.is_object()) {
            std::cout << std::fixed << std::setprecision(1);
            if (doc.contains("stageTimingsMs") && doc.at("stageTimingsMs").is_object()) {
                for (const auto& [name, msVal] : doc.at("stageTimingsMs").items()) {
                    if (msVal.is_number()) {
                        std::cout << "  " << std::left << std::setw(10) << name << ": "
                                  << std::right << std::setw(8) << msVal.get<double>() << " ms\n";
                    }
                }
            }
            std::cout << "Total Time  : " << doc.value("totalElapsedMs", 0.0) << " ms\n"
                      << "Peak RSS    : " << doc.value("peakRssMb", 0.0) << " MiB\n"
                      << "Frames/Pairs: " << doc.value("frameCount", 0)
                      << " frames, " << doc.value("pairCount", 0) << " pairs, "
                      << doc.value("inlierCount", 0) << " inliers\n"
                      << "Uncovered   : " << std::setprecision(3)
                      << (100.0 * doc.value("uncoveredFraction", 0.0)) << "%\n";
            const std::string errMsg = doc.value("errorMessage", std::string{});
            if (!errMsg.empty()) {
                std::cerr << "Error       : " << errMsg << '\n';
            }
        }
    }

    if (code == spherecam::StitchErrorCode::OK) {
        std::cout << "Output JPEG : " << panoPath << '\n'
                  << "Viewer Proxy: " << proxyPath << '\n'
                  << "Thumbnail   : " << thumbPath << '\n';
    }
    return (code == spherecam::StitchErrorCode::OK) ? 0 : static_cast<int>(code);
}

}  // namespace

int main(int argc, char** argv) {
    if (argc == 2) {
        const std::string arg1 = argv[1];
        if (arg1 == "--selftest") {
            std::cout << spherecam::runSelfTestJson(hostAbiName()) << '\n';
            return 0;
        }
        if (arg1 == "--version") {
            std::cout << spherecam::nativeVersionString() << '\n';
            return 0;
        }
        if (arg1 == "--help" || arg1 == "-h") {
            printUsage();
            return 0;
        }
    }

    CliArgs args;
    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        auto needVal = [&](const char* flag) -> const char* {
            if (i + 1 >= argc) {
                std::cerr << "Missing value for " << flag << '\n';
                return nullptr;
            }
            return argv[++i];
        };

        if (arg == "--session") {
            const char* v = needVal("--session");
            if (!v) return 1;
            args.sessionDir = v;
        } else if (arg == "--stage") {
            const char* v = needVal("--stage");
            if (!v) return 1;
            args.stage = v;
        } else if (arg == "--feature") {
            const char* v = needVal("--feature");
            if (!v) return 1;
            args.featureName = v;
        } else if (arg == "--work-dir") {
            const char* v = needVal("--work-dir");
            if (!v) return 1;
            args.workDir = v;
        } else if (arg == "--out") {
            const char* v = needVal("--out");
            if (!v) return 1;
            args.outDir = v;
        } else if (arg == "--canvas" || arg == "--width") {
            const char* v = needVal(arg.c_str());
            if (!v) return 1;
            args.canvasW = std::atoi(v);
        } else if (arg == "--quality") {
            const char* v = needVal("--quality");
            if (!v) return 1;
            args.quality = std::atoi(v);
        } else if (arg == "--budget") {
            const char* v = needVal("--budget");
            if (!v) return 1;
            args.budgetMb = std::atoi(v);
        } else if (arg == "--degrade") {
            const char* v = needVal("--degrade");
            if (!v) return 1;
            args.degradeLevel = std::atoi(v);
        } else if (arg == "--threads") {
            const char* v = needVal("--threads");
            if (!v) return 1;
            args.maxThreads = std::atoi(v);
        } else if (arg == "--heading") {
            const char* v = needVal("--heading");
            if (!v) return 1;
            args.hasHeading = true;
            args.poseHeadingDeg = std::atof(v);
        } else if (arg == "--clean") {
            args.clean = true;
        } else if (arg == "--resume") {
            args.clean = false;
        } else {
            std::cerr << "Unknown argument: " << arg << '\n';
            printUsage();
            return 1;
        }
    }

    if (args.sessionDir.empty()) {
        printUsage();
        return (argc == 1) ? 0 : 1;
    }

    if (!args.stage.empty()) {
        const bool validStage =
            (args.stage == "hdr_fuse" || args.stage == "features" || args.stage == "matching" ||
             args.stage == "alignment" || args.stage == "seams" || args.stage == "blend" ||
             args.stage == "preview");
        if (!validStage) {
            std::cerr << "Invalid --stage: " << args.stage << '\n';
            printUsage();
            return 1;
        }
        return runStageMode(args);
    }

    return runFullPipelineCli(args);
}
