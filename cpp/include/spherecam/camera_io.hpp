#pragma once

#include <opencv2/core.hpp>
#include <opencv2/stitching/detail/camera.hpp>

#include <cstdint>
#include <string>
#include <vector>

#include "spherecam/util.hpp"

namespace spherecam {

inline constexpr int32_t kCamerasSchemaVersion = 1;

// Per-camera refined orientation in the leveled, frame-0-centered CV world.
// R maps camera pixel rays (x right, y down, z forward) into CV world V (x right, y down, z forward).
struct AlignedCamera {
    int32_t id = 0;
    cv::Matx33d R = cv::Matx33d::eye();
    std::string source = "IMU";
    double residualPx = 0.0;
};

// Complete work/cameras.json payload consumed by stages 5-6 (seams & blending).
// focalFull/ppxFull/ppyFull are full-resolution sensor pixels; focalWork corresponds to workScale.
struct AlignedCamerasFile {
    int32_t schemaVersion = kCamerasSchemaVersion;
    double workScale = 1.0;
    double focalWork = 0.0;
    double focalFull = 0.0;
    double aspect = 1.0;
    double ppxFull = 0.0;
    double ppyFull = 0.0;
    double yawOffsetDeg = 0.0;
    std::vector<AlignedCamera> cameras;
    std::vector<std::string> warnings;

    // Builds CV_32F-backed cv::detail::CameraParams scaled for any warp/seam/blend scale
    // relative to the full sensor resolution (focal = focalFull * targetScale).
    cv::detail::CameraParams cameraParamAt(std::size_t index, double targetScale) const;
    std::vector<cv::detail::CameraParams> cameraParamsAt(double targetScale) const;
};

// Returns <workDir>/cameras.json.
std::string camerasFilePath(const std::string& workDir);

// Atomically writes work/cameras.json via TempFileGuard + fsync + rename.
Status saveCameras(const std::string& path, const AlignedCamerasFile& data);

// Loads and validates work/cameras.json cleanly.
Result<AlignedCamerasFile> loadCameras(const std::string& path);

}  // namespace spherecam
