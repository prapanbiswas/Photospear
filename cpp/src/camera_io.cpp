#include "spherecam/camera_io.hpp"

#include <nlohmann/json.hpp>

#include <cmath>
#include <filesystem>

#include "spherecam/kabsch.hpp"

namespace spherecam {
namespace {

constexpr std::size_t kMat3Size = 9;

// JSON indentation width for human-inspectable work/cameras.json output.
constexpr int kJsonIndentSpaces = 2;

const char* kCamerasConventionNote =
    "R is 3x3 row-major mapping camera rays (x right, y down, z forward) to leveled CV world V "
    "(x right, y down, z forward; frame 0 azimuth atan2(x,z)=0). "
    "focalFull/ppxFull/ppyFull are full sensor pixels; focalWork = focalFull * workScale.";

bool isFinitePositive(double v) noexcept {
    return std::isfinite(v) && v > 0.0;
}

bool isValidSourceLabel(const std::string& s) noexcept {
    return s == "BA" || s == "INTERP" || s == "IMU";
}

}  // namespace

cv::detail::CameraParams AlignedCamerasFile::cameraParamAt(
    std::size_t index,
    double targetScale
) const {
    cv::detail::CameraParams cp;
    cp.focal = focalFull * targetScale;
    cp.aspect = aspect;
    cp.ppx = ppxFull * targetScale;
    cp.ppy = ppyFull * targetScale;
    cp.R = matx33dToMat32f(cameras[index].R);
    cp.t = cv::Mat::zeros(3, 1, CV_32F);
    return cp;
}

std::vector<cv::detail::CameraParams> AlignedCamerasFile::cameraParamsAt(double targetScale) const {
    std::vector<cv::detail::CameraParams> out;
    out.reserve(cameras.size());
    for (std::size_t i = 0; i < cameras.size(); ++i) {
        out.push_back(cameraParamAt(i, targetScale));
    }
    return out;
}

std::string camerasFilePath(const std::string& workDir) {
    return (std::filesystem::path(workDir) / "cameras.json").string();
}

Status saveCameras(const std::string& path, const AlignedCamerasFile& data) {
    if (path.empty()) {
        return Status::failure(StitchErrorCode::INVALID_REQUEST, "cameras.json output path is empty");
    }
    if (!isFinitePositive(data.workScale) || !isFinitePositive(data.focalWork) ||
        !isFinitePositive(data.focalFull) || !isFinitePositive(data.aspect) ||
        !std::isfinite(data.ppxFull) || !std::isfinite(data.ppyFull) ||
        !std::isfinite(data.yawOffsetDeg)) {
        return Status::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid scalar intrinsics or yaw offset in AlignedCamerasFile"
        );
    }

    nlohmann::json camArr = nlohmann::json::array();
    for (const AlignedCamera& cam : data.cameras) {
        if (cam.id < 0 || !isValidSourceLabel(cam.source) || !std::isfinite(cam.residualPx)) {
            return Status::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Invalid camera entry metadata in AlignedCamerasFile"
            );
        }
        nlohmann::json rArr = nlohmann::json::array();
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 3; ++c) {
                const double v = cam.R(r, c);
                if (!std::isfinite(v)) {
                    return Status::failure(
                        StitchErrorCode::INVALID_REQUEST,
                        "Non-finite entry in camera rotation matrix"
                    );
                }
                rArr.push_back(v);
            }
        }
        camArr.push_back({
            {"id", cam.id},
            {"R", std::move(rArr)},
            {"source", cam.source},
            {"residualPx", cam.residualPx},
        });
    }

    const nlohmann::json root = {
        {"schemaVersion", data.schemaVersion},
        {"conventions", kCamerasConventionNote},
        {"workScale", data.workScale},
        {"focalWork", data.focalWork},
        {"focalFull", data.focalFull},
        {"aspect", data.aspect},
        {"ppxFull", data.ppxFull},
        {"ppyFull", data.ppyFull},
        {"yawOffsetDeg", data.yawOffsetDeg},
        {"cameras", std::move(camArr)},
        {"warnings", data.warnings},
    };
    return writeFileAtomic(path, root.dump(kJsonIndentSpaces));
}

Result<AlignedCamerasFile> loadCameras(const std::string& path) {
    if (path.empty()) {
        return Result<AlignedCamerasFile>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "cameras.json path is empty"
        );
    }
    const Result<std::string> raw = readFileString(path);
    if (!raw.ok) {
        return Result<AlignedCamerasFile>::failure(raw.errorCode, raw.errorMessage);
    }

    const nlohmann::json root = nlohmann::json::parse(raw.value, nullptr, false);
    if (root.is_discarded() || !root.is_object()) {
        return Result<AlignedCamerasFile>::failure(
            StitchErrorCode::IO_ERROR,
            "Malformed JSON in cameras.json: " + path
        );
    }
    if (!root.contains("workScale") || !root.contains("focalWork") ||
        !root.contains("focalFull") || !root.contains("cameras") ||
        !root.at("cameras").is_array()) {
        return Result<AlignedCamerasFile>::failure(
            StitchErrorCode::IO_ERROR,
            "Missing required fields in cameras.json: " + path
        );
    }

    AlignedCamerasFile out;
    out.schemaVersion = root.value("schemaVersion", kCamerasSchemaVersion);
    out.workScale = root.at("workScale").get<double>();
    out.focalWork = root.at("focalWork").get<double>();
    out.focalFull = root.at("focalFull").get<double>();
    out.aspect = root.value("aspect", 1.0);
    out.ppxFull = root.value("ppxFull", 0.0);
    out.ppyFull = root.value("ppyFull", 0.0);
    out.yawOffsetDeg = root.value("yawOffsetDeg", 0.0);

    if (!isFinitePositive(out.workScale) || !isFinitePositive(out.focalWork) ||
        !isFinitePositive(out.focalFull) || !isFinitePositive(out.aspect) ||
        !std::isfinite(out.ppxFull) || !std::isfinite(out.ppyFull) ||
        !std::isfinite(out.yawOffsetDeg)) {
        return Result<AlignedCamerasFile>::failure(
            StitchErrorCode::IO_ERROR,
            "Invalid numeric fields in cameras.json: " + path
        );
    }

    const auto& camArr = root.at("cameras");
    out.cameras.reserve(camArr.size());
    for (std::size_t i = 0; i < camArr.size(); ++i) {
        const auto& jc = camArr.at(i);
        if (!jc.is_object() || !jc.contains("id") || !jc.contains("R") ||
            !jc.at("R").is_array() || jc.at("R").size() != kMat3Size) {
            return Result<AlignedCamerasFile>::failure(
                StitchErrorCode::IO_ERROR,
                "Invalid camera entry in cameras.json at index " + std::to_string(i)
            );
        }

        AlignedCamera cam;
        cam.id = jc.at("id").get<int32_t>();
        cam.source = jc.value("source", std::string("IMU"));
        cam.residualPx = jc.value("residualPx", 0.0);
        if (cam.id < 0 || !isValidSourceLabel(cam.source) || !std::isfinite(cam.residualPx)) {
            return Result<AlignedCamerasFile>::failure(
                StitchErrorCode::IO_ERROR,
                "Invalid camera metadata in cameras.json at index " + std::to_string(i)
            );
        }

        for (std::size_t k = 0; k < kMat3Size; ++k) {
            const double val = jc.at("R").at(k).get<double>();
            if (!std::isfinite(val)) {
                return Result<AlignedCamerasFile>::failure(
                    StitchErrorCode::IO_ERROR,
                    "Non-finite R entry in cameras.json"
                );
            }
            cam.R(static_cast<int>(k / 3), static_cast<int>(k % 3)) = val;
        }
        out.cameras.push_back(std::move(cam));
    }

    if (root.contains("warnings") && root.at("warnings").is_array()) {
        for (const auto& w : root.at("warnings")) {
            if (w.is_string()) {
                out.warnings.push_back(w.get<std::string>());
            }
        }
    }

    return Result<AlignedCamerasFile>::success(std::move(out));
}

}  // namespace spherecam
