#include <doctest/doctest.h>

#include <filesystem>
#include <string>

#include <nlohmann/json.hpp>

#include "spherecam/camera_io.hpp"
#include "spherecam/kabsch.hpp"
#include "spherecam/util.hpp"

TEST_CASE("saveCameras / loadCameras round-trip and cameraParamsAt(scale) types") {
    const auto dir = std::filesystem::temp_directory_path() / "spherecam_test_camera_io";
    spherecam::removeDirectoryRecursive(dir.string());
    REQUIRE(spherecam::ensureDirectory(dir.string()).ok);

    spherecam::AlignedCamerasFile out;
    out.schemaVersion = spherecam::kCamerasSchemaVersion;
    out.workScale = 0.25;
    out.focalWork = 770.0;
    out.focalFull = 3080.0;
    out.aspect = 1.0;
    out.ppxFull = 2000.0;
    out.ppyFull = 1500.0;
    out.yawOffsetDeg = -14.25;
    out.warnings = {"TEST_WARNING"};

    out.cameras.push_back(spherecam::AlignedCamera{
        0,
        spherecam::rotationAboutCvYDeg(0.0),
        "BA",
        0.42
    });
    out.cameras.push_back(spherecam::AlignedCamera{
        1,
        spherecam::rotationAboutCvYDeg(35.0),
        "INTERP",
        0.0
    });
    out.cameras.push_back(spherecam::AlignedCamera{
        2,
        spherecam::rotationAboutCvYDeg(-40.0),
        "IMU",
        0.0
    });

    const std::string camPath = spherecam::camerasFilePath(dir.string());
    const spherecam::Status saveSt = spherecam::saveCameras(camPath, out);
    REQUIRE(saveSt.ok);
    REQUIRE(std::filesystem::exists(camPath));

    const auto loadedRes = spherecam::loadCameras(camPath);
    REQUIRE(loadedRes.ok);
    const spherecam::AlignedCamerasFile& in = loadedRes.value;
    CHECK(in.schemaVersion == spherecam::kCamerasSchemaVersion);
    CHECK(in.workScale == doctest::Approx(0.25));
    CHECK(in.focalWork == doctest::Approx(770.0));
    CHECK(in.focalFull == doctest::Approx(3080.0));
    CHECK(in.aspect == doctest::Approx(1.0));
    CHECK(in.ppxFull == doctest::Approx(2000.0));
    CHECK(in.ppyFull == doctest::Approx(1500.0));
    CHECK(in.yawOffsetDeg == doctest::Approx(-14.25));
    REQUIRE(in.warnings.size() == 1);
    CHECK(in.warnings[0] == "TEST_WARNING");

    REQUIRE(in.cameras.size() == 3);
    CHECK(in.cameras[0].id == 0);
    CHECK(in.cameras[0].source == "BA");
    CHECK(in.cameras[0].residualPx == doctest::Approx(0.42));
    CHECK(spherecam::rotationAngleDeg(in.cameras[0].R, out.cameras[0].R) < 1e-9);
    CHECK(in.cameras[1].source == "INTERP");
    CHECK(spherecam::rotationAngleDeg(in.cameras[1].R, out.cameras[1].R) < 1e-9);
    CHECK(in.cameras[2].source == "IMU");
    CHECK(spherecam::rotationAngleDeg(in.cameras[2].R, out.cameras[2].R) < 1e-9);

    // Check CV_32F R requirement and exact scale propagation in cameraParamsAt(scale).
    const std::vector<cv::detail::CameraParams> scaled = in.cameraParamsAt(0.5);
    REQUIRE(scaled.size() == 3);
    for (std::size_t i = 0; i < scaled.size(); ++i) {
        CHECK(scaled[i].R.type() == CV_32F);
        CHECK(scaled[i].R.rows == 3);
        CHECK(scaled[i].R.cols == 3);
        CHECK(scaled[i].focal == doctest::Approx(1540.0));
        CHECK(scaled[i].ppx == doctest::Approx(1000.0));
        CHECK(scaled[i].ppy == doctest::Approx(750.0));
        CHECK(scaled[i].aspect == doctest::Approx(1.0));
    }

    // Verify conventions key is persisted in the JSON file.
    const auto rawStr = spherecam::readFileString(camPath);
    REQUIRE(rawStr.ok);
    const nlohmann::json parsed = nlohmann::json::parse(rawStr.value);
    CHECK(parsed.contains("conventions"));

    // Invalid / missing path rejections.
    CHECK(!spherecam::loadCameras("").ok);
    CHECK(!spherecam::loadCameras((dir / "does_not_exist.json").string()).ok);
    REQUIRE(spherecam::writeFileAtomic((dir / "bad.json").string(), "{not valid").ok);
    CHECK(!spherecam::loadCameras((dir / "bad.json").string()).ok);

    spherecam::removeDirectoryRecursive(dir.string());
}
