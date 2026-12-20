#include "spherecam/pipeline.hpp"

#include <opencv2/core.hpp>
#include <opencv2/core/ocl.hpp>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <exception>
#include <filesystem>
#include <memory>
#include <new>
#include <string>
#include <vector>

#include "spherecam/alignment.hpp"
#include "spherecam/cancel.hpp"
#include "spherecam/checkpoint.hpp"
#include "spherecam/compose.hpp"
#include "spherecam/exif.hpp"
#include "spherecam/features.hpp"
#include "spherecam/finalize.hpp"
#include "spherecam/frames.hpp"
#include "spherecam/hdr_fusion.hpp"
#include "spherecam/matching.hpp"
#include "spherecam/memory_plan.hpp"
#include "spherecam/progress.hpp"
#include "spherecam/proxy.hpp"
#include "spherecam/report.hpp"
#include "spherecam/seams.hpp"
#include "spherecam/session.hpp"
#include "spherecam/tiles.hpp"
#include "spherecam/util.hpp"
#include "spherecam/xmp.hpp"

namespace spherecam {
namespace {

// Request bounds matching request.hpp validation.
constexpr int32_t kExpectedSchemaVersion = 1;
constexpr int32_t kMinCanvasWidth = 2048;
constexpr int32_t kMaxCanvasWidth = 12288;
constexpr int32_t kMinJpegQuality = 50;
constexpr int32_t kMaxJpegQuality = 100;
constexpr int32_t kMinMemoryBudgetMb = 128;
constexpr int32_t kMaxMemoryBudgetMb = 2048;
constexpr int32_t kMinDegradeLevel = 0;
constexpr int32_t kMaxDegradeLevel = 3;
constexpr int32_t kMinThreads = 1;
constexpr int32_t kMaxThreads = 64;

// Conversion from nanoseconds to milliseconds.
constexpr double kNsToMs = 1'000'000.0;

// RAII guard syncing global cancel state for nested stages and cleaning up on exit.
class ScopedGlobalCancelSync {
public:
    ScopedGlobalCancelSync() noexcept { resetCancel(); }
    ~ScopedGlobalCancelSync() noexcept { resetCancel(); }
    ScopedGlobalCancelSync(const ScopedGlobalCancelSync&) = delete;
    ScopedGlobalCancelSync& operator=(const ScopedGlobalCancelSync&) = delete;
};

// RAII guard updating report.totalElapsedMs before ScopedReportWriter flushes on stack unwind.
class ScopedTotalElapsedUpdater {
public:
    explicit ScopedTotalElapsedUpdater(StitchReport& report) noexcept
        : start_(std::chrono::steady_clock::now()), report_(&report) {}
    ~ScopedTotalElapsedUpdater() noexcept { flush(); }

    void flush() noexcept {
        if (report_ != nullptr) {
            const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                std::chrono::steady_clock::now() - start_
            ).count();
            report_->totalElapsedMs = static_cast<double>(ns) / kNsToMs;
        }
    }

private:
    std::chrono::steady_clock::time_point start_;
    StitchReport* report_;
};

Status validateRequestStruct(const StitchRequest& req) {
    if (req.schemaVersion != kExpectedSchemaVersion) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Unsupported schemaVersion: " + std::to_string(req.schemaVersion)
        );
    }
    if (req.sessionDir.empty() || req.outputJpegPath.empty() ||
        req.viewerProxyPath.empty() || req.thumbPath.empty() || req.reportPath.empty()) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "All request file and directory paths must be non-empty"
        );
    }
    if (req.canvasWidth < kMinCanvasWidth || req.canvasWidth > kMaxCanvasWidth ||
        (req.canvasWidth % 2) != 0) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "canvasWidth must be an even integer in [2048, 12288]"
        );
    }
    if (req.canvasHeight != 0 && req.canvasHeight != req.canvasWidth / 2) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "canvasHeight must equal canvasWidth / 2"
        );
    }
    if (req.jpegQuality < kMinJpegQuality || req.jpegQuality > kMaxJpegQuality) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "jpegQuality out of range [50, 100]"
        );
    }
    if (req.memoryBudgetMb < kMinMemoryBudgetMb || req.memoryBudgetMb > kMaxMemoryBudgetMb) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "memoryBudgetMb out of range [128, 2048]"
        );
    }
    if (req.maxThreads < kMinThreads || req.maxThreads > kMaxThreads) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "maxThreads out of range [1, 64]"
        );
    }
    if (req.degradeLevel < kMinDegradeLevel || req.degradeLevel > kMaxDegradeLevel) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "degradeLevel out of range [0, 3]"
        );
    }
    if (req.software.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "software must be non-empty");
    }
    return Status::success();
}

CheckpointInputs buildCheckpointInputs(
    const SessionData& session,
    const std::vector<FrameInfo>& frames,
    const std::string& featureType,
    const MemoryPlan& plan,
    int32_t jpegQuality,
    bool hdrFusion
) {
    CheckpointInputs ci;
    ci.sessionId = session.sessionId;
    ci.featureType = featureType;
    ci.canvasWidth = plan.effectiveCanvasW;
    ci.jpegQuality = jpegQuality;
    ci.seamFinder = seamFinderToString(plan.seamFinder);
    ci.numBands = plan.numBands;
    ci.hdrFusion = hdrFusion;
    for (const auto& f : frames) {
        CheckpointFrameInput cfi;
        cfi.file = session.frames[static_cast<std::size_t>(f.id)].file;
        cfi.width = f.width;
        cfi.height = f.height;
        cfi.exposureFiles = session.frames[static_cast<std::size_t>(f.id)].exposureFiles;
        ci.frames.push_back(std::move(cfi));
    }
    return ci;
}

void appendUniqueWarning(std::vector<std::string>& warnings, const std::string& w) {
    if (std::find(warnings.begin(), warnings.end(), w) == warnings.end()) {
        warnings.push_back(w);
    }
}

void checkCombinedCancel(const CancelFlag& cancel) {
    if (cancel.isCancelled()) {
        requestCancel();
    }
    checkCancelled();
}

StitchErrorCode failWithReport(
    StitchReport& report,
    StitchErrorCode code,
    const std::string& msg
) {
    report.status = (code == StitchErrorCode::CANCELLED) ? "CANCELLED" : "FAILED";
    report.errorCode = static_cast<int32_t>(code);
    report.errorMessage = msg;
    const LogLevel lvl = (code == StitchErrorCode::CANCELLED) ? LogLevel::Warn : LogLevel::Error;
    logMessage(lvl, msg);
    return code;
}

}  // namespace

void CancelFlag::cancel() noexcept {
    cancelled_.store(true, std::memory_order_release);
    requestCancel();
}

void CancelFlag::reset() noexcept {
    cancelled_.store(false, std::memory_order_release);
    resetCancel();
}

bool CancelFlag::isCancelled() const noexcept {
    return cancelled_.load(std::memory_order_acquire);
}

StitchErrorCode runPipeline(
    const StitchRequest& request,
    ProgressListener& listener,
    CancelFlag& cancel,
    const PipelineOptions& options
) {
    StitchReport report;
    report.status = "FAILED";
    report.errorCode = static_cast<int32_t>(StitchErrorCode::INTERNAL_ERROR);
    report.degradeLevel = request.degradeLevel;
    report.software = request.software;

    // Order matters: ScopedTotalElapsedUpdater runs destructor after ScopedReportWriter? No —
    // C++ destroys locals in reverse declaration order! Declare ScopedReportWriter FIRST so it is
    // destroyed LAST, after ScopedTotalElapsedUpdater has already flushed totalElapsedMs.
    ScopedReportWriter reportGuard(request.reportPath, report);
    ScopedTotalElapsedUpdater totalTimerGuard(report);
    ScopedLogSink logSink([&listener](LogLevel level, const std::string& msg) {
        listener.onLog(level, msg);
    });

    try {
        if (cancel.isCancelled()) {
            return failWithReport(report, StitchErrorCode::CANCELLED, "Stitch cancelled");
        }

        ScopedGlobalCancelSync cancelSync;
        if (cancel.isCancelled()) {
            return failWithReport(report, StitchErrorCode::CANCELLED, "Stitch cancelled");
        }

        const Status reqSt = validateRequestStruct(request);
        if (!reqSt.ok) {
            return failWithReport(report, reqSt.errorCode, reqSt.errorMessage);
        }

        const auto featureKindRes = parseFeatureKind(request.featureType);
        if (!featureKindRes.ok) {
            return failWithReport(report, featureKindRes.errorCode, featureKindRes.errorMessage);
        }

        const std::string workDir = options.workDirOverride.empty()
            ? (std::filesystem::path(request.sessionDir) / "work").string()
            : options.workDirOverride;

        int32_t activeCurrent = 0;
        int32_t activeTotal = 0;
        ProgressReporter reporter(
            defaultStageWeights(request.hdrFusion),
            [&](int32_t stageId, int32_t /*stageTenths*/, int32_t overallTenths) {
                if (cancel.isCancelled()) {
                    requestCancel();
                }
                listener.onProgress(stageId, overallTenths, activeCurrent, activeTotal);
            }
        );

        // --- Stage 0: PREFLIGHT ---
        SessionData session;
        std::vector<FrameInfo> frames;
        MemoryPlan plan;
        std::unique_ptr<CheckpointLedger> ledgerPtr;
        {
            double preflightMs = 0.0;
            ScopedTimer stTimer(&preflightMs);
            reporter.beginStage(StageId::PREFLIGHT);

            if (options.cleanWorkDir) {
                removeDirectoryRecursive(workDir);
            }

            const auto sessionRes = loadSession(request.sessionDir, true);
            if (!sessionRes.ok) {
                report.stageTimingsMs["PREFLIGHT"] = preflightMs;
                return failWithReport(report, sessionRes.errorCode, sessionRes.errorMessage);
            }
            session = sessionRes.value;
            report.sessionId = session.sessionId;

            const auto framesRes = buildFrameInfos(session, request.sessionDir);
            if (!framesRes.ok) {
                report.stageTimingsMs["PREFLIGHT"] = preflightMs;
                return failWithReport(report, framesRes.errorCode, framesRes.errorMessage);
            }
            frames = framesRes.value;
            report.frameCount = static_cast<int32_t>(frames.size());

            std::vector<std::string> frameFilePaths;
            frameFilePaths.reserve(frames.size());
            int32_t maxW = session.camera.imageWidth;
            int32_t maxH = session.camera.imageHeight;
            for (const auto& f : frames) {
                frameFilePaths.push_back(f.path);
                for (const auto& ep : f.exposurePaths) {
                    frameFilePaths.push_back(ep);
                }
                maxW = std::max(maxW, f.width);
                maxH = std::max(maxH, f.height);
            }

            const auto bytesRes = computeTotalFileBytes(frameFilePaths);
            if (!bytesRes.ok) {
                report.stageTimingsMs["PREFLIGHT"] = preflightMs;
                return failWithReport(report, bytesRes.errorCode, bytesRes.errorMessage);
            }

            const auto planRes = planMemory(
                request.canvasWidth,
                static_cast<int32_t>(frames.size()),
                maxW,
                maxH,
                request.memoryBudgetMb,
                request.degradeLevel,
                request.hdrFusion,
                request.maxThreads
            );
            if (!planRes.ok) {
                report.stageTimingsMs["PREFLIGHT"] = preflightMs;
                return failWithReport(report, planRes.errorCode, planRes.errorMessage);
            }
            plan = planRes.value;
            report.effectivePlan = plan;

            const Status spaceSt = checkPreflightFreeSpace(
                request.outputJpegPath,
                bytesRes.value,
                plan.effectiveCanvasW,
                plan.effectiveCanvasH,
                options.freeSpaceFn
            );
            if (!spaceSt.ok) {
                report.stageTimingsMs["PREFLIGHT"] = preflightMs;
                return failWithReport(report, spaceSt.errorCode, spaceSt.errorMessage);
            }

            auto ckRes = CheckpointLedger::loadOrRecover(
                workDir,
                buildCheckpointInputs(
                    session,
                    frames,
                    featureKindToString(featureKindRes.value),
                    plan,
                    request.jpegQuality,
                    request.hdrFusion
                )
            );
            if (!ckRes.ok) {
                report.stageTimingsMs["PREFLIGHT"] = preflightMs;
                return failWithReport(report, ckRes.errorCode, ckRes.errorMessage);
            }
            ledgerPtr = std::make_unique<CheckpointLedger>(std::move(ckRes.value));

            cv::ocl::setUseOpenCL(false);
            cv::setNumThreads(plan.threads);

            preflightMs = stTimer.elapsedMs();
            report.stageTimingsMs["PREFLIGHT"] = preflightMs;
            reporter.endStage();
        }
        CheckpointLedger& ledger = *ledgerPtr;

        // --- Stage 1: HDR_FUSE (single substitution point for downstream frame paths) ---
        checkCombinedCancel(cancel);
        std::vector<FrameInfo> workFrames = frames;
        if (request.hdrFusion) {
            double hdrMs = 0.0;
            ScopedTimer stTimer(&hdrMs);
            const auto res = runHdrFusion(
                frames,
                workDir,
                reporter,
                ledger,
                [&cancel]() { return cancel.isCancelled() || isCancelled(); }
            );
            hdrMs = stTimer.elapsedMs();
            report.stageTimingsMs["HDR_FUSE"] = hdrMs;
            if (!res.ok) {
                return failWithReport(report, res.errorCode, res.errorMessage);
            }
            workFrames = res.value.frames;
            for (const auto& w : res.value.warnings) {
                appendUniqueWarning(report.warnings, w);
            }
        }

        // --- Stage 2: FEATURES ---
        checkCombinedCancel(cancel);
        FeatureSet featOut;
        {
            double featMs = 0.0;
            ScopedTimer stTimer(&featMs);
            const auto res = extractFeatures(
                workFrames,
                workDir,
                plan,
                featureKindRes.value,
                reporter,
                ledger
            );
            featMs = stTimer.elapsedMs();
            report.stageTimingsMs["FEATURES"] = featMs;
            if (!res.ok) {
                return failWithReport(report, res.errorCode, res.errorMessage);
            }
            featOut = res.value;
        }

        // --- Stage 3: MATCHING ---
        checkCombinedCancel(cancel);
        MatchingResult matchOut;
        {
            double matchMs = 0.0;
            ScopedTimer stTimer(&matchMs);
            const auto res = matchNeighbors(
                session,
                featOut,
                workDir,
                plan,
                reporter,
                ledger
            );
            matchMs = stTimer.elapsedMs();
            report.stageTimingsMs["MATCHING"] = matchMs;
            if (!res.ok) {
                return failWithReport(report, res.errorCode, res.errorMessage);
            }
            matchOut = res.value;
            report.pairCount = matchOut.pairsAccepted;
            report.matchCount = matchOut.totalMatches;
            report.inlierCount = matchOut.totalInliers;
        }

        // --- Stage 4: ALIGNMENT ---
        checkCombinedCancel(cancel);
        AlignmentResult alignOut;
        {
            double alignMs = 0.0;
            ScopedTimer stTimer(&alignMs);
            const auto res = alignCameras(
                session,
                featOut,
                matchOut,
                workDir,
                plan,
                reporter,
                ledger
            );
            alignMs = stTimer.elapsedMs();
            report.stageTimingsMs["ALIGNMENT"] = alignMs;
            if (!res.ok) {
                return failWithReport(report, res.errorCode, res.errorMessage);
            }
            alignOut = res.value;
            report.usedFrameCount =
                alignOut.baFrameCount + alignOut.interpFrameCount + alignOut.imuFrameCount;
            for (const auto& w : alignOut.camerasFile.warnings) {
                appendUniqueWarning(report.warnings, w);
            }
        }

        // --- Stage 5: SEAMS ---
        checkCombinedCancel(cancel);
        SeamsResult seamsOut;
        {
            double seamsMs = 0.0;
            ScopedTimer stTimer(&seamsMs);
            const auto res = findSeams(
                session,
                workFrames,
                alignOut.camerasFile,
                workDir,
                plan,
                reporter,
                ledger
            );
            seamsMs = stTimer.elapsedMs();
            report.stageTimingsMs["SEAMS"] = seamsMs;
            if (!res.ok) {
                return failWithReport(report, res.errorCode, res.errorMessage);
            }
            seamsOut = res.value;
            for (const auto& w : seamsOut.metadata.warnings) {
                appendUniqueWarning(report.warnings, w);
            }
        }

        // --- Stage 6: BLEND ---
        checkCombinedCancel(cancel);
        BlendResult blendOut;
        {
            double blendMs = 0.0;
            ScopedTimer stTimer(&blendMs);
            const auto res = composeTiles(
                session,
                workFrames,
                alignOut.camerasFile,
                seamsOut,
                workDir,
                plan,
                reporter,
                ledger,
                options.composeOptions
            );
            blendMs = stTimer.elapsedMs();
            report.stageTimingsMs["BLEND"] = blendMs;
            if (!res.ok) {
                return failWithReport(report, res.errorCode, res.errorMessage);
            }
            blendOut = res.value;
            report.uncoveredFraction = blendOut.uncoveredFraction;
            if (blendOut.uncoveredFraction > 0.0 || seamsOut.metadata.coveredFraction < 0.999) {
                appendUniqueWarning(report.warnings, "UNCOVERED_CANVAS_REGIONS");
            }
        }

        // Release large intermediate seam masks before JPEG streaming encode.
        seamsOut.seamMasks.clear();
        seamsOut.seamMasks.shrink_to_fit();

        // --- Stage 7: ENCODE ---
        checkCombinedCancel(cancel);
        {
            double encodeMs = 0.0;
            ScopedTimer stTimer(&encodeMs);

            const int32_t outW = plan.effectiveCanvasW;
            const int32_t outH = plan.effectiveCanvasH;
            const int32_t proxyW = std::min(outW, kMaxViewerProxyWidth);
            const int32_t proxyH = proxyW / 2;

            bool encodeCachedOk = false;
            if (ledger.isDone(StageId::ENCODE)) {
                const auto vPano = verifyOutputJpeg(request.outputJpegPath, outW, outH);
                const auto vProxy = jpegSize(request.viewerProxyPath);
                const auto vThumb = jpegSize(request.thumbPath);
                if (vPano.ok &&
                    vProxy.ok && vProxy.value.width == proxyW && vProxy.value.height == proxyH &&
                    vThumb.ok && vThumb.value.width == kThumbnailWidth &&
                    vThumb.value.height == kThumbnailHeight) {
                    encodeCachedOk = true;
                    reporter.jumpCompletedStage(StageId::ENCODE);
                } else {
                    const Status inv = ledger.invalidateFrom(StageId::ENCODE);
                    if (!inv.ok) {
                        report.stageTimingsMs["ENCODE"] = stTimer.elapsedMs();
                        return failWithReport(report, inv.errorCode, inv.errorMessage);
                    }
                }
            }

            if (!encodeCachedOk) {
                reporter.beginStage(StageId::ENCODE);

                ExifMetadata exifMeta = exifMetadataFromRequest(
                    request,
                    session.device.manufacturer,
                    session.device.model
                );
                exifMeta.pixelWidth = outW;
                exifMeta.pixelHeight = outH;
                const auto exifRes = buildExifApp1Payload(exifMeta);
                if (!exifRes.ok) {
                    report.stageTimingsMs["ENCODE"] = stTimer.elapsedMs();
                    return failWithReport(report, exifRes.errorCode, exifRes.errorMessage);
                }

                GpanoXmpParams xmpParams;
                xmpParams.canvasWidth = outW;
                xmpParams.canvasHeight = outH;
                xmpParams.software = request.software;
                xmpParams.sourcePhotosCount = static_cast<int32_t>(frames.size());
                xmpParams.poseHeadingDeg = request.poseHeadingDeg;
                const auto xmpRes = buildGpanoXmpApp1Payload(xmpParams);
                if (!xmpRes.ok) {
                    report.stageTimingsMs["ENCODE"] = stTimer.elapsedMs();
                    return failWithReport(report, xmpRes.errorCode, xmpRes.errorMessage);
                }

                // Marker order invariant: EXIF APP1 first, XMP APP1 second, both before scan data.
                const std::vector<App1Segment> segments = {
                    App1Segment{exifRes.value},
                    App1Segment{xmpRes.value},
                };

                const Status encSt = encodeFromTiles(
                    blendOut.grid,
                    tilesDirPath(workDir),
                    request.outputJpegPath,
                    request.jpegQuality,
                    segments,
                    [&](int32_t bandDone, int32_t totalBands) {
                        activeCurrent = bandDone;
                        activeTotal = totalBands;
                        reporter.update(bandDone, totalBands);
                    },
                    [&cancel]() { return cancel.isCancelled() || isCancelled(); }
                );
                activeCurrent = 0;
                activeTotal = 0;
                if (!encSt.ok) {
                    report.stageTimingsMs["ENCODE"] = stTimer.elapsedMs();
                    return failWithReport(report, encSt.errorCode, encSt.errorMessage);
                }

                checkCombinedCancel(cancel);
                const auto proxyRes = generateProxyAndThumb(
                    request.outputJpegPath,
                    request.viewerProxyPath,
                    request.thumbPath,
                    request.software,
                    static_cast<int32_t>(frames.size()),
                    request.poseHeadingDeg
                );
                if (!proxyRes.ok) {
                    report.stageTimingsMs["ENCODE"] = stTimer.elapsedMs();
                    return failWithReport(report, proxyRes.errorCode, proxyRes.errorMessage);
                }

                const Status markSt = ledger.markDone(StageId::ENCODE);
                if (!markSt.ok) {
                    report.stageTimingsMs["ENCODE"] = stTimer.elapsedMs();
                    return failWithReport(report, markSt.errorCode, markSt.errorMessage);
                }
                reporter.endStage();
            }
            encodeMs = stTimer.elapsedMs();
            report.stageTimingsMs["ENCODE"] = encodeMs;
        }

        // --- Stage 8: FINALIZE ---
        checkCombinedCancel(cancel);
        {
            double finalizeMs = 0.0;
            ScopedTimer stTimer(&finalizeMs);
            reporter.beginStage(StageId::FINALIZE);

            totalTimerGuard.flush();
            report.stageTimingsMs["FINALIZE"] = stTimer.elapsedMs();

            const Status finSt = runFinalize(
                request.outputJpegPath,
                request.viewerProxyPath,
                request.thumbPath,
                plan.effectiveCanvasW,
                plan.effectiveCanvasH,
                request.reportPath,
                report
            );
            finalizeMs = stTimer.elapsedMs();
            report.stageTimingsMs["FINALIZE"] = finalizeMs;
            totalTimerGuard.flush();

            if (!finSt.ok) {
                return failWithReport(report, finSt.errorCode, finSt.errorMessage);
            }

            const Status markFin = ledger.markDone(StageId::FINALIZE);
            if (!markFin.ok) {
                return failWithReport(report, markFin.errorCode, markFin.errorMessage);
            }
            // Write final report one more time so FINALIZE elapsed time is exact.
            writeStitchReport(request.reportPath, report);
            reportGuard.dismiss();
            reporter.endStage();
        }

        return StitchErrorCode::OK;
    } catch (const CancelledException&) {
        return failWithReport(report, StitchErrorCode::CANCELLED, "Stitch cancelled");
    } catch (const std::bad_alloc&) {
        return failWithReport(
            report,
            StitchErrorCode::OUT_OF_MEMORY,
            "Native out of memory (std::bad_alloc)"
        );
    } catch (const cv::Exception& ex) {
        if (ex.code == cv::Error::StsNoMem) {
            return failWithReport(
                report,
                StitchErrorCode::OUT_OF_MEMORY,
                std::string("OpenCV out of memory: ") + ex.what()
            );
        }
        return failWithReport(
            report,
            StitchErrorCode::INTERNAL_ERROR,
            std::string("OpenCV error: ") + ex.what()
        );
    } catch (const std::exception& ex) {
        return failWithReport(
            report,
            StitchErrorCode::INTERNAL_ERROR,
            std::string("Native exception: ") + ex.what()
        );
    } catch (...) {
        return failWithReport(
            report,
            StitchErrorCode::INTERNAL_ERROR,
            "Unknown native exception"
        );
    }
}

}  // namespace spherecam
