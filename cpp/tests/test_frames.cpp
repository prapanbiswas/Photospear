#include <doctest/doctest.h>

#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include <jpeglib.h>

#include "spherecam/frames.hpp"
#include "spherecam/util.hpp"

namespace {

bool writeTestJpeg(
    const std::string& path,
    int width,
    int height,
    bool progressive,
    bool withMetadata
) {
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
    jpeg_set_quality(&cinfo, 90, TRUE);
    if (progressive) {
        jpeg_simple_progression(&cinfo);
    }

    jpeg_start_compress(&cinfo, TRUE);
    if (withMetadata) {
        const char* exifPayload = "Exif\0\0DummyTestPayloadForApp1";
        jpeg_write_marker(&cinfo, JPEG_APP0 + 1,
                          reinterpret_cast<const JOCTET*>(exifPayload), 28);
        const char* commentPayload = "SphereCamTestComment";
        jpeg_write_marker(&cinfo, JPEG_COM,
                          reinterpret_cast<const JOCTET*>(commentPayload),
                          static_cast<unsigned int>(std::strlen(commentPayload)));
    }

    std::vector<unsigned char> row(static_cast<std::size_t>(width) * 3U, 0);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            row[static_cast<std::size_t>(x) * 3U + 0] = static_cast<unsigned char>((x + y) & 0xFF);
            row[static_cast<std::size_t>(x) * 3U + 1] = static_cast<unsigned char>((x * 2) & 0xFF);
            row[static_cast<std::size_t>(x) * 3U + 2] = static_cast<unsigned char>((y * 2) & 0xFF);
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

TEST_CASE("jpegSize reads baseline and progressive SOF headers across APPn/COM segments") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_frames";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const std::string baselinePath = (dir / "baseline.jpg").string();
    const std::string progPath = (dir / "progressive.jpg").string();
    REQUIRE(writeTestJpeg(baselinePath, 640, 480, false, true));
    REQUIRE(writeTestJpeg(progPath, 321, 243, true, true));

    const auto bRes = spherecam::jpegSize(baselinePath);
    REQUIRE(bRes.ok);
    CHECK(bRes.value.width == 640);
    CHECK(bRes.value.height == 480);

    const auto pRes = spherecam::jpegSize(progPath);
    REQUIRE(pRes.ok);
    CHECK(pRes.value.width == 321);
    CHECK(pRes.value.height == 243);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("jpegSize rejects non-JPEG and truncated files cleanly") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_frames_err";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    const std::string notJpeg = (dir / "fake.jpg").string();
    {
        std::ofstream ofs(notJpeg, std::ios::binary);
        ofs << "\x89PNG\r\n\x1a\nhello";
    }
    const auto nonJpegRes = spherecam::jpegSize(notJpeg);
    CHECK_FALSE(nonJpegRes.ok);
    CHECK(nonJpegRes.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);

    const std::string truncated = (dir / "trunc.jpg").string();
    {
        std::ofstream ofs(truncated, std::ios::binary);
        // SOI followed by APP1 claiming 20 bytes, then cut off after 4 bytes.
        const unsigned char bytes[] = {0xFF, 0xD8, 0xFF, 0xE1, 0x00, 0x14, 'E', 'x', 'i', 'f'};
        ofs.write(reinterpret_cast<const char*>(bytes), sizeof(bytes));
    }
    const auto truncRes = spherecam::jpegSize(truncated);
    CHECK_FALSE(truncRes.ok);
    CHECK(truncRes.errorCode == spherecam::StitchErrorCode::INVALID_REQUEST);

    const auto missingRes = spherecam::jpegSize((dir / "does_not_exist.jpg").string());
    CHECK_FALSE(missingRes.ok);
    CHECK(missingRes.errorCode == spherecam::StitchErrorCode::IO_ERROR);

    spherecam::removeDirectoryRecursive(dir.string());
}

TEST_CASE("buildFrameInfos populates dimensions from JPEG headers") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_build_infos";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory((dir / "frames").string()).ok);

    spherecam::SessionData session;
    session.sessionId = "s_test";
    for (int i = 0; i < 3; ++i) {
        const std::string rel = "frames/f" + std::to_string(i) + ".jpg";
        REQUIRE(writeTestJpeg((dir / rel).string(), 160, 120, false, false));
        spherecam::SessionFrame sf;
        sf.id = i;
        sf.file = rel;
        sf.quat = {1.0, 0.0, 0.0, 0.0};
        session.frames.push_back(sf);
    }

    const auto infosRes = spherecam::buildFrameInfos(session, dir.string());
    REQUIRE(infosRes.ok);
    REQUIRE(infosRes.value.size() == 3);
    for (int i = 0; i < 3; ++i) {
        CHECK(infosRes.value[i].id == i);
        CHECK(infosRes.value[i].width == 160);
        CHECK(infosRes.value[i].height == 120);
    }

    spherecam::removeDirectoryRecursive(dir.string());
}
