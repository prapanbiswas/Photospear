#include <doctest/doctest.h>

#include <cstdio>
#include <filesystem>
#include <string>
#include <vector>

#include <jpeglib.h>

#include "spherecam/image_io.hpp"
#include "spherecam/util.hpp"

namespace {

bool writeGradientJpeg(const std::string& path, int width, int height) {
    FILE* fp = std::fopen(path.c_str(), "wb");
    if (fp == nullptr) {
        return false;
    }

    jpeg_compress_struct cinfo{};
    jpeg_error_mgr jerr{};
    cinfo.err = jpeg_std_error(&jerr);
    jpeg_create_compress(&cinfo);
    jpeg_stdio_dest(&cinfo, fp);

    cinfo.image_width = static_cast<JDIMENSION>(width);
    cinfo.image_height = static_cast<JDIMENSION>(height);
    cinfo.input_components = 3;
    cinfo.in_color_space = JCS_RGB;
    jpeg_set_defaults(&cinfo);
    jpeg_set_quality(&cinfo, 95, TRUE);
    jpeg_start_compress(&cinfo, TRUE);

    std::vector<unsigned char> row(static_cast<std::size_t>(width) * 3U, 0);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            row[static_cast<std::size_t>(x) * 3U + 0] = static_cast<unsigned char>((x * 255) / width);
            row[static_cast<std::size_t>(x) * 3U + 1] = static_cast<unsigned char>((y * 255) / height);
            row[static_cast<std::size_t>(x) * 3U + 2] = 64;
        }
        JSAMPROW rowPtr = row.data();
        jpeg_write_scanlines(&cinfo, &rowPtr, 1);
    }

    jpeg_finish_compress(&cinfo);
    jpeg_destroy_compress(&cinfo);
    std::fclose(fp);
    return true;
}

}  // namespace

TEST_CASE("chooseJpegReduceDenominator picks largest valid OpenCV reduction factor") {
    CHECK(spherecam::chooseJpegReduceDenominator(1.0) == 1);
    CHECK(spherecam::chooseJpegReduceDenominator(0.75) == 1);
    CHECK(spherecam::chooseJpegReduceDenominator(0.5) == 2);
    CHECK(spherecam::chooseJpegReduceDenominator(0.35) == 2);
    CHECK(spherecam::chooseJpegReduceDenominator(0.25) == 4);
    CHECK(spherecam::chooseJpegReduceDenominator(0.15) == 4);
    CHECK(spherecam::chooseJpegReduceDenominator(0.125) == 8);
    CHECK(spherecam::chooseJpegReduceDenominator(0.05) == 8);
}

TEST_CASE("loadForWork and loadCrop enforce one live output image and release intermediates") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_image_io";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const std::string jpegPath = (dir / "frame_800x600.jpg").string();
    REQUIRE(writeGradientJpeg(jpegPath, 800, 600));

    spherecam::CountingMatAllocator counter;
    {
        spherecam::ScopedMatAllocator scope(counter);

        // 800x600 = 0.48 MP; target 0.12 MP -> exact 1/2 linear scale (400x300) using REDUCED_COLOR_2 directly!
        {
            counter.resetPeaks();
            const auto work = spherecam::loadForWork(jpegPath, 0.12);
            REQUIRE(work.ok);
            CHECK(work.value.fullWidth == 800);
            CHECK(work.value.fullHeight == 600);
            CHECK(work.value.bgr8.cols == 400);
            CHECK(work.value.bgr8.rows == 300);
            CHECK(work.value.bgr8.type() == CV_8UC3);
            CHECK(work.value.scale == doctest::Approx(0.5).epsilon(1e-3));

            const auto st = counter.stats();
            CHECK(st.liveBuffers == 1);
            CHECK(st.peakBuffers <= 2);
        }
        CHECK(counter.stats().liveBuffers == 0);
        CHECK(counter.stats().liveBytes == 0);

        // Non-exact target 0.08 MP -> resizes cleanly and still releases intermediate before return.
        {
            counter.resetPeaks();
            const auto work2 = spherecam::loadForWork(jpegPath, 0.08);
            REQUIRE(work2.ok);
            CHECK(work2.value.bgr8.cols < 400);
            CHECK(work2.value.bgr8.rows < 300);
            CHECK(counter.stats().liveBuffers == 1);
        }
        CHECK(counter.stats().liveBuffers == 0);

        // loadCrop extracts only requested region and drops full decode buffer immediately.
        {
            counter.resetPeaks();
            const cv::Rect fullCrop(200, 150, 200, 120);
            const auto cropRes = spherecam::loadCrop(jpegPath, fullCrop, 0.5);
            REQUIRE(cropRes.ok);
            CHECK(cropRes.value.cols == 100);
            CHECK(cropRes.value.rows == 60);
            CHECK(counter.stats().liveBuffers == 1);
            // Live bytes must equal just the small 100x60 BGR8 crop (not the decoded frame).
            CHECK(counter.stats().liveBytes <= 32768);
        }
        CHECK(counter.stats().liveBuffers == 0);
        CHECK(counter.stats().liveBytes == 0);
    }

    spherecam::removeDirectoryRecursive(dir.string());
}
