#pragma once

#include <opencv2/core.hpp>

#include <array>
#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/util.hpp"
#include "spherecam/warp.hpp"

namespace spherecam {

// Binary gains file schema version and header magic ("SPCG").
inline constexpr uint32_t kGainsBinaryMagic = 0x47435053u;
inline constexpr uint32_t kGainsBinaryVersion = 1u;

// Linear-light Brown & Lowe (2007) exposure compensation constants (Prompt 20 requirement 3):
// Gamma exponent mapping sRGB-like uint8 values [0..255] into linear light before averaging.
inline constexpr double kGainGamma = 2.2;
// Intensity noise standard deviation in [0..255] linear units (OpenCV GainCompensator default = 10).
inline constexpr double kGainSigmaN = 10.0;
// Prior gain standard deviation around unity (OpenCV GainCompensator default = 0.1).
inline constexpr double kGainSigmaG = 0.1;
// Minimum and maximum allowed linear gain multipliers per frame/channel.
inline constexpr double kGainMin = 0.5;
inline constexpr double kGainMax = 2.0;
// Erosion radius (pixels) applied to overlap masks before sampling intensities.
inline constexpr int32_t kGainErodeRadiusPx = 4;
// Minimum valid overlapping pixels required to add an intensity constraint edge.
inline constexpr int32_t kGainMinOverlapPx = 500;

struct FrameGain {
    int32_t frameId = 0;
    std::array<double, 3> linearBgr = {1.0, 1.0, 1.0};
    std::array<double, 3> gammaBgr = {1.0, 1.0, 1.0};
};

struct GainOverlapEdge {
    int32_t frameA = 0;
    int32_t frameB = 0;
    int64_t pixelCount = 0;
    std::array<double, 3> meanLinearA = {0.0, 0.0, 0.0};
    std::array<double, 3> meanLinearB = {0.0, 0.0, 0.0};
};

struct GainCompensationResult {
    std::vector<FrameGain> gains;
    std::vector<GainOverlapEdge> edges;
    int32_t componentCount = 0;
    int32_t isolatedFrameCount = 0;
    int32_t clampedChannelCount = 0;
};

// Solves per-component, per-channel Brown-Lowe linear-light gain compensation across warped frames.
// Normalises each connected component to unit geometric mean and clamps gains to [kGainMin, kGainMax].
Result<GainCompensationResult> computeGainCompensation(
    const std::vector<WarpedFrame>& warpedFrames,
    int32_t canvasW,
    int32_t minOverlapPixels = kGainMinOverlapPx
);

// Converts BGR8 to CV_32FC3 scaled by gammaBgr in float [0, 255 * gamma] without 8-bit clipping.
cv::Mat applyGammaGainFloat(
    const cv::Mat& bgr8,
    const cv::Mat& mask8,
    const std::array<double, 3>& gammaBgr
);

// Returns <workDir>/gains.bin.
std::string gainsFilePath(const std::string& workDir);

// Atomically persists versioned binary work/gains.bin.
Status saveGains(const std::string& path, const std::vector<FrameGain>& gains);

// Loads and validates versioned binary work/gains.bin.
Result<std::vector<FrameGain>> loadGains(const std::string& path);

}  // namespace spherecam
