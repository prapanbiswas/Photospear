#pragma once

#include <opencv2/stitching/detail/matchers.hpp>

#include <cstdint>
#include <vector>

namespace spherecam {

// Undirected adjacency and connected-component summary built from accepted pairwise matches.
struct MatchGraph {
    int32_t numFrames = 0;
    std::vector<std::vector<int32_t>> adjacency;
    std::vector<std::vector<int32_t>> components;
    std::vector<int32_t> componentOfFrame;
    std::vector<int32_t> degrees;

    int32_t componentCount() const noexcept { return static_cast<int32_t>(components.size()); }
    bool isConnected() const noexcept { return numFrames > 0 && components.size() == 1; }
    int32_t degree(int32_t frameId) const noexcept;
    int32_t edgeCount() const noexcept;
};

// Builds an undirected MatchGraph from a row-major numFrames x numFrames MatchesInfo table.
// Any entry with num_inliers > 0, confidence > 0, and non-empty H adds an undirected edge.
MatchGraph buildMatchGraph(
    int32_t numFrames,
    const std::vector<cv::detail::MatchesInfo>& pairwiseMatches
);

}  // namespace spherecam
