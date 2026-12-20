#pragma once

#include <opencv2/core.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/stitching/detail/matchers.hpp>

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/util.hpp"

namespace spherecam {

// Header-only metadata from a .feat file (avoids allocating descriptors in RAM).
struct FrameFeatureHeader {
    int32_t frameId = 0;
    int32_t workWidth = 0;
    int32_t workHeight = 0;
    double scaleToFull = 1.0;
    bool featureless = false;
    uint32_t keypointCount = 0;
    int32_t descriptorType = 0;
    int32_t descriptorCols = 0;
};

// Complete per-frame keypoints (in work coordinates) and continuous descriptors matrix.
struct FrameFeatureData {
    int32_t frameId = 0;
    int32_t workWidth = 0;
    int32_t workHeight = 0;
    double scaleToFull = 1.0;
    bool featureless = false;
    int32_t descriptorType = CV_32F;
    int32_t descriptorCols = 0;
    std::vector<cv::KeyPoint> keypoints;
    cv::Mat descriptors;
};

// Binary serialization payload stored in <workDir>/matches.bin.
struct MatchesFileData {
    int32_t numFrames = 0;
    std::vector<cv::detail::MatchesInfo> pairwiseMatches;
};

// Returns <workDir>/features/fNNN.feat (zero-padded to 3 digits for 0..999).
std::string featureFilePath(const std::string& workDir, int32_t frameId);

// Returns <workDir>/matches.bin.
std::string matchesFilePath(const std::string& workDir);

// Atomically writes versioned binary .feat file containing header, keypoints, and descriptors.
Status saveFeatures(const std::string& path, const FrameFeatureData& data);

// Reads only the validated header of a .feat file without allocating keypoint/descriptor buffers.
Result<FrameFeatureHeader> loadFeatureHeader(const std::string& path);

// Loads and validates a complete .feat file with exact round-trip fidelity.
Result<FrameFeatureData> loadFeatures(const std::string& path);

// Atomically writes all non-empty/accepted MatchesInfo entries to versioned binary matches.bin.
Status saveMatches(
    const std::string& path,
    int32_t numFrames,
    const std::vector<cv::detail::MatchesInfo>& pairwiseMatches
);

// Loads and validates matches.bin into a row-major numFrames x numFrames MatchesInfo vector.
Result<MatchesFileData> loadMatches(const std::string& path);

}  // namespace spherecam
