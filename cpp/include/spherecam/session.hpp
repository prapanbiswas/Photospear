#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "spherecam/util.hpp"

namespace spherecam {

struct Quaternion {
    double w = 1.0;
    double x = 0.0;
    double y = 0.0;
    double z = 0.0;
};

struct FrameNeighbor {
    int32_t id = 0;
    double overlap = 0.0;
};

struct SessionDevice {
    std::optional<std::string> manufacturer;
    std::optional<std::string> model;
    std::optional<int32_t> androidSdk;
};

struct SessionCamera {
    std::string cameraId = "0";
    int32_t sensorOrientation = 90;
    int32_t imageWidth = 0;
    int32_t imageHeight = 0;
    double fxPx = 0.0;
    double fyPx = 0.0;
    double cxPx = 0.0;
    double cyPx = 0.0;
    std::string intrinsicsSource = "ASSUMED_FOV";
    std::optional<double> hfovDeg;
    std::optional<double> vfovDeg;
};

struct SessionImu {
    std::string sensorType = "GAME_ROTATION_VECTOR";
    std::string worldFrame = "GAME";
    bool gyroTrustworthy = true;
};

struct SessionCapture {
    bool hdr = false;
    std::optional<double> portraitHFovDeg;
    std::optional<double> portraitVFovDeg;
    std::optional<double> startHeadingDeg;
};

struct SessionFrame {
    int32_t id = 0;
    std::string file;
    std::vector<std::string> exposureFiles;
    Quaternion quat;
    int64_t exposureTimeNs = 0;
    int32_t iso = 0;
    std::vector<FrameNeighbor> neighbors;
};

struct SessionData {
    int32_t schemaVersion = 1;
    std::string sessionId;
    std::string status;
    SessionDevice device;
    SessionCamera camera;
    SessionImu imu;
    SessionCapture capture;
    std::vector<SessionFrame> frames;
};

// Parses and validates CONTRACT `session_json` from a JSON string.
// When verifyFilesExist is true, verifies every frame JPEG exists under sessionDir.
Result<SessionData> parseSessionJson(
    const std::string& jsonStr,
    const std::string& sessionDir,
    bool verifyFilesExist = true
);

// Loads <sessionDir>/session.json and runs parseSessionJson().
Result<SessionData> loadSession(
    const std::string& sessionDir,
    bool verifyFilesExist = true
);

}  // namespace spherecam
