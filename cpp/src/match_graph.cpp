#include "spherecam/match_graph.hpp"

#include <algorithm>
#include <numeric>
#include <queue>

namespace spherecam {

int32_t MatchGraph::degree(int32_t frameId) const noexcept {
    if (frameId < 0 || static_cast<std::size_t>(frameId) >= degrees.size()) {
        return 0;
    }
    return degrees[static_cast<std::size_t>(frameId)];
}

int32_t MatchGraph::edgeCount() const noexcept {
    int64_t degreeSum = 0;
    for (int32_t d : degrees) {
        degreeSum += static_cast<int64_t>(d);
    }
    return static_cast<int32_t>(degreeSum / 2);
}

MatchGraph buildMatchGraph(
    int32_t numFrames,
    const std::vector<cv::detail::MatchesInfo>& pairwiseMatches
) {
    MatchGraph graph;
    if (numFrames <= 0) {
        return graph;
    }

    const std::size_t n = static_cast<std::size_t>(numFrames);
    graph.numFrames = numFrames;
    graph.adjacency.resize(n);
    graph.degrees.assign(n, 0);
    graph.componentOfFrame.assign(n, -1);

    const std::size_t expectedSize = n * n;
    if (pairwiseMatches.size() == expectedSize) {
        for (int32_t i = 0; i < numFrames; ++i) {
            for (int32_t j = i + 1; j < numFrames; ++j) {
                const auto& fwd = pairwiseMatches[static_cast<std::size_t>(i) * n + static_cast<std::size_t>(j)];
                const auto& rev = pairwiseMatches[static_cast<std::size_t>(j) * n + static_cast<std::size_t>(i)];
                const bool fwdOk = (fwd.num_inliers > 0 && fwd.confidence > 0.0 && !fwd.H.empty());
                const bool revOk = (rev.num_inliers > 0 && rev.confidence > 0.0 && !rev.H.empty());
                if (fwdOk || revOk) {
                    graph.adjacency[static_cast<std::size_t>(i)].push_back(j);
                    graph.adjacency[static_cast<std::size_t>(j)].push_back(i);
                }
            }
        }
    }

    for (std::size_t i = 0; i < n; ++i) {
        auto& adj = graph.adjacency[i];
        std::sort(adj.begin(), adj.end());
        adj.erase(std::unique(adj.begin(), adj.end()), adj.end());
        graph.degrees[i] = static_cast<int32_t>(adj.size());
    }

    std::vector<bool> visited(n, false);
    for (int32_t start = 0; start < numFrames; ++start) {
        const std::size_t startIdx = static_cast<std::size_t>(start);
        if (visited[startIdx]) {
            continue;
        }
        const int32_t compId = static_cast<int32_t>(graph.components.size());
        std::vector<int32_t> component;
        std::queue<int32_t> q;
        visited[startIdx] = true;
        graph.componentOfFrame[startIdx] = compId;
        q.push(start);

        while (!q.empty()) {
            const int32_t u = q.front();
            q.pop();
            component.push_back(u);
            for (int32_t v : graph.adjacency[static_cast<std::size_t>(u)]) {
                const std::size_t vIdx = static_cast<std::size_t>(v);
                if (!visited[vIdx]) {
                    visited[vIdx] = true;
                    graph.componentOfFrame[vIdx] = compId;
                    q.push(v);
                }
            }
        }
        std::sort(component.begin(), component.end());
        graph.components.push_back(std::move(component));
    }

    return graph;
}

}  // namespace spherecam
