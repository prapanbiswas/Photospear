#include "spherecam/session.hpp"

#include <cmath>
#include <filesystem>
#include <nlohmann/json.hpp>

namespace spherecam {
namespace {

using json = nlohmann::json;

// Minimum schemaVersion and frame count required by CONTRACT session_json and Req 1.
constexpr int32_t kExpectedSessionSchemaVersion = 1;
constexpr size_t kMinSessionFrames = 3;

// Minimum squared quaternion norm accepted before normalization to avoid division by zero.
constexpr double kMinQuatNormSq = 1e-12;

bool isValidStatus(const std::string& status) {
    return status == "CAPTURING" || status == "CAPTURED" || status == "QUEUED" ||
           status == "STITCHING" || status == "DONE" || status == "FAILED" ||
           status == "CANCELLED";
}

bool isValidSensorOrientation(int32_t deg) {
    return deg == 0 || deg == 90 || deg == 180 || deg == 270;
}

bool isValidIntrinsicsSource(const std::string& src) {
    return src == "LENS_INTRINSIC_CALIBRATION" || src == "PHYSICAL_FOCAL_LENGTH" ||
           src == "ASSUMED_FOV";
}

bool isSafeRelativePath(const std::string& relPath) {
    if (relPath.empty() || relPath.front() == '/' || relPath.find('\0') != std::string::npos) {
        return false;
    }
    const std::filesystem::path p(relPath);
    if (p.is_absolute()) {
        return false;
    }
    for (const auto& part : p) {
        if (part == "..") {
            return false;
        }
    }
    return true;
}

bool readFinitePositiveDouble(const json& obj, const char* key, double& out, std::string& error) {
    const auto it = obj.find(key);
    if (it == obj.end()) {
        error = std::string("Missing required numeric field: ") + key;
        return false;
    }
    if (!it->is_number() || it->is_boolean()) {
        error = std::string("Field must be numeric: ") + key;
        return false;
    }
    const double v = it->get<double>();
    if (!std::isfinite(v) || v <= 0.0) {
        error = std::string("Field must be finite and > 0: ") + key;
        return false;
    }
    out = v;
    return true;
}

bool readOptionalFiniteDouble(
    const json& obj,
    const char* key,
    std::optional<double>& out,
    std::string& error
) {
    const auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) {
        out.reset();
        return true;
    }
    if (!it->is_number() || it->is_boolean()) {
        error = std::string("Optional field must be numeric or null: ") + key;
        return false;
    }
    const double v = it->get<double>();
    if (!std::isfinite(v)) {
        error = std::string("Optional field must be finite: ") + key;
        return false;
    }
    out = v;
    return true;
}

bool readStrictInt(const json& obj, const char* key, int64_t& out, std::string& error) {
    const auto it = obj.find(key);
    if (it == obj.end()) {
        error = std::string("Missing required integer field: ") + key;
        return false;
    }
    if (!it->is_number_integer() || it->is_boolean()) {
        error = std::string("Field must be integer: ") + key;
        return false;
    }
    out = it->get<int64_t>();
    return true;
}

bool readRequiredString(const json& obj, const char* key, std::string& out, std::string& error) {
    const auto it = obj.find(key);
    if (it == obj.end()) {
        error = std::string("Missing required string field: ") + key;
        return false;
    }
    if (!it->is_string()) {
        error = std::string("Field must be string: ") + key;
        return false;
    }
    out = it->get<std::string>();
    if (out.empty()) {
        error = std::string("Field must not be empty: ") + key;
        return false;
    }
    return true;
}

bool readOptionalString(
    const json& obj,
    const char* key,
    std::optional<std::string>& out,
    std::string& error
) {
    const auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) {
        out.reset();
        return true;
    }
    if (!it->is_string()) {
        error = std::string("Optional field must be string or null: ") + key;
        return false;
    }
    out = it->get<std::string>();
    return true;
}

bool parseCamera(const json& root, SessionCamera& cam, std::string& error) {
    const auto camIt = root.find("camera");
    if (camIt == root.end() || !camIt->is_object()) {
        error = "Missing or non-object required section: camera";
        return false;
    }
    const json& obj = *camIt;

    const auto idIt = obj.find("cameraId");
    if (idIt != obj.end() && !idIt->is_null()) {
        if (!idIt->is_string()) {
            error = "camera.cameraId must be string";
            return false;
        }
        cam.cameraId = idIt->get<std::string>();
    }

    int64_t orientRaw = 0;
    if (!readStrictInt(obj, "sensorOrientation", orientRaw, error)) {
        return false;
    }
    cam.sensorOrientation = static_cast<int32_t>(orientRaw);
    if (!isValidSensorOrientation(cam.sensorOrientation)) {
        error = "camera.sensorOrientation must be 0, 90, 180, or 270";
        return false;
    }

    int64_t widthRaw = 0;
    int64_t heightRaw = 0;
    if (!readStrictInt(obj, "imageWidth", widthRaw, error) ||
        !readStrictInt(obj, "imageHeight", heightRaw, error)) {
        return false;
    }
    if (widthRaw <= 0 || heightRaw <= 0) {
        error = "camera.imageWidth and imageHeight must be > 0";
        return false;
    }
    cam.imageWidth = static_cast<int32_t>(widthRaw);
    cam.imageHeight = static_cast<int32_t>(heightRaw);

    if (!readFinitePositiveDouble(obj, "fxPx", cam.fxPx, error) ||
        !readFinitePositiveDouble(obj, "fyPx", cam.fyPx, error) ||
        !readFinitePositiveDouble(obj, "cxPx", cam.cxPx, error) ||
        !readFinitePositiveDouble(obj, "cyPx", cam.cyPx, error)) {
        return false;
    }

    const auto srcIt = obj.find("intrinsicsSource");
    if (srcIt != obj.end() && !srcIt->is_null()) {
        if (!srcIt->is_string()) {
            error = "camera.intrinsicsSource must be string";
            return false;
        }
        cam.intrinsicsSource = srcIt->get<std::string>();
        if (!isValidIntrinsicsSource(cam.intrinsicsSource)) {
            error = "Unknown camera.intrinsicsSource: " + cam.intrinsicsSource;
            return false;
        }
    }

    if (!readOptionalFiniteDouble(obj, "hfovDeg", cam.hfovDeg, error) ||
        !readOptionalFiniteDouble(obj, "vfovDeg", cam.vfovDeg, error)) {
        return false;
    }
    if ((cam.hfovDeg.has_value() && *cam.hfovDeg <= 0.0) ||
        (cam.vfovDeg.has_value() && *cam.vfovDeg <= 0.0)) {
        error = "camera hfovDeg/vfovDeg must be > 0 when present";
        return false;
    }
    return true;
}

bool parseQuaternion(const json& frameObj, Quaternion& q, std::string& error) {
    const auto qIt = frameObj.find("quat");
    if (qIt == frameObj.end() || !qIt->is_object()) {
        error = "Missing or non-object frame.quat";
        return false;
    }
    const json& qObj = *qIt;

    auto readComp = [&](const char* name, double& val) -> bool {
        const auto it = qObj.find(name);
        if (it == qObj.end() || !it->is_number() || it->is_boolean()) {
            error = std::string("Invalid or missing quat component: ") + name;
            return false;
        }
        val = it->get<double>();
        if (!std::isfinite(val)) {
            error = std::string("Non-finite quat component: ") + name;
            return false;
        }
        return true;
    };

    if (!readComp("w", q.w) || !readComp("x", q.x) || !readComp("y", q.y) || !readComp("z", q.z)) {
        return false;
    }

    const double normSq = q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z;
    if (!std::isfinite(normSq) || normSq < kMinQuatNormSq) {
        error = "Quaternion norm is zero or degenerate";
        return false;
    }
    const double invNorm = 1.0 / std::sqrt(normSq);
    q.w *= invNorm;
    q.x *= invNorm;
    q.y *= invNorm;
    q.z *= invNorm;
    return true;
}

}  // namespace

Result<SessionData> parseSessionJson(
    const std::string& jsonStr,
    const std::string& sessionDir,
    bool verifyFilesExist
) {
    if (jsonStr.empty()) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "session.json is empty");
    }

    json root;
    try {
        root = json::parse(jsonStr);
    } catch (const json::parse_error& err) {
        return Result<SessionData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            std::string("Malformed session.json: ") + err.what()
        );
    }

    if (!root.is_object()) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "session.json root must be an object");
    }

    SessionData out;
    std::string error;

    int64_t schemaVer = 0;
    if (!readStrictInt(root, "schemaVersion", schemaVer, error)) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }
    if (schemaVer != kExpectedSessionSchemaVersion) {
        return Result<SessionData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Unsupported session schemaVersion: " + std::to_string(schemaVer)
        );
    }
    out.schemaVersion = static_cast<int32_t>(schemaVer);

    if (!readRequiredString(root, "sessionId", out.sessionId, error)) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }
    if (!readRequiredString(root, "status", out.status, error)) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }
    if (!isValidStatus(out.status)) {
        return Result<SessionData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid session status: " + out.status
        );
    }

    const auto devIt = root.find("device");
    if (devIt != root.end() && !devIt->is_null()) {
        if (!devIt->is_object()) {
            return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "device must be object or null");
        }
        if (!readOptionalString(*devIt, "manufacturer", out.device.manufacturer, error) ||
            !readOptionalString(*devIt, "model", out.device.model, error)) {
            return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
        }
        const auto sdkIt = devIt->find("androidSdk");
        if (sdkIt != devIt->end() && !sdkIt->is_null()) {
            if (!sdkIt->is_number_integer() || sdkIt->is_boolean()) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "device.androidSdk must be integer");
            }
            out.device.androidSdk = sdkIt->get<int32_t>();
        }
    }

    if (!parseCamera(root, out.camera, error)) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }

    const auto imuIt = root.find("imu");
    if (imuIt != root.end() && !imuIt->is_null()) {
        if (!imuIt->is_object()) {
            return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "imu must be object or null");
        }
        if (const auto stIt = imuIt->find("sensorType"); stIt != imuIt->end() && !stIt->is_null()) {
            if (!stIt->is_string()) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "imu.sensorType must be string");
            }
            out.imu.sensorType = stIt->get<std::string>();
        }
        if (const auto wfIt = imuIt->find("worldFrame"); wfIt != imuIt->end() && !wfIt->is_null()) {
            if (!wfIt->is_string()) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "imu.worldFrame must be string");
            }
            out.imu.worldFrame = wfIt->get<std::string>();
            if (out.imu.worldFrame != "GAME" && out.imu.worldFrame != "ENU") {
                return Result<SessionData>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Invalid imu.worldFrame: " + out.imu.worldFrame
                );
            }
        }
        if (const auto gtIt = imuIt->find("gyroTrustworthy"); gtIt != imuIt->end() && !gtIt->is_null()) {
            if (!gtIt->is_boolean()) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "imu.gyroTrustworthy must be boolean");
            }
            out.imu.gyroTrustworthy = gtIt->get<bool>();
        }
    }

    const auto capIt = root.find("capture");
    if (capIt != root.end() && !capIt->is_null()) {
        if (!capIt->is_object()) {
            return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "capture must be object or null");
        }
        if (const auto hdrIt = capIt->find("hdr"); hdrIt != capIt->end() && !hdrIt->is_null()) {
            if (!hdrIt->is_boolean()) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "capture.hdr must be boolean");
            }
            out.capture.hdr = hdrIt->get<bool>();
        }
        if (!readOptionalFiniteDouble(*capIt, "portraitHFovDeg", out.capture.portraitHFovDeg, error) ||
            !readOptionalFiniteDouble(*capIt, "portraitVFovDeg", out.capture.portraitVFovDeg, error) ||
            !readOptionalFiniteDouble(*capIt, "startHeadingDeg", out.capture.startHeadingDeg, error)) {
            return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
        }
    }

    const auto framesIt = root.find("frames");
    if (framesIt == root.end() || !framesIt->is_array()) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "Missing or non-array frames field");
    }
    if (framesIt->size() < kMinSessionFrames) {
        return Result<SessionData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Session must have at least 3 frames, got " + std::to_string(framesIt->size())
        );
    }

    const size_t nFrames = framesIt->size();
    out.frames.reserve(nFrames);

    for (size_t idx = 0; idx < nFrames; ++idx) {
        const json& fObj = (*framesIt)[idx];
        if (!fObj.is_object()) {
            return Result<SessionData>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Frame entry at index " + std::to_string(idx) + " is not an object"
            );
        }

        SessionFrame frame;
        int64_t idRaw = -1;
        if (!readStrictInt(fObj, "id", idRaw, error)) {
            return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
        }
        if (idRaw != static_cast<int64_t>(idx)) {
            return Result<SessionData>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Frame id " + std::to_string(idRaw) + " does not match array index " + std::to_string(idx)
            );
        }
        frame.id = static_cast<int32_t>(idRaw);

        if (!readRequiredString(fObj, "file", frame.file, error)) {
            return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
        }
        if (!isSafeRelativePath(frame.file)) {
            return Result<SessionData>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Frame file must be a safe relative path inside sessionDir: " + frame.file
            );
        }

        if (verifyFilesExist) {
            const std::filesystem::path fullPath = std::filesystem::path(sessionDir) / frame.file;
            std::error_code ec;
            if (!std::filesystem::is_regular_file(fullPath, ec) || ec) {
                return Result<SessionData>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Frame file does not exist: " + fullPath.string()
                );
            }
        }

        if (const auto expIt = fObj.find("exposureFiles"); expIt != fObj.end() && !expIt->is_null()) {
            if (!expIt->is_array()) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "frame.exposureFiles must be array or null");
            }
            for (const auto& entry : *expIt) {
                if (!entry.is_string()) {
                    return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "exposureFiles entry must be string");
                }
                const std::string relExp = entry.get<std::string>();
                if (!isSafeRelativePath(relExp)) {
                    return Result<SessionData>::failure(
                        StitchErrorCode::INVALID_REQUEST,
                        "exposureFiles entry must be a safe relative path: " + relExp
                    );
                }
                if (verifyFilesExist && out.capture.hdr) {
                    const std::filesystem::path expPath = std::filesystem::path(sessionDir) / relExp;
                    std::error_code ec;
                    if (!std::filesystem::is_regular_file(expPath, ec) || ec) {
                        return Result<SessionData>::failure(
                            StitchErrorCode::INVALID_REQUEST,
                            "HDR exposure file does not exist: " + expPath.string()
                        );
                    }
                }
                frame.exposureFiles.push_back(relExp);
            }
        }

        if (!parseQuaternion(fObj, frame.quat, error)) {
            return Result<SessionData>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Frame " + std::to_string(idx) + ": " + error
            );
        }

        if (const auto etIt = fObj.find("exposureTimeNs"); etIt != fObj.end() && !etIt->is_null()) {
            if (!etIt->is_number_integer() || etIt->is_boolean() || etIt->get<int64_t>() < 0) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "frame.exposureTimeNs must be >= 0 integer");
            }
            frame.exposureTimeNs = etIt->get<int64_t>();
        }
        if (const auto isoIt = fObj.find("iso"); isoIt != fObj.end() && !isoIt->is_null()) {
            if (!isoIt->is_number_integer() || isoIt->is_boolean() || isoIt->get<int64_t>() < 0) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "frame.iso must be >= 0 integer");
            }
            frame.iso = isoIt->get<int32_t>();
        }

        if (const auto nbIt = fObj.find("neighbors"); nbIt != fObj.end() && !nbIt->is_null()) {
            if (!nbIt->is_array()) {
                return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "frame.neighbors must be array");
            }
            for (const auto& nb : *nbIt) {
                if (!nb.is_object()) {
                    return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "neighbor entry must be object");
                }
                int64_t nbId = -1;
                if (!readStrictInt(nb, "id", nbId, error)) {
                    return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, error);
                }
                if (nbId < 0 || nbId >= static_cast<int64_t>(nFrames) || nbId == idRaw) {
                    return Result<SessionData>::failure(
                        StitchErrorCode::INVALID_REQUEST,
                        "Invalid neighbor id " + std::to_string(nbId) + " on frame " + std::to_string(idx)
                    );
                }
                const auto ovIt = nb.find("overlap");
                if (ovIt == nb.end() || !ovIt->is_number() || ovIt->is_boolean()) {
                    return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "neighbor.overlap must be numeric");
                }
                const double overlap = ovIt->get<double>();
                if (!std::isfinite(overlap) || overlap < 0.0 || overlap > 1.0) {
                    return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "neighbor.overlap out of [0, 1]");
                }
                frame.neighbors.push_back(FrameNeighbor{static_cast<int32_t>(nbId), overlap});
            }
        }

        out.frames.push_back(std::move(frame));
    }

    return Result<SessionData>::success(std::move(out));
}

Result<SessionData> loadSession(const std::string& sessionDir, bool verifyFilesExist) {
    if (sessionDir.empty()) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, "sessionDir is empty");
    }
    const std::filesystem::path sessionPath = std::filesystem::path(sessionDir) / "session.json";
    const Result<std::string> raw = readFileString(sessionPath.string());
    if (!raw.ok) {
        return Result<SessionData>::failure(StitchErrorCode::INVALID_REQUEST, raw.errorMessage);
    }
    return parseSessionJson(raw.value, sessionDir, verifyFilesExist);
}

}  // namespace spherecam
