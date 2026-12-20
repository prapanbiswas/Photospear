#include "spherecam/request.hpp"

#include <cmath>
#include <limits>
#include <nlohmann/json.hpp>

namespace spherecam {
namespace {

// CONTRACT `jni_api` schemaVersion pin.
constexpr int32_t kExpectedSchemaVersion = 1;

// Validation bounds required by Prompt 15 specification.
constexpr int32_t kMinCanvasWidth = 2048;
constexpr int32_t kMaxCanvasWidth = 12288;
constexpr int32_t kMinJpegQuality = 50;
constexpr int32_t kMaxJpegQuality = 100;
constexpr int32_t kMinMemoryBudgetMb = 128;
constexpr int32_t kMaxMemoryBudgetMb = 2048;
constexpr int32_t kMinDegradeLevel = 0;
constexpr int32_t kMaxDegradeLevel = 3;
constexpr int32_t kMinThreads = 1;
constexpr int32_t kMaxThreads = 64;

// Geographic coordinate bounds for optional EXIF GPS metadata (WGS84).
constexpr double kMinLatitudeDeg = -90.0;
constexpr double kMaxLatitudeDeg = 90.0;
constexpr double kMinLongitudeDeg = -180.0;
constexpr double kMaxLongitudeDeg = 180.0;

using json = nlohmann::json;

bool isValidStrictInt(const json& obj, const char* key, int64_t& outValue, std::string& error) {
    auto it = obj.find(key);
    if (it == obj.end()) {
        error = std::string("Missing required integer field: ") + key;
        return false;
    }
    if (!it->is_number_integer() || it->is_boolean()) {
        error = std::string("Field must be an integer: ") + key;
        return false;
    }
    outValue = it->get<int64_t>();
    return true;
}

bool isValidIntInRange(
    const json& obj,
    const char* key,
    int32_t minVal,
    int32_t maxVal,
    int32_t& outValue,
    std::string& error
) {
    int64_t raw = 0;
    if (!isValidStrictInt(obj, key, raw, error)) {
        return false;
    }
    if (raw < minVal || raw > maxVal) {
        error = std::string("Field out of range [") + std::to_string(minVal) + ", " +
                std::to_string(maxVal) + "]: " + key + " = " + std::to_string(raw);
        return false;
    }
    outValue = static_cast<int32_t>(raw);
    return true;
}

bool isNonEmptyString(const json& obj, const char* key, std::string& outValue, std::string& error) {
    auto it = obj.find(key);
    if (it == obj.end()) {
        error = std::string("Missing required string field: ") + key;
        return false;
    }
    if (!it->is_string()) {
        error = std::string("Field must be a string: ") + key;
        return false;
    }
    outValue = it->get<std::string>();
    if (outValue.empty()) {
        error = std::string("Field must not be empty: ") + key;
        return false;
    }
    if (outValue.find('\0') != std::string::npos) {
        error = std::string("Field contains NUL byte: ") + key;
        return false;
    }
    return true;
}

bool isAbsolutePathField(const json& obj, const char* key, std::string& outValue, std::string& error) {
    if (!isNonEmptyString(obj, key, outValue, error)) {
        return false;
    }
    if (outValue.front() != '/') {
        error = std::string("Path field must be an absolute path: ") + key;
        return false;
    }
    return true;
}

bool isStrictBool(const json& obj, const char* key, bool& outValue, std::string& error) {
    auto it = obj.find(key);
    if (it == obj.end()) {
        error = std::string("Missing required boolean field: ") + key;
        return false;
    }
    if (!it->is_boolean()) {
        error = std::string("Field must be a boolean: ") + key;
        return false;
    }
    outValue = it->get<bool>();
    return true;
}

bool readNullableString(
    const json& obj,
    const char* key,
    std::optional<std::string>& outValue,
    std::string& error
) {
    auto it = obj.find(key);
    if (it == obj.end() || it->is_null()) {
        outValue.reset();
        return true;
    }
    if (!it->is_string()) {
        error = std::string("Optional field must be a string or null: ") + key;
        return false;
    }
    outValue = it->get<std::string>();
    return true;
}

bool readFiniteDouble(const json& val, const char* key, double& outValue, std::string& error) {
    if (!val.is_number() || val.is_boolean()) {
        error = std::string("Field must be a number: ") + key;
        return false;
    }
    const double d = val.get<double>();
    if (!std::isfinite(d)) {
        error = std::string("Field must be finite: ") + key;
        return false;
    }
    outValue = d;
    return true;
}

bool parseExif(const json& root, StitchExif& outExif, std::string& error) {
    auto it = root.find("exif");
    if (it == root.end() || it->is_null()) {
        outExif = StitchExif{};
        return true;
    }
    if (!it->is_object()) {
        error = "Field must be an object: exif";
        return false;
    }

    const json& exifObj = *it;
    if (!readNullableString(exifObj, "make", outExif.make, error)) return false;
    if (!readNullableString(exifObj, "model", outExif.model, error)) return false;
    if (!readNullableString(exifObj, "dateTimeOriginal", outExif.dateTimeOriginal, error)) {
        return false;
    }

    auto gpsIt = exifObj.find("gps");
    if (gpsIt != exifObj.end() && !gpsIt->is_null()) {
        if (!gpsIt->is_object()) {
            error = "Field must be an object or null: exif.gps";
            return false;
        }
        const json& gpsObj = *gpsIt;
        auto latIt = gpsObj.find("lat");
        auto lonIt = gpsObj.find("lon");
        if (latIt == gpsObj.end() || lonIt == gpsObj.end()) {
            error = "exif.gps must contain lat and lon";
            return false;
        }
        StitchGps gps{};
        if (!readFiniteDouble(*latIt, "exif.gps.lat", gps.lat, error)) return false;
        if (!readFiniteDouble(*lonIt, "exif.gps.lon", gps.lon, error)) return false;
        if (gps.lat < kMinLatitudeDeg || gps.lat > kMaxLatitudeDeg) {
            error = "exif.gps.lat out of range [-90, 90]";
            return false;
        }
        if (gps.lon < kMinLongitudeDeg || gps.lon > kMaxLongitudeDeg) {
            error = "exif.gps.lon out of range [-180, 180]";
            return false;
        }
        auto altIt = gpsObj.find("altM");
        if (altIt != gpsObj.end() && !altIt->is_null()) {
            double alt = 0.0;
            if (!readFiniteDouble(*altIt, "exif.gps.altM", alt, error)) return false;
            gps.altM = alt;
        }
        outExif.gps = gps;
    }
    return true;
}

}  // namespace

Result<StitchRequest> parseRequest(const std::string& jsonStr) {
    if (jsonStr.empty()) {
        return Result<StitchRequest>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Request JSON is empty"
        );
    }

    json root;
    try {
        root = json::parse(jsonStr);
    } catch (const json::parse_error& err) {
        return Result<StitchRequest>::failure(
            StitchErrorCode::INVALID_REQUEST,
            std::string("Malformed request JSON: ") + err.what()
        );
    }

    if (!root.is_object()) {
        return Result<StitchRequest>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Request JSON root must be an object"
        );
    }

    std::string error;
    StitchRequest req{};

    int64_t schemaVersionRaw = 0;
    if (!isValidStrictInt(root, "schemaVersion", schemaVersionRaw, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }
    if (schemaVersionRaw != kExpectedSchemaVersion) {
        return Result<StitchRequest>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Unsupported schemaVersion: " + std::to_string(schemaVersionRaw)
        );
    }
    req.schemaVersion = static_cast<int32_t>(schemaVersionRaw);

    if (!isAbsolutePathField(root, "sessionDir", req.sessionDir, error) ||
        !isAbsolutePathField(root, "outputJpegPath", req.outputJpegPath, error) ||
        !isAbsolutePathField(root, "viewerProxyPath", req.viewerProxyPath, error) ||
        !isAbsolutePathField(root, "thumbPath", req.thumbPath, error) ||
        !isAbsolutePathField(root, "reportPath", req.reportPath, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }

    if (!isValidIntInRange(root, "canvasWidth", kMinCanvasWidth, kMaxCanvasWidth, req.canvasWidth, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }
    if (req.canvasWidth % 2 != 0) {
        return Result<StitchRequest>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "canvasWidth must be even, got " + std::to_string(req.canvasWidth)
        );
    }
    req.canvasHeight = req.canvasWidth / 2;

    if (!isValidIntInRange(root, "jpegQuality", kMinJpegQuality, kMaxJpegQuality, req.jpegQuality, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }

    if (!isNonEmptyString(root, "featureType", req.featureType, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }
    if (req.featureType != "SIFT" && req.featureType != "AKAZE") {
        return Result<StitchRequest>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Unsupported featureType (expected SIFT or AKAZE): " + req.featureType
        );
    }

    if (!isValidIntInRange(
            root, "memoryBudgetMb", kMinMemoryBudgetMb, kMaxMemoryBudgetMb, req.memoryBudgetMb, error) ||
        !isValidIntInRange(root, "maxThreads", kMinThreads, kMaxThreads, req.maxThreads, error) ||
        !isValidIntInRange(root, "degradeLevel", kMinDegradeLevel, kMaxDegradeLevel, req.degradeLevel, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }

    if (!isStrictBool(root, "hdrFusion", req.hdrFusion, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }

    if (!isNonEmptyString(root, "software", req.software, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }

    if (!parseExif(root, req.exif, error)) {
        return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
    }

    auto poseIt = root.find("poseHeadingDeg");
    if (poseIt != root.end() && !poseIt->is_null()) {
        double heading = 0.0;
        if (!readFiniteDouble(*poseIt, "poseHeadingDeg", heading, error)) {
            return Result<StitchRequest>::failure(StitchErrorCode::INVALID_REQUEST, error);
        }
        req.poseHeadingDeg = heading;
    }

    return Result<StitchRequest>::success(std::move(req));
}

}  // namespace spherecam
