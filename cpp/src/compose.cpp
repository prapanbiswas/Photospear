#include "spherecam/compose.hpp"

#include <opencv2/core/ocl.hpp>
#include <opencv2/stitching/detail/blenders.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <string_view>
#include <utility>
#include <vector>

#include "compose_helpers.hpp"
#include "spherecam/canvas.hpp"
#include "spherecam/jpeg_region.hpp"
#include "spherecam/kabsch.hpp"
#include "spherecam/warp.hpp"

namespace spherecam {
namespace {

// Sub-tile progress units allowing fractional updates per fed frame (Requirement 5).
constexpr int64_t kProgressUnitsPerTile = 1000;
constexpr int64_t kProgressFeedRange = 900;

struct FrameBlendMeta {
    int32_t frameId = 0;
    FrameFootprint canvasRoi;
    cv::Mat dilatedSeamMask;
    cv::detail::CameraParams fullCam;
    cv::Size fullSize;
    int32_t scaleDenom = 1;
    int32_t padPx = detail::kSourceBboxBasePadPx;
    std::array<double, 3> gammaBgr = {1.0, 1.0, 1.0};
};

struct FrameIntersection {
    int32_t frameIdx = 0;
    int32_t shiftWc = 0;
    cv::Rect interRect;
};

void collectOverlappingFrames(
    const BlendTile& tile,
    int32_t canvasW,
    const std::vector<FrameBlendMeta>& metas,
    std::vector<FrameIntersection>& out
) {
    out.clear();
    const int32_t shifts[3] = {-canvasW, 0, canvasW};
    for (int32_t i = 0; i < static_cast<int32_t>(metas.size()); ++i) {
        const FrameFootprint& fp = metas[static_cast<std::size_t>(i)].canvasRoi;
        if (fp.width <= 0 || fp.height <= 0) {
            continue;
        }
        const bool isFullSpan = fp.isPoleFrame || fp.width >= canvasW;
        if (isFullSpan) {
            const cv::Rect fullRect(tile.work.x, fp.y0, tile.work.width, fp.height);
            const cv::Rect inter = fullRect & tile.work;
            if (!inter.empty()) {
                out.push_back(FrameIntersection{i, 0, inter});
            }
            continue;
        }
        for (int32_t shift : shifts) {
            const cv::Rect shifted(fp.x0 + shift, fp.y0, fp.width, fp.height);
            const cv::Rect inter = shifted & tile.work;
            if (!inter.empty()) {
                out.push_back(FrameIntersection{i, shift, inter});
            }
        }
    }
}

Status blendSingleTile(
    const BlendTile& tile,
    int32_t tileIdx,
    int32_t totalTiles,
    const TileGridSpec& grid,
    const AlignedCamerasFile& cameras,
    const SeamsResult& seams,
    const std::vector<FrameInfo>& frames,
    const std::vector<FrameBlendMeta>& metas,
    const std::string& workDir,
    bool verifyNoCoveredUnowned,
    ProgressReporter& reporter,
    int64_t& outUncoveredPx,
    int64_t& outUnownedCoveredPx
) {
    outUncoveredPx = 0;
    outUnownedCoveredPx = 0;

    std::vector<FrameIntersection> overlaps;
    collectOverlappingFrames(tile, grid.canvasW, metas, overlaps);

    const std::size_t tileBytes =
        static_cast<std::size_t>(tile.core.width) *
        static_cast<std::size_t>(tile.core.height) *
        static_cast<std::size_t>(kTileRgbChannels);
    std::vector<uint8_t> rgbOut(tileBytes, 0);

    if (overlaps.empty()) {
        outUncoveredPx = static_cast<int64_t>(tile.core.width) * static_cast<int64_t>(tile.core.height);
        return writeFileAtomic(
            tileFilePath(workDir, tile),
            std::string_view(reinterpret_cast<const char*>(rgbOut.data()), rgbOut.size())
        );
    }

    const int32_t seamCanvasW = seams.metadata.seamCanvasW;
    const int32_t seamCanvasH = seams.metadata.seamCanvasH;
    const int64_t totalProgress = static_cast<int64_t>(totalTiles) * kProgressUnitsPerTile;
    const int64_t tileBaseProgress = static_cast<int64_t>(tileIdx) * kProgressUnitsPerTile;

    cv::Mat validUnionCore;
    cv::Mat blendUnionCore;
    if (verifyNoCoveredUnowned) {
        validUnionCore = cv::Mat::zeros(tile.core.size(), CV_8UC1);
        blendUnionCore = cv::Mat::zeros(tile.core.size(), CV_8UC1);
    }

    cv::Mat dst16s;
    cv::Mat dstMask;
    int32_t fedCount = 0;

    {
        cv::Ptr<cv::detail::Blender> blender;
        if (grid.numBands <= 1) {
            blender = cv::makePtr<cv::detail::FeatherBlender>();
        } else {
            blender = cv::makePtr<cv::detail::MultiBandBlender>(false, grid.numBands, CV_16S);
        }
        blender->prepare(tile.work);

        const int32_t nOverlaps = static_cast<int32_t>(overlaps.size());
        for (int32_t oIdx = 0; oIdx < nOverlaps; ++oIdx) {
            checkCancelled();
            const FrameIntersection& fi = overlaps[static_cast<std::size_t>(oIdx)];
            const FrameBlendMeta& meta = metas[static_cast<std::size_t>(fi.frameIdx)];
            const FrameInfo& frame = frames[static_cast<std::size_t>(fi.frameIdx)];

            const cv::Rect srcFullRect = detail::computeSourceBoundingBox(
                meta.fullCam, meta.fullSize, grid.canvasW, fi.interRect, meta.padPx
            );
            if (!srcFullRect.empty()) {
                auto decRes = decodeRegionWithMeta(frame.path, srcFullRect, meta.scaleDenom);
                if (!decRes.ok) {
                    return Status::failure(decRes.errorCode, decRes.errorMessage);
                }
                DecodedJpegRegion& dec = decRes.value;

                cv::detail::CameraParams camScaled;
                camScaled.focal = cameras.focalFull * dec.linearScaleX;
                camScaled.aspect = cameras.aspect * (dec.linearScaleY / dec.linearScaleX);
                camScaled.ppx = cameras.ppxFull * dec.linearScaleX;
                camScaled.ppy = cameras.ppyFull * dec.linearScaleY;
                camScaled.R = matx33dToMat32f(
                    cameras.cameras[static_cast<std::size_t>(fi.frameIdx)].R
                );
                camScaled.t = cv::Mat::zeros(3, 1, CV_32F);

                auto warpRes = warpToRect(
                    dec.bgr8,
                    camScaled,
                    grid.canvasW,
                    fi.interRect,
                    dec.scaledFullSize,
                    dec.scaledRect.tl()
                );
                dec.bgr8.release();
                if (!warpRes.ok) {
                    return Status::failure(warpRes.errorCode, warpRes.errorMessage);
                }

                WarpedFrame& wf = warpRes.value;
                if (cv::countNonZero(wf.mask8) > 0) {
                    cv::Mat blendMask = detail::buildUpsampledBlendMask(
                        meta.dilatedSeamMask,
                        seams.metadata.frames[static_cast<std::size_t>(fi.frameIdx)].roi,
                        seamCanvasW,
                        seamCanvasH,
                        grid.canvasW,
                        grid.canvasH,
                        fi.interRect,
                        fi.shiftWc,
                        wf.mask8
                    );

                    if (verifyNoCoveredUnowned) {
                        const cv::Rect coreInCanvas = tile.core & fi.interRect;
                        if (!coreInCanvas.empty()) {
                            const cv::Rect inInter(
                                coreInCanvas.x - fi.interRect.x,
                                coreInCanvas.y - fi.interRect.y,
                                coreInCanvas.width,
                                coreInCanvas.height
                            );
                            const cv::Rect inCore(
                                coreInCanvas.x - tile.core.x,
                                coreInCanvas.y - tile.core.y,
                                coreInCanvas.width,
                                coreInCanvas.height
                            );
                            cv::bitwise_or(validUnionCore(inCore), wf.mask8(inInter), validUnionCore(inCore));
                            cv::bitwise_or(blendUnionCore(inCore), blendMask(inInter), blendUnionCore(inCore));
                        }
                    }

                    wf.mask8.release();
                    if (cv::countNonZero(blendMask) > 0) {
                        cv::Mat img16s = detail::convertBgr8WithGainTo16S(
                            wf.bgr8, blendMask, meta.gammaBgr
                        );
                        wf.bgr8.release();
                        blender->feed(img16s, blendMask, fi.interRect.tl());
                        img16s.release();
                        ++fedCount;
                    } else {
                        wf.bgr8.release();
                    }
                    blendMask.release();
                } else {
                    wf.bgr8.release();
                    wf.mask8.release();
                }
            }

            const int64_t fracUnits =
                (static_cast<int64_t>(oIdx + 1) * kProgressFeedRange) / nOverlaps;
            reporter.update(tileBaseProgress + fracUnits, totalProgress);
        }

        checkCancelled();
        if (fedCount > 0) {
            blender->blend(dst16s, dstMask);
        }
    }  // Release blender pyramids strictly before next tile allocates anything.

    if (verifyNoCoveredUnowned) {
        cv::Mat unowned;
        cv::bitwise_and(validUnionCore, ~blendUnionCore, unowned);
        outUnownedCoveredPx = static_cast<int64_t>(cv::countNonZero(unowned));
    }

    if (fedCount == 0 || dst16s.empty() || dstMask.empty()) {
        outUncoveredPx = static_cast<int64_t>(tile.core.width) * static_cast<int64_t>(tile.core.height);
    } else {
        const cv::Rect coreInWork(
            tile.core.x - tile.work.x,
            tile.core.y - tile.work.y,
            tile.core.width,
            tile.core.height
        );
        const cv::Rect bounded = coreInWork & cv::Rect(0, 0, dst16s.cols, dst16s.rows);
        if (bounded.width != tile.core.width || bounded.height != tile.core.height) {
            return Status::failure(
                StitchErrorCode::INTERNAL_ERROR,
                "Blender output smaller than requested tile core"
            );
        }
        const cv::Mat coreImg = dst16s(bounded);
        const cv::Mat coreMask = dstMask(bounded);

        int64_t uncovered = 0;
        for (int32_t y = 0; y < tile.core.height; ++y) {
            const int16_t* bgrPtr = coreImg.ptr<int16_t>(y);
            const uint8_t* mPtr = coreMask.ptr<uint8_t>(y);
            uint8_t* outPtr = rgbOut.data() + static_cast<std::size_t>(y) * tile.core.width * 3;
            for (int32_t x = 0; x < tile.core.width; ++x) {
                if (mPtr[x] == 0) {
                    ++uncovered;
                    continue;
                }
                const int32_t sOff = x * 3;
                const int32_t dOff = x * 3;
                outPtr[dOff + 0] = static_cast<uint8_t>(std::clamp<int>(bgrPtr[sOff + 2], 0, 255));
                outPtr[dOff + 1] = static_cast<uint8_t>(std::clamp<int>(bgrPtr[sOff + 1], 0, 255));
                outPtr[dOff + 2] = static_cast<uint8_t>(std::clamp<int>(bgrPtr[sOff + 0], 0, 255));
            }
        }
        outUncoveredPx = uncovered;
    }

    dst16s.release();
    dstMask.release();

    return writeFileAtomic(
        tileFilePath(workDir, tile),
        std::string_view(reinterpret_cast<const char*>(rgbOut.data()), rgbOut.size())
    );
}

bool gridMatchesActiveRun(
    const TileGridSpec& existing,
    const TileGridSpec& expected
) noexcept {
    return existing.canvasW == expected.canvasW &&
           existing.canvasH == expected.canvasH &&
           existing.tileCoreW == expected.tileCoreW &&
           existing.tileCoreH == expected.tileCoreH &&
           existing.margin == expected.margin &&
           existing.numBands == expected.numBands &&
           existing.seamFinder == expected.seamFinder &&
           existing.blendKey == expected.blendKey &&
           existing.tiles.size() == expected.tiles.size();
}

}  // namespace

std::string computeGainsHash(const std::vector<FrameGain>& gains) {
    uint64_t h = 14695981039346656037ULL;
    const uint32_t count = static_cast<uint32_t>(gains.size());
    h = fnv1a64Append(h, std::string_view(reinterpret_cast<const char*>(&count), sizeof(count)));
    for (const FrameGain& g : gains) {
        h = fnv1a64Append(
            h, std::string_view(reinterpret_cast<const char*>(&g.frameId), sizeof(g.frameId)));
        h = fnv1a64Append(
            h, std::string_view(reinterpret_cast<const char*>(g.linearBgr.data()),
                                sizeof(g.linearBgr)));
        h = fnv1a64Append(
            h, std::string_view(reinterpret_cast<const char*>(g.gammaBgr.data()),
                                sizeof(g.gammaBgr)));
    }
    return toHex64(h);
}

Result<BlendResult> composeTiles(
    const SessionData& session,
    const std::vector<FrameInfo>& frames,
    const AlignedCamerasFile& cameras,
    const SeamsResult& seams,
    const std::string& workDir,
    const MemoryPlan& plan,
    ProgressReporter& reporter,
    CheckpointLedger& ledger,
    const ComposeOptions& options
) {
    if (workDir.empty()) {
        return Result<BlendResult>::failure(StitchErrorCode::INVALID_REQUEST, "workDir is empty");
    }
    const int32_t nFrames = static_cast<int32_t>(frames.size());
    if (nFrames <= 0 ||
        static_cast<int32_t>(cameras.cameras.size()) != nFrames ||
        static_cast<int32_t>(seams.gains.size()) != nFrames ||
        static_cast<int32_t>(seams.seamMasks.size()) != nFrames ||
        static_cast<int32_t>(seams.metadata.frames.size()) != nFrames) {
        return Result<BlendResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Frame, camera, gain, and seam mask counts must match and be > 0"
        );
    }

    try {
        checkCancelled();
        cv::ocl::setUseOpenCL(false);

        const std::string gainsHash = computeGainsHash(seams.gains);
        ledger.updateBlendGainsHash(gainsHash);
        const std::string blendKey = ledger.stageKey(StageId::BLEND);

        const int32_t coreW = (options.overrideCoreW > 0) ? options.overrideCoreW : plan.tileCoreW;
        const int32_t coreH = (options.overrideCoreH > 0) ? options.overrideCoreH : plan.tileCoreH;
        const auto gridRes = buildBlendTileGrid(
            plan.effectiveCanvasW,
            plan.effectiveCanvasH,
            coreW,
            coreH,
            plan.numBands,
            seamFinderToString(plan.seamFinder),
            blendKey
        );
        if (!gridRes.ok) {
            return Result<BlendResult>::failure(gridRes.errorCode, gridRes.errorMessage);
        }
        const TileGridSpec& grid = gridRes.value;
        const std::string tDir = tilesDirPath(workDir);
        const std::string gPath = tileGridJsonPath(workDir);

        detail::cleanupStaleTileTemps(tDir);

        // Changing BLEND key or tiling geometry wipes work/tiles/ cleanly (Requirement 4).
        bool wipeTiles = false;
        const auto existingGrid = loadTileGridJson(gPath);
        if (!existingGrid.ok || !gridMatchesActiveRun(existingGrid.value, grid)) {
            wipeTiles = true;
        }
        if (wipeTiles) {
            removeDirectoryRecursive(tDir);
            const Status mk = ensureDirectory(tDir);
            if (!mk.ok) {
                return Result<BlendResult>::failure(mk.errorCode, mk.errorMessage);
            }
            const Status inv = ledger.invalidateFrom(StageId::BLEND);
            if (!inv.ok) {
                return Result<BlendResult>::failure(inv.errorCode, inv.errorMessage);
            }
            const Status sv = saveTileGridJson(gPath, grid);
            if (!sv.ok) {
                return Result<BlendResult>::failure(sv.errorCode, sv.errorMessage);
            }
        }

        // Fast full-stage resume if ledger marks BLEND done and every tile byte size verifies.
        const int32_t nTiles = static_cast<int32_t>(grid.tiles.size());
        if (!wipeTiles && ledger.isDone(StageId::BLEND)) {
            bool allComplete = true;
            for (const BlendTile& t : grid.tiles) {
                if (!detail::isTileFileComplete(tileFilePath(workDir, t), t)) {
                    allComplete = false;
                    break;
                }
            }
            if (allComplete) {
                BlendResult cached;
                const auto sumRes = detail::loadBlendSummary(detail::blendSummaryPath(workDir));
                if (sumRes.ok && sumRes.value.blendKey == blendKey) {
                    cached = sumRes.value;
                } else {
                    cached.totalCorePixels =
                        static_cast<int64_t>(grid.canvasW) * static_cast<int64_t>(grid.canvasH);
                    cached.tilesTotal = nTiles;
                }
                cached.grid = grid;
                cached.tilesResumed = nTiles;
                cached.tilesComputed = 0;
                cached.resumedFromCheckpoint = true;
                cached.blendKey = blendKey;
                reporter.jumpCompletedStage(StageId::BLEND);
                return Result<BlendResult>::success(std::move(cached));
            }
            const Status inv = ledger.invalidateFrom(StageId::BLEND);
            if (!inv.ok) {
                return Result<BlendResult>::failure(inv.errorCode, inv.errorMessage);
            }
        }

        reporter.beginStage(StageId::BLEND);

        const int32_t refFrameW = frames[0].width;
        double hfovDeg = session.camera.hfovDeg.value_or(0.0);
        if (hfovDeg <= 0.0) {
            hfovDeg = computeHFovDeg(refFrameW, cameras.focalFull);
        }
        const int32_t chosenDenom = chooseScaleDenom(grid.canvasW, refFrameW, hfovDeg);

        std::vector<FrameBlendMeta> metas(static_cast<std::size_t>(nFrames));
        for (int32_t i = 0; i < nFrames; ++i) {
            checkCancelled();
            const auto idx = static_cast<std::size_t>(i);
            FrameBlendMeta& m = metas[idx];
            m.frameId = i;
            m.fullCam = cameras.cameraParamAt(idx, 1.0);
            m.fullSize = cv::Size(frames[idx].width, frames[idx].height);
            double frameHfov = session.camera.hfovDeg.value_or(0.0);
            if (frameHfov <= 0.0) {
                frameHfov = computeHFovDeg(frames[idx].width, cameras.focalFull);
            }
            m.scaleDenom = chooseScaleDenom(grid.canvasW, frames[idx].width, frameHfov);
            m.padPx = detail::kSourceBboxBasePadPx * m.scaleDenom;
            m.gammaBgr = seams.gains[idx].gammaBgr;

            const auto fpRes = computeFootprint(m.fullCam, m.fullSize, grid.canvasW);
            if (!fpRes.ok) {
                return Result<BlendResult>::failure(fpRes.errorCode, fpRes.errorMessage);
            }
            m.canvasRoi = fpRes.value;
            m.dilatedSeamMask = detail::dilateSeamMask3x3(
                seams.seamMasks[idx],
                seams.metadata.frames[idx].roi,
                seams.metadata.seamCanvasW
            );
        }

        BlendResult out;
        out.grid = grid;
        out.scaleDenom = chosenDenom;
        out.tilesTotal = nTiles;
        out.totalCorePixels =
            static_cast<int64_t>(grid.canvasW) * static_cast<int64_t>(grid.canvasH);
        out.blendKey = blendKey;

        const int64_t totalProgress = static_cast<int64_t>(nTiles) * kProgressUnitsPerTile;
        for (int32_t tIdx = 0; tIdx < nTiles; ++tIdx) {
            checkCancelled();
            const BlendTile& tile = grid.tiles[static_cast<std::size_t>(tIdx)];
            if (detail::isTileFileComplete(tileFilePath(workDir, tile), tile)) {
                ++out.tilesResumed;
                reporter.update(static_cast<int64_t>(tIdx + 1) * kProgressUnitsPerTile, totalProgress);
                continue;
            }

            int64_t tileUncovered = 0;
            int64_t tileUnownedCheck = 0;
            const Status st = blendSingleTile(
                tile,
                tIdx,
                nTiles,
                grid,
                cameras,
                seams,
                frames,
                metas,
                workDir,
                options.verifyNoCoveredUnowned,
                reporter,
                tileUncovered,
                tileUnownedCheck
            );
            if (!st.ok) {
                return Result<BlendResult>::failure(st.errorCode, st.errorMessage);
            }
            ++out.tilesComputed;
            out.uncoveredPixels += tileUncovered;
            out.unownedCoveredCheckPixels += tileUnownedCheck;
            reporter.update(static_cast<int64_t>(tIdx + 1) * kProgressUnitsPerTile, totalProgress);
        }

        out.uncoveredFraction = (out.totalCorePixels > 0)
            ? (static_cast<double>(out.uncoveredPixels) / static_cast<double>(out.totalCorePixels))
            : 0.0;
        out.resumedFromCheckpoint = (out.tilesComputed == 0 && out.tilesResumed == nTiles);

        const Status saveSum = detail::saveBlendSummary(workDir, out);
        if (!saveSum.ok) {
            return Result<BlendResult>::failure(saveSum.errorCode, saveSum.errorMessage);
        }
        const Status markSt = ledger.markDone(StageId::BLEND);
        if (!markSt.ok) {
            return Result<BlendResult>::failure(markSt.errorCode, markSt.errorMessage);
        }
        reporter.update(totalProgress, totalProgress);
        reporter.endStage();

        return Result<BlendResult>::success(std::move(out));
    } catch (const CancelledException&) {
        detail::cleanupStaleTileTemps(tilesDirPath(workDir));
        return Result<BlendResult>::failure(
            StitchErrorCode::CANCELLED,
            "Blend stage cancelled"
        );
    }
}

}  // namespace spherecam
