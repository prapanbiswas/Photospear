#include "spherecam/compose.hpp"

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <string_view>
#include <vector>

#include "compose_helpers.hpp"

namespace spherecam {
namespace {

// PNG compression level for quick preview artifact (work/blend_preview.png).
constexpr int32_t kBlendPreviewPngCompression = 3;

}  // namespace

Status assembleBlendPreview(
    const std::string& workDir,
    const std::string& outPngPath,
    int32_t maxWidth
) {
    if (workDir.empty() || outPngPath.empty() || maxWidth <= 0) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "assembleBlendPreview requires non-empty paths and maxWidth > 0"
        );
    }

    const auto gridRes = loadTileGridJson(tileGridJsonPath(workDir));
    if (!gridRes.ok) {
        return Status::failure(gridRes.errorCode, gridRes.errorMessage);
    }
    const TileGridSpec& grid = gridRes.value;

    for (const BlendTile& tile : grid.tiles) {
        if (!detail::isTileFileComplete(tileFilePath(workDir, tile), tile)) {
            return Status::failure(
                StitchErrorCode::IO_ERROR,
                "Missing or truncated tile file for preview: " + tile.fileName
            );
        }
    }

    const int32_t previewW = std::min(grid.canvasW, maxWidth);
    const int32_t previewH = std::max(1, static_cast<int32_t>(
        std::llround(static_cast<double>(grid.canvasH) *
                     (static_cast<double>(previewW) / static_cast<double>(grid.canvasW)))
    ));

    cv::Mat previewBgr(previewH, previewW, CV_8UC3, cv::Scalar(0, 0, 0));
    std::vector<cv::Vec3f> accumRow(static_cast<std::size_t>(previewW), cv::Vec3f(0.0f, 0.0f, 0.0f));
    double accumWeight = 0.0;
    int32_t curPy = 0;
    const double scaleY = static_cast<double>(previewH) / static_cast<double>(grid.canvasH);
    const double invScaleY = static_cast<double>(grid.canvasH) / static_cast<double>(previewH);

    cv::Mat fullCanvasRow(1, grid.canvasW, CV_8UC3);
    cv::Mat resizedRow(1, previewW, CV_8UC3);
    std::vector<uint8_t> tileRowScratch;

    auto flushPreviewRow = [&](int32_t py) {
        if (py >= previewH) {
            return;
        }
        uint8_t* dst = previewBgr.ptr<uint8_t>(py);
        const double norm = (accumWeight > 0.0) ? (1.0 / accumWeight) : 0.0;
        for (int32_t x = 0; x < previewW; ++x) {
            const cv::Vec3f& acc = accumRow[static_cast<std::size_t>(x)];
            dst[x * 3 + 0] = static_cast<uint8_t>(std::clamp<long long>(std::llround(acc[0] * norm), 0LL, 255LL));
            dst[x * 3 + 1] = static_cast<uint8_t>(std::clamp<long long>(std::llround(acc[1] * norm), 0LL, 255LL));
            dst[x * 3 + 2] = static_cast<uint8_t>(std::clamp<long long>(std::llround(acc[2] * norm), 0LL, 255LL));
            accumRow[static_cast<std::size_t>(x)] = cv::Vec3f(0.0f, 0.0f, 0.0f);
        }
        accumWeight = 0.0;
    };

    for (int32_t r = 0; r < grid.tileRows; ++r) {
        std::vector<const BlendTile*> rowTiles(static_cast<std::size_t>(grid.tileCols), nullptr);
        int32_t rowHeight = 0;
        int32_t rowY0 = 0;
        for (const BlendTile& t : grid.tiles) {
            if (t.row == r && t.col >= 0 && t.col < grid.tileCols) {
                rowTiles[static_cast<std::size_t>(t.col)] = &t;
                rowHeight = t.core.height;
                rowY0 = t.core.y;
            }
        }
        std::vector<std::ifstream> streams(static_cast<std::size_t>(grid.tileCols));
        for (int32_t c = 0; c < grid.tileCols; ++c) {
            if (rowTiles[static_cast<std::size_t>(c)] == nullptr) {
                return Status::failure(StitchErrorCode::IO_ERROR, "Missing tile in grid row");
            }
            streams[static_cast<std::size_t>(c)].open(
                tileFilePath(workDir, *rowTiles[static_cast<std::size_t>(c)]),
                std::ios::binary
            );
            if (!streams[static_cast<std::size_t>(c)].is_open()) {
                return Status::failure(StitchErrorCode::IO_ERROR, "Failed to open tile for preview");
            }
        }

        for (int32_t ly = 0; ly < rowHeight; ++ly) {
            checkCancelled();
            const int32_t cy = rowY0 + ly;
            uint8_t* canvasRowPtr = fullCanvasRow.ptr<uint8_t>(0);
            for (int32_t c = 0; c < grid.tileCols; ++c) {
                const BlendTile& t = *rowTiles[static_cast<std::size_t>(c)];
                const std::size_t rowBytes = static_cast<std::size_t>(t.core.width) * 3;
                tileRowScratch.resize(rowBytes);
                if (!streams[static_cast<std::size_t>(c)].read(
                        reinterpret_cast<char*>(tileRowScratch.data()),
                        static_cast<std::streamsize>(rowBytes))) {
                    return Status::failure(
                        StitchErrorCode::IO_ERROR,
                        "Short read while streaming tile row: " + t.fileName
                    );
                }
                uint8_t* dstSlice = canvasRowPtr + static_cast<std::size_t>(t.core.x) * 3;
                for (int32_t x = 0; x < t.core.width; ++x) {
                    dstSlice[x * 3 + 0] = tileRowScratch[static_cast<std::size_t>(x) * 3 + 2];
                    dstSlice[x * 3 + 1] = tileRowScratch[static_cast<std::size_t>(x) * 3 + 1];
                    dstSlice[x * 3 + 2] = tileRowScratch[static_cast<std::size_t>(x) * 3 + 0];
                }
            }

            if (previewW == grid.canvasW) {
                resizedRow = fullCanvasRow;
            } else {
                cv::resize(fullCanvasRow, resizedRow, cv::Size(previewW, 1), 0.0, 0.0, cv::INTER_AREA);
            }
            const uint8_t* rPtr = resizedRow.ptr<uint8_t>(0);

            // Distribute canvas row cy cleanly into overlapping preview rows (exact area average).
            double remFrom = static_cast<double>(cy);
            const double rowEnd = remFrom + 1.0;
            while (curPy < previewH) {
                const double pyStartCanvas = static_cast<double>(curPy) * invScaleY;
                const double pyEndCanvas = static_cast<double>(curPy + 1) * invScaleY;
                const double overlap = std::min(rowEnd, pyEndCanvas) - std::max(remFrom, pyStartCanvas);
                if (overlap > 0.0) {
                    const float w = static_cast<float>(overlap * scaleY);
                    for (int32_t x = 0; x < previewW; ++x) {
                        accumRow[static_cast<std::size_t>(x)][0] += static_cast<float>(rPtr[x * 3 + 0]) * w;
                        accumRow[static_cast<std::size_t>(x)][1] += static_cast<float>(rPtr[x * 3 + 1]) * w;
                        accumRow[static_cast<std::size_t>(x)][2] += static_cast<float>(rPtr[x * 3 + 2]) * w;
                    }
                    accumWeight += static_cast<double>(w);
                }
                if (rowEnd + 1e-9 >= pyEndCanvas) {
                    flushPreviewRow(curPy);
                    ++curPy;
                    if (rowEnd <= pyEndCanvas + 1e-9) {
                        break;
                    }
                } else {
                    break;
                }
            }
        }
    }
    if (accumWeight > 0.0 && curPy < previewH) {
        flushPreviewRow(curPy);
    }

    std::vector<uint8_t> encoded;
    if (!cv::imencode(".png", previewBgr, encoded, {cv::IMWRITE_PNG_COMPRESSION, kBlendPreviewPngCompression})) {
        return Status::failure(StitchErrorCode::IO_ERROR, "Failed to PNG-encode blend_preview.png");
    }
    return writeFileAtomic(
        outPngPath,
        std::string_view(reinterpret_cast<const char*>(encoded.data()), encoded.size())
    );
}

}  // namespace spherecam
