#include <doctest/doctest.h>

#include <opencv2/core.hpp>

#include <vector>

#include "spherecam/match_graph.hpp"

namespace {

cv::detail::MatchesInfo makeAcceptedEdge(int32_t src, int32_t dst, int32_t inliers) {
    cv::detail::MatchesInfo info;
    info.src_img_idx = src;
    info.dst_img_idx = dst;
    info.num_inliers = inliers;
    info.confidence = static_cast<double>(inliers) / (8.0 + 0.3 * static_cast<double>(inliers));
    info.H = cv::Mat::eye(3, 3, CV_64F);
    return info;
}

}  // namespace

TEST_CASE("MatchGraph reports single connected component and exact degrees for connected ring") {
    constexpr int32_t kN = 6;
    std::vector<cv::detail::MatchesInfo> table(static_cast<std::size_t>(kN * kN));

    for (int32_t i = 0; i < kN; ++i) {
        const int32_t j = (i + 1) % kN;
        table[static_cast<std::size_t>(i * kN + j)] = makeAcceptedEdge(i, j, 20);
        table[static_cast<std::size_t>(j * kN + i)] = makeAcceptedEdge(j, i, 20);
    }

    const spherecam::MatchGraph graph = spherecam::buildMatchGraph(kN, table);
    CHECK(graph.numFrames == kN);
    CHECK(graph.componentCount() == 1);
    CHECK(graph.isConnected() == true);
    CHECK(graph.edgeCount() == kN);
    for (int32_t i = 0; i < kN; ++i) {
        CHECK(graph.degree(i) == 2);
        CHECK(graph.componentOfFrame[static_cast<std::size_t>(i)] == 0);
    }
}

TEST_CASE("MatchGraph detects two connected components for disjoint halves") {
    constexpr int32_t kN = 6;
    std::vector<cv::detail::MatchesInfo> table(static_cast<std::size_t>(kN * kN));

    // Half A: {0, 1, 2}, Half B: {3, 4, 5}, no bridge edges.
    table[0 * kN + 1] = makeAcceptedEdge(0, 1, 18);
    table[1 * kN + 2] = makeAcceptedEdge(1, 2, 18);
    table[3 * kN + 4] = makeAcceptedEdge(3, 4, 15);
    table[4 * kN + 5] = makeAcceptedEdge(4, 5, 15);

    const spherecam::MatchGraph graph = spherecam::buildMatchGraph(kN, table);
    CHECK(graph.componentCount() == 2);
    CHECK(graph.isConnected() == false);
    CHECK(graph.edgeCount() == 4);
    CHECK(graph.degree(0) == 1);
    CHECK(graph.degree(1) == 2);
    CHECK(graph.degree(4) == 2);
    REQUIRE(graph.components.size() == 2);
    CHECK(graph.components[0] == std::vector<int32_t>{0, 1, 2});
    CHECK(graph.components[1] == std::vector<int32_t>{3, 4, 5});
}
