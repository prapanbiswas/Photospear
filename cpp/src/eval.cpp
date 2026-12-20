#include "spherecam/eval.hpp"

#include <nlohmann/json.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <filesystem>
#include <limits>

namespace spherecam {

namespace {

// Pi and radians->degrees conversion constant.
constexpr double kPi = 3.14159265358979323846;
constexpr double kRadToDeg = 180.0 / kPi;
// Number of frames required for SO(3) Procrustes/Kabsch alignment evaluation.
constexpr std::size_t kMinEvalFrames = 3;
// Minimum camera forward ray z to avoid projecting points behind camera plane.
constexpr double kMinForwardZ = 1e-9;
// Sobel 3x3 filter sum per directional derivative (|1|+|2|+|1| = 4) for step-edge normalization.
constexpr double kSobelKernelNorm = 4.0;
// Maximum finite PSNR reported when MSE is effectively zero.
constexpr double kPerfectPsnrDb = 100.0;
// Maximum 8-bit pixel intensity squared for PSNR computation.
constexpr double kMaxPixelSq = 255.0 * 255.0;
// BGR channel count expected for seam and world PSNR evaluation.
constexpr int kBgrChannels = 3;

}  // namespace

Result<GroundTruthData> loadGroundTruth(const std::string& path) {
    if (path.empty()) {
        return Result<GroundTruthData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "ground_truth.json path is empty"
        );
    }

    const Result<std::string> raw = readFileString(path);
    if (!raw.ok) {
        return Result<GroundTruthData>::failure(raw.errorCode, raw.errorMessage);
    }

    const nlohmann::json root = nlohmann::json::parse(raw.value, nullptr, false);
    if (root.is_discarded() || !root.is_object()) {
        return Result<GroundTruthData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Malformed JSON in ground_truth.json: " + path
        );
    }

    if (!root.contains("frames") || !root.at("frames").is_array() ||
        root.at("frames").size() < kMinEvalFrames) {
        return Result<GroundTruthData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "ground_truth.json must contain >= 3 frames"
        );
    }

    GroundTruthData gt;
    gt.schemaVersion = root.value("schemaVersion", 1);
    gt.sessionId = root.value("sessionId", std::string{});
    gt.scenario = root.value("scenario", std::string{});
    gt.worldWidth = root.value("worldWidth", 0);
    gt.worldHeight = root.value("worldHeight", 0);
    gt.sensorOrientation = root.value("sensorOrientation", 90);
    gt.trueFxPx = root.value("trueFxPx", 0.0);
    gt.trueFyPx = root.value("trueFyPx", 0.0);
    gt.trueCxPx = root.value("trueCxPx", 0.0);
    gt.trueCyPx = root.value("trueCyPx", 0.0);

    const std::string rawWorld = root.value("worldImagePath", std::string{});
    if (rawWorld.empty()) {
        return Result<GroundTruthData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "ground_truth.json missing worldImagePath"
        );
    }
    const std::filesystem::path worldRel(rawWorld);
    if (worldRel.is_absolute()) {
        gt.worldImagePath = worldRel.string();
    } else {
        gt.worldImagePath = (std::filesystem::path(path).parent_path() / worldRel).string();
    }

    if (gt.trueFxPx <= 0.0 || gt.trueFyPx <= 0.0) {
        return Result<GroundTruthData>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "ground_truth.json must have positive trueFxPx/trueFyPx"
        );
    }

    const auto& framesArr = root.at("frames");
    gt.frames.reserve(framesArr.size());
    for (std::size_t i = 0; i < framesArr.size(); ++i) {
        const auto& jf = framesArr.at(i);
        if (!jf.is_object() ||
            !jf.contains("trueQuat") || !jf.at("trueQuat").is_object() ||
            !jf.contains("trueRCv") || !jf.at("trueRCv").is_array() ||
            jf.at("trueRCv").size() != 3) {
            return Result<GroundTruthData>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Invalid ground-truth frame entry at index " + std::to_string(i)
            );
        }

        GroundTruthFrame gf;
        gf.id = jf.value("id", static_cast<int32_t>(i));
        gf.plannedNodeId = jf.value("plannedNodeId", std::string{});
        gf.plannedYawDeg = jf.value("plannedYawDeg", 0.0);
        gf.plannedPitchDeg = jf.value("plannedPitchDeg", 0.0);
        gf.worldHeadingDeg = jf.value("worldHeadingDeg", 0.0);
        gf.exposureGain = jf.value("exposureGain", 1.0);

        const auto& jq = jf.at("trueQuat");
        gf.trueQuat.w = jq.value("w", 1.0);
        gf.trueQuat.x = jq.value("x", 0.0);
        gf.trueQuat.y = jq.value("y", 0.0);
        gf.trueQuat.z = jq.value("z", 0.0);

        const auto& jmat = jf.at("trueRCv");
        for (int r = 0; r < 3; ++r) {
            const auto& row = jmat.at(static_cast<std::size_t>(r));
            if (!row.is_array() || row.size() != 3) {
                return Result<GroundTruthData>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "trueRCv must be 3x3 matrix"
                );
            }
            for (int c = 0; c < 3; ++c) {
                const double val = row.at(static_cast<std::size_t>(c)).get<double>();
                if (!std::isfinite(val)) {
                    return Result<GroundTruthData>::failure(
                        StitchErrorCode::INVALID_REQUEST,
                        "Non-finite entry in trueRCv"
                    );
                }
                gf.trueRCv(r, c) = val;
            }
        }
        gt.frames.push_back(std::move(gf));
    }

    return Result<GroundTruthData>::success(std::move(gt));
}

Result<AlignmentErrorResult> alignmentErrorDeg(
    const std::vector<cv::Matx33d>& estimatedR,
    const std::vector<cv::Matx33d>& trueR
) {
    if (estimatedR.size() != trueR.size() || estimatedR.size() < kMinEvalFrames) {
        return Result<AlignmentErrorResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "estimatedR and trueR must have identical size >= 3"
        );
    }

    cv::Matx33d cov = cv::Matx33d::zeros();
    for (std::size_t i = 0; i < estimatedR.size(); ++i) {
        cov = cov + estimatedR[i] * trueR[i].t();
    }

    cv::Mat w, u, vt;
    cv::SVD::compute(cv::Mat(cov), w, u, vt, cv::SVD::FULL_UV);

    cv::Mat signFix = cv::Mat::eye(3, 3, CV_64F);
    if (cv::determinant(u * vt) < 0.0) {
        signFix.at<double>(2, 2) = -1.0;
    }
    const cv::Mat gMat = u * signFix * vt;

    cv::Matx33d g;
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            g(r, c) = gMat.at<double>(r, c);
        }
    }

    AlignmentErrorResult out;
    out.globalOffset = g;
    out.perFrameDeg.reserve(estimatedR.size());

    double sumDeg = 0.0;
    double sumSqDeg = 0.0;
    double maxDeg = 0.0;

    for (std::size_t i = 0; i < estimatedR.size(); ++i) {
        const cv::Matx33d alignedTrue = g * trueR[i];
        const cv::Matx33d residual = alignedTrue.t() * estimatedR[i];
        const double trace = residual(0, 0) + residual(1, 1) + residual(2, 2);
        const double cosTheta = std::clamp((trace - 1.0) * 0.5, -1.0, 1.0);
        const double errDeg = std::acos(cosTheta) * kRadToDeg;
        out.perFrameDeg.push_back(errDeg);
        sumDeg += errDeg;
        sumSqDeg += errDeg * errDeg;
        maxDeg = std::max(maxDeg, errDeg);
    }

    const double count = static_cast<double>(estimatedR.size());
    out.meanDeg = sumDeg / count;
    out.rmsDeg = std::sqrt(sumSqDeg / count);
    out.maxDeg = maxDeg;
    return Result<AlignmentErrorResult>::success(std::move(out));
}

Result<double> levelingErrorDeg(
    const std::vector<cv::Matx33d>& estimatedR,
    const std::vector<cv::Matx33d>& trueR
) {
    const Result<AlignmentErrorResult> alignRes = alignmentErrorDeg(estimatedR, trueR);
    if (!alignRes.ok) {
        return Result<double>::failure(alignRes.errorCode, alignRes.errorMessage);
    }
    const double cosTilt = std::clamp(alignRes.value.globalOffset(1, 1), -1.0, 1.0);
    return Result<double>::success(std::acos(cosTilt) * kRadToDeg);
}

Result<double> reprojectionErrorPx(
    const cv::Matx33d& rA,
    const cv::Matx33d& kA,
    const cv::Matx33d& rB,
    const cv::Matx33d& kB,
    const std::vector<cv::Point2d>& ptsA,
    const std::vector<cv::Point2d>& ptsB
) {
    if (ptsA.empty() || ptsA.size() != ptsB.size()) {
        return Result<double>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "ptsA and ptsB must be non-empty and equal size"
        );
    }

    bool invertible = false;
    const cv::Matx33d kAInv = kA.inv(cv::DECOMP_LU, &invertible);
    if (!invertible) {
        return Result<double>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Camera A intrinsic matrix is singular"
        );
    }

    const cv::Matx33d homography = kB * rB.t() * rA * kAInv;
    double sumSq = 0.0;
    for (std::size_t i = 0; i < ptsA.size(); ++i) {
        const cv::Vec3d p(ptsA[i].x, ptsA[i].y, 1.0);
        const cv::Vec3d q = homography * p;
        if (std::abs(q[2]) <= kMinForwardZ) {
            return Result<double>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "Projected ray is parallel or behind camera B"
            );
        }
        const double u = q[0] / q[2];
        const double v = q[1] / q[2];
        const double du = u - ptsB[i].x;
        const double dv = v - ptsB[i].y;
        sumSq += du * du + dv * dv;
    }

    const double rmsPx = std::sqrt(sumSq / static_cast<double>(ptsA.size()));
    return Result<double>::success(rmsPx);
}

Result<double> seamEnergy(const cv::Mat& panoBgr, const cv::Mat& seamMask) {
    if (panoBgr.empty()) {
        return Result<double>::failure(StitchErrorCode::INVALID_REQUEST, "panoBgr is empty");
    }

    cv::Mat gray;
    if (panoBgr.channels() == 1) {
        gray = panoBgr;
    } else {
        cv::cvtColor(panoBgr, gray, cv::COLOR_BGR2GRAY);
    }

    cv::Mat gx, gy, mag;
    cv::Sobel(gray, gx, CV_32F, 1, 0, 3);
    cv::Sobel(gray, gy, CV_32F, 0, 1, 3);
    cv::magnitude(gx, gy, mag);
    mag *= static_cast<float>(1.0 / kSobelKernelNorm);

    if (seamMask.empty()) {
        return Result<double>::success(cv::mean(mag)[0]);
    }

    if (seamMask.size() != panoBgr.size() || seamMask.channels() != 1) {
        return Result<double>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "seamMask must be single-channel with identical size to panoBgr"
        );
    }
    if (cv::countNonZero(seamMask) == 0) {
        return Result<double>::success(0.0);
    }
    return Result<double>::success(cv::mean(mag, seamMask)[0]);
}

Result<double> seamEnergy(const std::string& panoJpgPath, const std::string& optionalMaskPath) {
    cv::Mat pano = cv::imread(panoJpgPath, cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION);
    if (pano.empty()) {
        return Result<double>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to read panorama image: " + panoJpgPath
        );
    }

    cv::Mat mask;
    if (!optionalMaskPath.empty()) {
        mask = cv::imread(optionalMaskPath, cv::IMREAD_GRAYSCALE | cv::IMREAD_IGNORE_ORIENTATION);
        if (mask.empty()) {
            return Result<double>::failure(
                StitchErrorCode::IO_ERROR,
                "Failed to read seam mask image: " + optionalMaskPath
            );
        }
    }
    return seamEnergy(pano, mask);
}

Result<WorldComparisonResult> compareToWorld(
    const cv::Mat& panoBgr,
    const cv::Mat& worldBgr,
    const cv::Mat& coverageMask
) {
    if (panoBgr.empty() || worldBgr.empty()) {
        return Result<WorldComparisonResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "panoBgr and worldBgr must be non-empty"
        );
    }
    if (panoBgr.channels() != kBgrChannels || worldBgr.channels() != kBgrChannels) {
        return Result<WorldComparisonResult>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "panoBgr and worldBgr must be 3-channel BGR images"
        );
    }

    cv::Mat resizedWorld;
    if (worldBgr.size() == panoBgr.size()) {
        resizedWorld = worldBgr;
    } else {
        const int interp = (worldBgr.cols >= panoBgr.cols) ? cv::INTER_AREA : cv::INTER_LINEAR;
        cv::resize(worldBgr, resizedWorld, panoBgr.size(), 0.0, 0.0, interp);
    }

    cv::Mat mask = coverageMask;
    if (!mask.empty()) {
        if (mask.size() != panoBgr.size() || mask.channels() != 1) {
            return Result<WorldComparisonResult>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "coverageMask must be single-channel matching panoBgr size"
            );
        }
        if (cv::countNonZero(mask) == 0) {
            return Result<WorldComparisonResult>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "coverageMask has zero active pixels"
            );
        }
    }

    cv::Mat diff32f;
    cv::absdiff(panoBgr, resizedWorld, diff32f);
    diff32f.convertTo(diff32f, CV_32F);
    cv::Mat sqDiff = diff32f.mul(diff32f);

    const cv::Scalar channelMeans = mask.empty() ? cv::mean(sqDiff) : cv::mean(sqDiff, mask);
    const double mse = (channelMeans[0] + channelMeans[1] + channelMeans[2]) /
                       static_cast<double>(kBgrChannels);

    WorldComparisonResult res;
    res.mse = mse;
    res.psnrDb = (mse <= 1e-12) ? kPerfectPsnrDb : (10.0 * std::log10(kMaxPixelSq / mse));
    res.evaluatedPixels = mask.empty()
        ? static_cast<int64_t>(panoBgr.total())
        : static_cast<int64_t>(cv::countNonZero(mask));
    return Result<WorldComparisonResult>::success(res);
}

Result<WorldComparisonResult> compareToWorld(
    const std::string& panoJpgPath,
    const GroundTruthData& gt,
    const cv::Mat& coverageMask
) {
    cv::Mat pano = cv::imread(panoJpgPath, cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION);
    if (pano.empty()) {
        return Result<WorldComparisonResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to load panorama JPEG: " + panoJpgPath
        );
    }
    cv::Mat world = cv::imread(gt.worldImagePath, cv::IMREAD_COLOR | cv::IMREAD_IGNORE_ORIENTATION);
    if (world.empty()) {
        return Result<WorldComparisonResult>::failure(
            StitchErrorCode::IO_ERROR,
            "Failed to load ground-truth world image: " + gt.worldImagePath
        );
    }
    return compareToWorld(pano, world, coverageMask);
}

}  // namespace spherecam
