#include <doctest/doctest.h>

#include <cmath>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include "spherecam/feature_io.hpp"
#include "spherecam/util.hpp"

TEST_CASE("saveFeatures and loadFeatures round-trip SIFT CV_32F descriptors identically") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_feat_io_sift";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const std::string path = spherecam::featureFilePath(dir.string(), 7);
    CHECK(path.find("f007.feat") != std::string::npos);

    spherecam::FrameFeatureData src;
    src.frameId = 7;
    src.workWidth = 960;
    src.workHeight = 720;
    src.scaleToFull = 4000.0 / 960.0;
    src.featureless = false;
    src.descriptorType = CV_32F;
    src.descriptorCols = 128;
    src.keypoints = {
        cv::KeyPoint(12.5f, 45.25f, 7.0f, 123.5f, 0.042f, 2, -1),
        cv::KeyPoint(800.75f, 610.5f, 14.0f, 15.25f, 0.091f, 3, -1),
    };
    src.descriptors.create(2, 128, CV_32F);
    for (int r = 0; r < 2; ++r) {
        for (int c = 0; c < 128; ++c) {
            src.descriptors.at<float>(r, c) = static_cast<float>(r * 128 + c) * 0.125f;
        }
    }

    REQUIRE(spherecam::saveFeatures(path, src).ok);

    const auto hdr = spherecam::loadFeatureHeader(path);
    REQUIRE(hdr.ok);
    CHECK(hdr.value.frameId == 7);
    CHECK(hdr.value.workWidth == 960);
    CHECK(hdr.value.workHeight == 720);
    CHECK(hdr.value.scaleToFull == doctest::Approx(src.scaleToFull));
    CHECK(hdr.value.featureless == false);
    CHECK(hdr.value.keypointCount == 2);
    CHECK(hdr.value.descriptorType == CV_32F);
    CHECK(hdr.value.descriptorCols == 128);

    const auto loaded = spherecam::loadFeatures(path);
    REQUIRE(loaded.ok);
    CHECK(loaded.value.frameId == src.frameId);
    CHECK(loaded.value.workWidth == src.workWidth);
    CHECK(loaded.value.workHeight == src.workHeight);
    CHECK(loaded.value.scaleToFull == doctest::Approx(src.scaleToFull));
    CHECK(loaded.value.featureless == src.featureless);
    REQUIRE(loaded.value.keypoints.size() == src.keypoints.size());

    for (std::size_t i = 0; i < src.keypoints.size(); ++i) {
        CHECK(loaded.value.keypoints[i].pt.x == src.keypoints[i].pt.x);
        CHECK(loaded.value.keypoints[i].pt.y == src.keypoints[i].pt.y);
        CHECK(loaded.value.keypoints[i].size == src.keypoints[i].size);
        CHECK(loaded.value.keypoints[i].angle == src.keypoints[i].angle);
        CHECK(loaded.value.keypoints[i].response == src.keypoints[i].response);
        CHECK(loaded.value.keypoints[i].octave == src.keypoints[i].octave);
    }
    REQUIRE(loaded.value.descriptors.rows == 2);
    REQUIRE(loaded.value.descriptors.cols == 128);
    REQUIRE(loaded.value.descriptors.type() == CV_32F);
    CHECK(cv::countNonZero(loaded.value.descriptors != src.descriptors) == 0);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("saveFeatures and loadFeatures round-trip AKAZE CV_8U and empty featureless files") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_feat_io_akaze";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    spherecam::FrameFeatureData akaze;
    akaze.frameId = 0;
    akaze.workWidth = 800;
    akaze.workHeight = 600;
    akaze.scaleToFull = 1.0;
    akaze.featureless = false;
    akaze.descriptorType = CV_8U;
    akaze.descriptorCols = 61;
    akaze.keypoints = {cv::KeyPoint(50.0f, 60.0f, 4.8f, 90.0f, 0.015f, 1)};
    akaze.descriptors.create(1, 61, CV_8U);
    for (int c = 0; c < 61; ++c) {
        akaze.descriptors.at<uint8_t>(0, c) = static_cast<uint8_t>((c * 13 + 5) & 0xFF);
    }

    const std::string p0 = spherecam::featureFilePath(dir.string(), 0);
    REQUIRE(spherecam::saveFeatures(p0, akaze).ok);
    const auto l0 = spherecam::loadFeatures(p0);
    REQUIRE(l0.ok);
    CHECK(l0.value.descriptorType == CV_8U);
    CHECK(l0.value.descriptorCols == 61);
    CHECK(cv::countNonZero(l0.value.descriptors != akaze.descriptors) == 0);

    spherecam::FrameFeatureData emptyFrame;
    emptyFrame.frameId = 12;
    emptyFrame.workWidth = 800;
    emptyFrame.workHeight = 600;
    emptyFrame.scaleToFull = 1.0;
    emptyFrame.featureless = true;
    emptyFrame.descriptorType = CV_32F;
    emptyFrame.descriptorCols = 0;

    const std::string p12 = spherecam::featureFilePath(dir.string(), 12);
    REQUIRE(spherecam::saveFeatures(p12, emptyFrame).ok);
    const auto l12 = spherecam::loadFeatures(p12);
    REQUIRE(l12.ok);
    CHECK(l12.value.featureless == true);
    CHECK(l12.value.keypoints.empty());
    CHECK(l12.value.descriptors.empty());

    // Corrupt/truncate check must fail with IO_ERROR rather than crash or misread.
    {
        std::ofstream ofs(p12, std::ios::binary | std::ios::trunc);
        ofs << "BAD!";
    }
    const auto bad = spherecam::loadFeatures(p12);
    CHECK(!bad.ok);
    CHECK(bad.errorCode == spherecam::StitchErrorCode::IO_ERROR);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("saveMatches and loadMatches round-trip MatchesInfo table identically") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_matches_io";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    constexpr int32_t kN = 3;
    std::vector<cv::detail::MatchesInfo> table(static_cast<std::size_t>(kN * kN));

    cv::detail::MatchesInfo fwd;
    fwd.src_img_idx = 0;
    fwd.dst_img_idx = 1;
    fwd.num_inliers = 14;
    fwd.confidence = 14.0 / (8.0 + 0.3 * 16.0);
    fwd.H = cv::Mat(cv::Matx33d(
        1.01, -0.02, 42.0,
        0.03, 0.99, -5.5,
        1e-5, -2e-5, 1.0
    ));
    for (int i = 0; i < 16; ++i) {
        fwd.matches.emplace_back(i, i + 10, 0, static_cast<float>(i) * 0.5f);
        fwd.inliers_mask.push_back(i < 14 ? 1 : 0);
    }

    cv::detail::MatchesInfo rev = fwd;
    rev.src_img_idx = 1;
    rev.dst_img_idx = 0;
    rev.H = fwd.H.inv();
    for (auto& dm : rev.matches) {
        std::swap(dm.queryIdx, dm.trainIdx);
    }

    table[0 * kN + 1] = fwd;
    table[1 * kN + 0] = rev;

    const std::string path = spherecam::matchesFilePath(dir.string());
    REQUIRE(spherecam::saveMatches(path, kN, table).ok);

    const auto loaded = spherecam::loadMatches(path);
    REQUIRE(loaded.ok);
    CHECK(loaded.value.numFrames == kN);
    REQUIRE(loaded.value.pairwiseMatches.size() == table.size());

    const auto& lFwd = loaded.value.pairwiseMatches[0 * kN + 1];
    CHECK(lFwd.src_img_idx == 0);
    CHECK(lFwd.dst_img_idx == 1);
    CHECK(lFwd.num_inliers == 14);
    CHECK(lFwd.confidence == doctest::Approx(fwd.confidence));
    REQUIRE(lFwd.matches.size() == 16);
    REQUIRE(lFwd.inliers_mask.size() == 16);
    CHECK(lFwd.matches[5].queryIdx == 5);
    CHECK(lFwd.matches[5].trainIdx == 15);
    CHECK(lFwd.inliers_mask[13] == 1);
    CHECK(lFwd.inliers_mask[15] == 0);
    REQUIRE(!lFwd.H.empty());
    CHECK(cv::norm(lFwd.H - fwd.H) < 1e-12);

    const auto& lRev = loaded.value.pairwiseMatches[1 * kN + 0];
    CHECK(lRev.src_img_idx == 1);
    CHECK(lRev.dst_img_idx == 0);
    CHECK(lRev.matches[5].queryIdx == 15);
    CHECK(lRev.matches[5].trainIdx == 5);
    CHECK(cv::norm(lRev.H - rev.H) < 1e-12);

    // Unpopulated slot stays empty.
    const auto& emptySlot = loaded.value.pairwiseMatches[0 * kN + 2];
    CHECK(emptySlot.src_img_idx == -1);
    CHECK(emptySlot.matches.empty());
    CHECK(emptySlot.H.empty());

    spherecam::removeDirectoryRecursive(dir.string());
}
