#include "spherecam/gain.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <queue>
#include <string_view>

#include "spherecam/canvas.hpp"

namespace spherecam {
namespace {

// Minimum positive linear gain guarded before taking log() for geometric mean normalisation.
constexpr double kMinLogSafeGain = 1e-4;
// Maximum channel count for BGR images.
constexpr int32_t kBgrChannels = 3;

std::array<double, 256> buildLinearLut() noexcept {
    std::array<double, 256> lut{};
    for (int i = 0; i < 256; ++i) {
        lut[static_cast<std::size_t>(i)] =
            255.0 * std::pow(static_cast<double>(i) / 255.0, kGainGamma);
    }
    return lut;
}

cv::Mat erodeOverlapMask(const cv::Mat& mask8, const FrameFootprint& roi, int32_t canvasW) {
    if (mask8.empty()) {
        return cv::Mat();
    }
    const int32_t kSize = 2 * kGainErodeRadiusPx + 1;
    const cv::Mat kernel = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(kSize, kSize));

    if (roi.width >= canvasW) {
        // Horizontal wrap keeps full-width pole masks from eroding artificially at columns 0 / Wc-1.
        cv::Mat hWrapped;
        cv::copyMakeBorder(
            mask8, hWrapped, 0, 0, kGainErodeRadiusPx, kGainErodeRadiusPx, cv::BORDER_WRAP);
        cv::Mat vPadded;
        cv::copyMakeBorder(
            hWrapped, vPadded, kGainErodeRadiusPx, kGainErodeRadiusPx, 0, 0,
            cv::BORDER_CONSTANT, cv::Scalar(0));
        cv::Mat eroded;
        cv::erode(vPadded, eroded, kernel, cv::Point(-1, -1), 1, cv::BORDER_CONSTANT, cv::Scalar(0));
        return eroded(cv::Rect(kGainErodeRadiusPx, kGainErodeRadiusPx, mask8.cols, mask8.rows)).clone();
    }

    cv::Mat eroded;
    cv::erode(mask8, eroded, kernel, cv::Point(-1, -1), 1, cv::BORDER_CONSTANT, cv::Scalar(0));
    return eroded;
}

GainOverlapEdge measurePairOverlap(
    int32_t idxA,
    const WarpedFrame& frameA,
    const cv::Mat& erodedMaskA,
    const std::vector<WrappedSlice>& slicesA,
    int32_t idxB,
    const WarpedFrame& frameB,
    const cv::Mat& erodedMaskB,
    const std::vector<WrappedSlice>& slicesB,
    const std::array<double, 256>& linearLut
) {
    GainOverlapEdge edge;
    edge.frameA = idxA;
    edge.frameB = idxB;

    const int32_t yStart = std::max(frameA.roi.y0, frameB.roi.y0);
    const int32_t yEnd = std::min(frameA.roi.y0 + frameA.roi.height, frameB.roi.y0 + frameB.roi.height);
    if (yStart >= yEnd) {
        return edge;
    }

    std::array<double, 3> sumA = {0.0, 0.0, 0.0};
    std::array<double, 3> sumB = {0.0, 0.0, 0.0};
    int64_t count = 0;

    // Intersect canonical [0, Wc) slices so wrap seams never double-count pixels.
    for (const auto& sa : slicesA) {
        for (const auto& sb : slicesB) {
            const int32_t xStart = std::max(sa.dstX0, sb.dstX0);
            const int32_t xEnd = std::min(sa.dstX0 + sa.width, sb.dstX0 + sb.width);
            if (xStart >= xEnd) {
                continue;
            }
            const int32_t offA = sa.srcX0 + (xStart - sa.dstX0);
            const int32_t offB = sb.srcX0 + (xStart - sb.dstX0);
            const int32_t spanW = xEnd - xStart;

            for (int32_t y = yStart; y < yEnd; ++y) {
                const int32_t ay = y - frameA.roi.y0;
                const int32_t by = y - frameB.roi.y0;
                const uint8_t* mA = erodedMaskA.ptr<uint8_t>(ay) + offA;
                const uint8_t* mB = erodedMaskB.ptr<uint8_t>(by) + offB;
                const uint8_t* pA = frameA.bgr8.ptr<uint8_t>(ay) + offA * kBgrChannels;
                const uint8_t* pB = frameB.bgr8.ptr<uint8_t>(by) + offB * kBgrChannels;

                for (int32_t dx = 0; dx < spanW; ++dx) {
                    if (mA[dx] != 0 && mB[dx] != 0) {
                        const int32_t cOff = dx * kBgrChannels;
                        sumA[0] += linearLut[pA[cOff + 0]];
                        sumA[1] += linearLut[pA[cOff + 1]];
                        sumA[2] += linearLut[pA[cOff + 2]];
                        sumB[0] += linearLut[pB[cOff + 0]];
                        sumB[1] += linearLut[pB[cOff + 1]];
                        sumB[2] += linearLut[pB[cOff + 2]];
                        ++count;
                    }
                }
            }
        }
    }

    edge.pixelCount = count;
    if (count > 0) {
        const double invN = 1.0 / static_cast<double>(count);
        for (int c = 0; c < kBgrChannels; ++c) {
            edge.meanLinearA[c] = sumA[c] * invN;
            edge.meanLinearB[c] = sumB[c] * invN;
        }
    }
    return edge;
}

}  // namespace

Result<GainCompensationResult> computeGainCompensation(
    const std::vector<WarpedFrame>& warpedFrames,
    int32_t canvasW,
    int32_t minOverlapPixels
) {
    if (canvasW <= 0) {
        return Result<GainCompensationResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "canvasW must be > 0 for gain compensation"
        );
    }
    if (minOverlapPixels <= 0) {
        return Result<GainCompensationResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "minOverlapPixels must be > 0"
        );
    }

    const int32_t n = static_cast<int32_t>(warpedFrames.size());
    GainCompensationResult result;
    result.gains.resize(static_cast<std::size_t>(n));
    for (int32_t i = 0; i < n; ++i) {
        const auto& wf = warpedFrames[static_cast<std::size_t>(i)];
        if (wf.bgr8.empty() || wf.bgr8.type() != CV_8UC3 ||
            wf.mask8.empty() || wf.mask8.type() != CV_8UC1 ||
            wf.bgr8.size() != wf.mask8.size()) {
            return Result<GainCompensationResult>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Invalid warped frame or mask buffer at index " + std::to_string(i)
            );
        }
        result.gains[static_cast<std::size_t>(i)].frameId = i;
    }
    if (n == 0) {
        return Result<GainCompensationResult>::success(std::move(result));
    }

    static const std::array<double, 256> kLinearLut = buildLinearLut();

    std::vector<cv::Mat> erodedMasks(static_cast<std::size_t>(n));
    std::vector<std::vector<WrappedSlice>> slicesByFrame(static_cast<std::size_t>(n));
    for (int32_t i = 0; i < n; ++i) {
        const auto& wf = warpedFrames[static_cast<std::size_t>(i)];
        erodedMasks[static_cast<std::size_t>(i)] = erodeOverlapMask(wf.mask8, wf.roi, canvasW);
        slicesByFrame[static_cast<std::size_t>(i)] = splitRoiSlices(wf.roi, canvasW);
    }

    std::vector<std::vector<std::size_t>> adjEdges(static_cast<std::size_t>(n));
    for (int32_t i = 0; i < n; ++i) {
        for (int32_t j = i + 1; j < n; ++j) {
            if (!roisOverlapWrapAware(
                    warpedFrames[static_cast<std::size_t>(i)].roi,
                    warpedFrames[static_cast<std::size_t>(j)].roi,
                    canvasW)) {
                continue;
            }
            GainOverlapEdge edge = measurePairOverlap(
                i, warpedFrames[static_cast<std::size_t>(i)],
                erodedMasks[static_cast<std::size_t>(i)], slicesByFrame[static_cast<std::size_t>(i)],
                j, warpedFrames[static_cast<std::size_t>(j)],
                erodedMasks[static_cast<std::size_t>(j)], slicesByFrame[static_cast<std::size_t>(j)],
                kLinearLut
            );
            if (edge.pixelCount >= static_cast<int64_t>(minOverlapPixels)) {
                const std::size_t eIdx = result.edges.size();
                result.edges.push_back(std::move(edge));
                adjEdges[static_cast<std::size_t>(i)].push_back(eIdx);
                adjEdges[static_cast<std::size_t>(j)].push_back(eIdx);
            }
        }
    }

    // Solve connected components separately so disconnected components never leak gains.
    const double invSigmaN2 = 1.0 / (kGainSigmaN * kGainSigmaN);
    const double invSigmaG2 = 1.0 / (kGainSigmaG * kGainSigmaG);

    std::vector<bool> visited(static_cast<std::size_t>(n), false);
    std::vector<int32_t> localIdx(static_cast<std::size_t>(n), -1);

    for (int32_t start = 0; start < n; ++start) {
        if (visited[static_cast<std::size_t>(start)]) {
            continue;
        }
        std::vector<int32_t> compNodes;
        std::queue<int32_t> q;
        visited[static_cast<std::size_t>(start)] = true;
        q.push(start);
        while (!q.empty()) {
            const int32_t u = q.front();
            q.pop();
            compNodes.push_back(u);
            for (const std::size_t eIdx : adjEdges[static_cast<std::size_t>(u)]) {
                const auto& e = result.edges[eIdx];
                const int32_t v = (e.frameA == u) ? e.frameB : e.frameA;
                if (!visited[static_cast<std::size_t>(v)]) {
                    visited[static_cast<std::size_t>(v)] = true;
                    q.push(v);
                }
            }
        }

        ++result.componentCount;
        const int32_t m = static_cast<int32_t>(compNodes.size());
        if (m == 1) {
            ++result.isolatedFrameCount;
            continue;  // Keeps identity gains {1, 1, 1}.
        }

        for (int32_t k = 0; k < m; ++k) {
            localIdx[static_cast<std::size_t>(compNodes[static_cast<std::size_t>(k)])] = k;
        }

        std::vector<std::size_t> compEdges;
        for (const int32_t u : compNodes) {
            for (const std::size_t eIdx : adjEdges[static_cast<std::size_t>(u)]) {
                if (result.edges[eIdx].frameA == u) {
                    compEdges.push_back(eIdx);
                }
            }
        }

        for (int c = 0; c < kBgrChannels; ++c) {
            cv::Mat A = cv::Mat::zeros(m, m, CV_64F);
            cv::Mat b = cv::Mat::zeros(m, 1, CV_64F);

            for (const std::size_t eIdx : compEdges) {
                const auto& e = result.edges[eIdx];
                const int32_t u = localIdx[static_cast<std::size_t>(e.frameA)];
                const int32_t v = localIdx[static_cast<std::size_t>(e.frameB)];
                const double nPx = static_cast<double>(e.pixelCount);
                const double iu = e.meanLinearA[static_cast<std::size_t>(c)];
                const double iv = e.meanLinearB[static_cast<std::size_t>(c)];

                A.at<double>(u, u) += nPx * (2.0 * iu * iu * invSigmaN2 + invSigmaG2);
                A.at<double>(v, v) += nPx * (2.0 * iv * iv * invSigmaN2 + invSigmaG2);
                const double cross = -2.0 * nPx * iu * iv * invSigmaN2;
                A.at<double>(u, v) += cross;
                A.at<double>(v, u) += cross;
                b.at<double>(u, 0) += nPx * invSigmaG2;
                b.at<double>(v, 0) += nPx * invSigmaG2;
            }

            cv::Mat g;
            if (!cv::solve(A, b, g, cv::DECOMP_CHOLESKY)) {
                cv::solve(A, b, g, cv::DECOMP_SVD);
            }

            double logSum = 0.0;
            for (int32_t k = 0; k < m; ++k) {
                const double raw = std::max(kMinLogSafeGain, g.at<double>(k, 0));
                logSum += std::log(raw);
            }
            const double geoMean = std::exp(logSum / static_cast<double>(m));

            for (int32_t k = 0; k < m; ++k) {
                const double normalized = std::max(kMinLogSafeGain, g.at<double>(k, 0)) / geoMean;
                const double clamped = std::clamp(normalized, kGainMin, kGainMax);
                if (clamped != normalized) {
                    ++result.clampedChannelCount;
                }
                const int32_t gid = compNodes[static_cast<std::size_t>(k)];
                result.gains[static_cast<std::size_t>(gid)].linearBgr[static_cast<std::size_t>(c)] = clamped;
                result.gains[static_cast<std::size_t>(gid)].gammaBgr[static_cast<std::size_t>(c)] =
                    std::pow(clamped, 1.0 / kGainGamma);
            }
        }

        for (const int32_t u : compNodes) {
            localIdx[static_cast<std::size_t>(u)] = -1;
        }
    }

    return Result<GainCompensationResult>::success(std::move(result));
}

cv::Mat applyGammaGainFloat(
    const cv::Mat& bgr8,
    const cv::Mat& mask8,
    const std::array<double, 3>& gammaBgr
) {
    cv::Mat out(bgr8.size(), CV_32FC3, cv::Scalar(0.0f, 0.0f, 0.0f));
    const float gb = static_cast<float>(gammaBgr[0]);
    const float gg = static_cast<float>(gammaBgr[1]);
    const float gr = static_cast<float>(gammaBgr[2]);

    for (int32_t y = 0; y < bgr8.rows; ++y) {
        const uint8_t* src = bgr8.ptr<uint8_t>(y);
        const uint8_t* m = mask8.empty() ? nullptr : mask8.ptr<uint8_t>(y);
        cv::Vec3f* dst = out.ptr<cv::Vec3f>(y);
        for (int32_t x = 0; x < bgr8.cols; ++x) {
            if (m && m[x] == 0) {
                continue;
            }
            const int32_t off = x * kBgrChannels;
            dst[x][0] = static_cast<float>(src[off + 0]) * gb;
            dst[x][1] = static_cast<float>(src[off + 1]) * gg;
            dst[x][2] = static_cast<float>(src[off + 2]) * gr;
        }
    }
    return out;
}

std::string gainsFilePath(const std::string& workDir) {
    return workDir + "/gains.bin";
}

Status saveGains(const std::string& path, const std::vector<FrameGain>& gains) {
    struct Header {
        uint32_t magic;
        uint32_t version;
        uint32_t count;
    };
    struct Record {
        int32_t frameId;
        double linearBgr[3];
        double gammaBgr[3];
    };

    const Header hdr{kGainsBinaryMagic, kGainsBinaryVersion, static_cast<uint32_t>(gains.size())};
    std::string bytes(sizeof(Header) + gains.size() * sizeof(Record), '\0');
    std::memcpy(bytes.data(), &hdr, sizeof(Header));
    for (std::size_t i = 0; i < gains.size(); ++i) {
        Record rec{};
        rec.frameId = gains[i].frameId;
        for (int c = 0; c < kBgrChannels; ++c) {
            rec.linearBgr[c] = gains[i].linearBgr[static_cast<std::size_t>(c)];
            rec.gammaBgr[c] = gains[i].gammaBgr[static_cast<std::size_t>(c)];
        }
        std::memcpy(bytes.data() + sizeof(Header) + i * sizeof(Record), &rec, sizeof(Record));
    }
    return writeFileAtomic(path, std::string_view(bytes.data(), bytes.size()));
}

Result<std::vector<FrameGain>> loadGains(const std::string& path) {
    struct Header {
        uint32_t magic;
        uint32_t version;
        uint32_t count;
    };
    struct Record {
        int32_t frameId;
        double linearBgr[3];
        double gammaBgr[3];
    };

    const auto raw = readFileString(path);
    if (!raw.ok) {
        return Result<std::vector<FrameGain>>::failure(raw.errorCode, raw.errorMessage);
    }
    if (raw.value.size() < sizeof(Header)) {
        return Result<std::vector<FrameGain>>::failure(
            StitchErrorCode::IO_ERROR,
            "gains.bin is truncated"
        );
    }
    Header hdr{};
    std::memcpy(&hdr, raw.value.data(), sizeof(Header));
    if (hdr.magic != kGainsBinaryMagic || hdr.version != kGainsBinaryVersion) {
        return Result<std::vector<FrameGain>>::failure(
            StitchErrorCode::IO_ERROR,
            "Invalid magic or version in gains.bin"
        );
    }
    const std::size_t expectedSize = sizeof(Header) + static_cast<std::size_t>(hdr.count) * sizeof(Record);
    if (raw.value.size() != expectedSize) {
        return Result<std::vector<FrameGain>>::failure(
            StitchErrorCode::IO_ERROR,
            "gains.bin byte length mismatch"
        );
    }

    std::vector<FrameGain> gains;
    gains.reserve(hdr.count);
    for (uint32_t i = 0; i < hdr.count; ++i) {
        Record rec{};
        std::memcpy(&rec, raw.value.data() + sizeof(Header) + static_cast<std::size_t>(i) * sizeof(Record), sizeof(Record));
        FrameGain fg;
        fg.frameId = rec.frameId;
        for (int c = 0; c < kBgrChannels; ++c) {
            if (!std::isfinite(rec.linearBgr[c]) || !std::isfinite(rec.gammaBgr[c]) ||
                rec.linearBgr[c] <= 0.0 || rec.gammaBgr[c] <= 0.0) {
                return Result<std::vector<FrameGain>>::failure(
                    StitchErrorCode::IO_ERROR,
                    "Invalid gain value in gains.bin"
                );
            }
            fg.linearBgr[static_cast<std::size_t>(c)] = rec.linearBgr[c];
            fg.gammaBgr[static_cast<std::size_t>(c)] = rec.gammaBgr[c];
        }
        gains.push_back(fg);
    }
    return Result<std::vector<FrameGain>>::success(std::move(gains));
}

}  // namespace spherecam
