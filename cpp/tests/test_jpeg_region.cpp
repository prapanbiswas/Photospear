#include <doctest/doctest.h>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

#include "spherecam/jpeg_region.hpp"
#include "spherecam/util.hpp"

namespace {

cv::Mat makeRichTestImage(int32_t w, int32_t h) {
    cv::Mat img(h, w, CV_8UC3);
    for (int32_t y = 0; y < h; ++y) {
        for (int32_t x = 0; x < w; ++x) {
            const double fx = static_cast<double>(x) / static_cast<double>(std::max(1, w - 1));
            const double fy = static_cast<double>(y) / static_cast<double>(std::max(1, h - 1));
            const uint8_t b = static_cast<uint8_t>(std::clamp(
                40.0 + 180.0 * fx + 25.0 * std::sin(0.05 * x) * std::cos(0.04 * y), 0.0, 255.0));
            const uint8_t g = static_cast<uint8_t>(std::clamp(
                50.0 + 170.0 * fy + 25.0 * std::cos(0.03 * x + 0.06 * y), 0.0, 255.0));
            const uint8_t r = static_cast<uint8_t>(std::clamp(
                200.0 - 140.0 * fx * fy + 30.0 * std::sin(0.07 * y), 0.0, 255.0));
            img.at<cv::Vec3b>(y, x) = cv::Vec3b(b, g, r);
        }
    }
    // High-contrast crisp rectangle & circle to stress chroma upsampling across MCU boundaries.
    cv::rectangle(img, cv::Rect(w / 4, h / 4, w / 3, h / 3), cv::Scalar(30, 210, 240), -1);
    cv::circle(img, cv::Point(w / 2, h / 2), std::min(w, h) / 6, cv::Scalar(235, 45, 50), -1);
    return img;
}

int32_t maxChannelAbsDiff(const cv::Mat& a, const cv::Mat& b) {
    REQUIRE(a.size() == b.size());
    REQUIRE(a.type() == CV_8UC3);
    REQUIRE(b.type() == CV_8UC3);
    cv::Mat diff;
    cv::absdiff(a, b, diff);
    double maxVal = 0.0;
    cv::minMaxLoc(diff.reshape(1), nullptr, &maxVal);
    return static_cast<int32_t>(std::llround(maxVal));
}

}  // namespace

TEST_CASE("chooseScaleDenom selects expected denominators for 4000x3000 66-deg frame") {
    const int32_t d4096 = spherecam::chooseScaleDenom(4096, 4000, 66.0);
    const int32_t d6144 = spherecam::chooseScaleDenom(6144, 4000, 66.0);
    const int32_t d8192 = spherecam::chooseScaleDenom(8192, 4000, 66.0);
    const int32_t d12288 = spherecam::chooseScaleDenom(12288, 4000, 66.0);

    MESSAGE("chooseScaleDenom(4000px, 66deg): 4096->1/" << d4096
            << ", 6144->1/" << d6144
            << ", 8192->1/" << d8192
            << ", 12288->1/" << d12288);

    CHECK(d4096 == 4);
    CHECK(d6144 == 2);
    CHECK(d8192 == 2);
    CHECK(d12288 == 1);

    // computeHFovDeg sanity check.
    const double hfov = spherecam::computeHFovDeg(4000, 3080.0);
    CHECK(hfov == doctest::Approx(65.98).epsilon(0.2));
}

TEST_CASE("decodeRegion matches full decode crop across scales 1/2/4/8 and non-MCU rects") {
    const auto tmpDir = std::filesystem::temp_directory_path() / "spherecam_test_jpeg_region";
    spherecam::removeDirectoryRecursive(tmpDir.string());
    REQUIRE(spherecam::ensureDirectory(tmpDir.string()).ok);

    const std::string jpgPath = (tmpDir / "sample.jpg").string();
    const cv::Mat src = makeRichTestImage(640, 480);
    REQUIRE(cv::imwrite(jpgPath, src, {cv::IMWRITE_JPEG_QUALITY, 95}));

    const cv::Mat fullCv = cv::imread(jpgPath, cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION);
    REQUIRE(fullCv.size() == cv::Size(640, 480));

    // Scale 1: test regions misaligned to 16px MCU boundaries, corners, and edges.
    const std::vector<cv::Rect> rois = {
        cv::Rect(19, 23, 187, 139),
        cv::Rect(0, 0, 123, 97),
        cv::Rect(487, 341, 153, 139),
        cv::Rect(157, 113, 301, 211),
    };
    for (const cv::Rect& r : rois) {
        const auto dec = spherecam::decodeRegion(jpgPath, r, 1);
        REQUIRE(dec.ok);
        CHECK(dec.value.size() == r.size());
        CHECK(maxChannelAbsDiff(dec.value, fullCv(r)) <= 1);
    }

    // Odd-dimension JPEG with 4:2:0 chroma subsampling (OpenCV imwrite default).
    const std::string oddPath = (tmpDir / "odd.jpg").string();
    const cv::Mat oddSrc = makeRichTestImage(613, 451);
    REQUIRE(cv::imwrite(oddPath, oddSrc, {cv::IMWRITE_JPEG_QUALITY, 94}));
    const cv::Mat oddFull = cv::imread(oddPath, cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION);
    const cv::Rect oddRoi(311, 221, 302, 230);
    const auto oddDec = spherecam::decodeRegion(oddPath, oddRoi, 1);
    REQUIRE(oddDec.ok);
    CHECK(maxChannelAbsDiff(oddDec.value, oddFull(oddRoi)) <= 1);

    // Reduced scales 2, 4, 8: compare region decode against full-frame reduced decode.
    struct ScalePair {
        int32_t denom;
        int cvFlag;
    };
    const std::vector<ScalePair> scaleTests = {
        {2, cv::IMREAD_REDUCED_COLOR_2},
        {4, cv::IMREAD_REDUCED_COLOR_4},
        {8, cv::IMREAD_REDUCED_COLOR_8},
    };
    for (const ScalePair& sp : scaleTests) {
        const cv::Rect testRect(103, 79, 321, 253);
        const auto fullMeta = spherecam::decodeRegionWithMeta(jpgPath, cv::Rect(0, 0, 640, 480), sp.denom);
        const auto subMeta = spherecam::decodeRegionWithMeta(jpgPath, testRect, sp.denom);
        REQUIRE(fullMeta.ok);
        REQUIRE(subMeta.ok);

        const cv::Mat fullCrop = fullMeta.value.bgr8(subMeta.value.scaledRect);
        const int32_t diffVsFullTurbo = maxChannelAbsDiff(subMeta.value.bgr8, fullCrop);
        CHECK(diffVsFullTurbo <= 2);

        const cv::Mat cvReduced = cv::imread(jpgPath, sp.cvFlag | cv::IMREAD_IGNORE_ORIENTATION);
        REQUIRE(cvReduced.size() == subMeta.value.scaledFullSize);
        const int32_t diffVsCvReduced = maxChannelAbsDiff(
            subMeta.value.bgr8, cvReduced(subMeta.value.scaledRect)
        );
        CHECK(diffVsCvReduced <= 2);
    }

    spherecam::removeDirectoryRecursive(tmpDir.string());
}

TEST_CASE("decodeRegion handles corrupt files, truncated files, and invalid args cleanly") {
    const auto tmpDir = std::filesystem::temp_directory_path() / "spherecam_test_jpeg_errors";
    spherecam::removeDirectoryRecursive(tmpDir.string());
    REQUIRE(spherecam::ensureDirectory(tmpDir.string()).ok);

    // 1. Missing file -> IO_ERROR
    const auto missRes = spherecam::decodeRegion((tmpDir / "does_not_exist.jpg").string(), cv::Rect(0, 0, 64, 64), 1);
    CHECK(!missRes.ok);
    CHECK(missRes.errorCode == spherecam::StitchErrorCode::IO_ERROR);

    // 2. Non-JPEG text file -> IO_ERROR
    const std::string textPath = (tmpDir / "not_a_jpeg.jpg").string();
    REQUIRE(spherecam::writeFileAtomic(textPath, "hello not a jpeg").ok);
    const auto textRes = spherecam::decodeRegion(textPath, cv::Rect(0, 0, 64, 64), 1);
    CHECK(!textRes.ok);
    CHECK(textRes.errorCode == spherecam::StitchErrorCode::IO_ERROR);

    // 3. Truncated JPEG -> IO_ERROR
    const std::string truncPath = (tmpDir / "truncated.jpg").string();
    const cv::Mat img = makeRichTestImage(256, 256);
    std::vector<uint8_t> encoded;
    REQUIRE(cv::imencode(".jpg", img, encoded, {cv::IMWRITE_JPEG_QUALITY, 90}));
    REQUIRE(encoded.size() > 200);
    const std::string half(reinterpret_cast<const char*>(encoded.data()), encoded.size() / 2);
    REQUIRE(spherecam::writeFileAtomic(truncPath, half).ok);
    const auto truncRes = spherecam::decodeRegion(truncPath, cv::Rect(0, 0, 256, 256), 1);
    CHECK(!truncRes.ok);
    CHECK(truncRes.errorCode == spherecam::StitchErrorCode::IO_ERROR);

    // 4. Invalid scaleDenom & empty rect -> INVALID_REQUEST
    const std::string validPath = (tmpDir / "valid.jpg").string();
    REQUIRE(cv::imwrite(validPath, img));
    const auto badScale = spherecam::decodeRegion(validPath, cv::Rect(0, 0, 64, 64), 3);
    CHECK(!badScale.ok);
    CHECK(badScale.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);

    const auto emptyRect = spherecam::decodeRegion(validPath, cv::Rect(0, 0, 0, 64), 1);
    CHECK(!emptyRect.ok);
    CHECK(emptyRect.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);

    spherecam::removeDirectoryRecursive(tmpDir.string());
}
