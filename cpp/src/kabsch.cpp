#include "spherecam/kabsch.hpp"

#include <algorithm>
#include <cmath>
#include <limits>

namespace spherecam {
namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kDegToRad = kPi / 180.0;
constexpr double kRadToDeg = 180.0 / kPi;

// Minimum total weight required for weighted quaternion averaging.
constexpr double kMinWeightSum = 1e-12;

bool isFiniteMatx33d(const cv::Matx33d& m) noexcept {
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            if (!std::isfinite(m(r, c))) {
                return false;
            }
        }
    }
    return true;
}

}  // namespace

Result<cv::Matx33d> orthonormalizeSo3(const cv::Matx33d& m) {
    if (!isFiniteMatx33d(m)) {
        return Result<cv::Matx33d>::failure(
            StitchErrorCode::ALIGNMENT_FAILED,
            "Non-finite entry in 3x3 matrix during SO(3) orthonormalization"
        );
    }

    cv::Mat m64(3, 3, CV_64F);
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            m64.at<double>(r, c) = m(r, c);
        }
    }

    cv::Mat w, u, vt;
    cv::SVD::compute(m64, w, u, vt, cv::SVD::FULL_UV);

    cv::Mat signFix = cv::Mat::eye(3, 3, CV_64F);
    if (cv::determinant(u * vt) < 0.0) {
        signFix.at<double>(2, 2) = -1.0;
    }
    const cv::Mat rMat = u * signFix * vt;

    cv::Matx33d out;
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            out(r, c) = rMat.at<double>(r, c);
        }
    }
    return Result<cv::Matx33d>::success(out);
}

Result<cv::Matx33d> orthonormalizeSo3(const cv::Mat& m) {
    const Result<cv::Matx33d> converted = matToMatx33d(m);
    if (!converted.ok) {
        return converted;
    }
    return orthonormalizeSo3(converted.value);
}

cv::Mat matx33dToMat32f(const cv::Matx33d& m) {
    cv::Mat out(3, 3, CV_32F);
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            out.at<float>(r, c) = static_cast<float>(m(r, c));
        }
    }
    return out;
}

Result<cv::Matx33d> matToMatx33d(const cv::Mat& m) {
    if (m.empty() || m.rows != 3 || m.cols != 3) {
        return Result<cv::Matx33d>::failure(
            StitchErrorCode::ALIGNMENT_FAILED,
            "Expected 3x3 cv::Mat for rotation conversion"
        );
    }
    cv::Mat m64;
    if (m.type() == CV_64F) {
        m64 = m;
    } else if (m.type() == CV_32F) {
        m.convertTo(m64, CV_64F);
    } else {
        return Result<cv::Matx33d>::failure(
            StitchErrorCode::ALIGNMENT_FAILED,
            "Unsupported cv::Mat depth for 3x3 rotation (expected CV_32F or CV_64F)"
        );
    }

    cv::Matx33d out;
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            const double val = m64.at<double>(r, c);
            if (!std::isfinite(val)) {
                return Result<cv::Matx33d>::failure(
                    StitchErrorCode::ALIGNMENT_FAILED,
                    "Non-finite value in rotation matrix"
                );
            }
            out(r, c) = val;
        }
    }
    return Result<cv::Matx33d>::success(out);
}

bool isValidSo3(const cv::Matx33d& r, double tol) noexcept {
    if (!isFiniteMatx33d(r)) {
        return false;
    }
    const cv::Matx33d prod = r.t() * r;
    for (int row = 0; row < 3; ++row) {
        for (int col = 0; col < 3; ++col) {
            const double expected = (row == col) ? 1.0 : 0.0;
            if (std::abs(prod(row, col) - expected) > tol) {
                return false;
            }
        }
    }
    const double det =
        r(0, 0) * (r(1, 1) * r(2, 2) - r(1, 2) * r(2, 1)) -
        r(0, 1) * (r(1, 0) * r(2, 2) - r(1, 2) * r(2, 0)) +
        r(0, 2) * (r(1, 0) * r(2, 1) - r(1, 1) * r(2, 0));
    return std::abs(det - 1.0) <= tol;
}

double rotationAngleDeg(const cv::Matx33d& a, const cv::Matx33d& b) noexcept {
    const cv::Matx33d rel = a.t() * b;
    const double trace = rel(0, 0) + rel(1, 1) + rel(2, 2);
    const double cosTheta = std::clamp((trace - 1.0) * 0.5, -1.0, 1.0);
    return std::acos(cosTheta) * kRadToDeg;
}

Quaternion mat3ToQuaternion(const cv::Matx33d& r) {
    // Shepperd's numerically stable 3x3 SO(3) -> unit Hamilton quaternion (w, x, y, z).
    const double trace = r(0, 0) + r(1, 1) + r(2, 2);
    Quaternion q;
    if (trace >= r(0, 0) && trace >= r(1, 1) && trace >= r(2, 2)) {
        const double s = std::sqrt(std::max(0.0, trace + 1.0)) * 2.0;
        q.w = 0.25 * s;
        q.x = (r(2, 1) - r(1, 2)) / s;
        q.y = (r(0, 2) - r(2, 0)) / s;
        q.z = (r(1, 0) - r(0, 1)) / s;
    } else if (r(0, 0) >= r(1, 1) && r(0, 0) >= r(2, 2)) {
        const double s = std::sqrt(std::max(0.0, 1.0 + r(0, 0) - r(1, 1) - r(2, 2))) * 2.0;
        q.w = (r(2, 1) - r(1, 2)) / s;
        q.x = 0.25 * s;
        q.y = (r(0, 1) + r(1, 0)) / s;
        q.z = (r(0, 2) + r(2, 0)) / s;
    } else if (r(1, 1) >= r(2, 2)) {
        const double s = std::sqrt(std::max(0.0, 1.0 + r(1, 1) - r(0, 0) - r(2, 2))) * 2.0;
        q.w = (r(0, 2) - r(2, 0)) / s;
        q.x = (r(0, 1) + r(1, 0)) / s;
        q.y = 0.25 * s;
        q.z = (r(1, 2) + r(2, 1)) / s;
    } else {
        const double s = std::sqrt(std::max(0.0, 1.0 + r(2, 2) - r(0, 0) - r(1, 1))) * 2.0;
        q.w = (r(1, 0) - r(0, 1)) / s;
        q.x = (r(0, 2) + r(2, 0)) / s;
        q.y = (r(1, 2) + r(2, 1)) / s;
        q.z = 0.25 * s;
    }
    const double n = std::sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z);
    if (n > kMinSo3Norm) {
        q.w /= n;
        q.x /= n;
        q.y /= n;
        q.z /= n;
    } else {
        q = Quaternion{};
    }
    return q;
}

cv::Matx33d quaternionToMat3(const Quaternion& q) {
    const double n = std::sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z);
    if (n <= kMinSo3Norm) {
        return cv::Matx33d::eye();
    }
    const double w = q.w / n;
    const double x = q.x / n;
    const double y = q.y / n;
    const double z = q.z / n;
    return cv::Matx33d(
        1.0 - 2.0 * (y * y + z * z), 2.0 * (x * y - z * w), 2.0 * (x * z + y * w),
        2.0 * (x * y + z * w), 1.0 - 2.0 * (x * x + z * z), 2.0 * (y * z - x * w),
        2.0 * (x * z - y * w), 2.0 * (y * z + x * w), 1.0 - 2.0 * (x * x + y * y)
    );
}

Result<cv::Matx33d> solveKabschRotation(
    const std::vector<cv::Matx33d>& targetR,
    const std::vector<cv::Matx33d>& sourceR
) {
    if (targetR.empty() || targetR.size() != sourceR.size()) {
        return Result<cv::Matx33d>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Kabsch requires non-empty targetR and sourceR of equal size"
        );
    }

    cv::Matx33d cov = cv::Matx33d::zeros();
    for (std::size_t i = 0; i < targetR.size(); ++i) {
        if (!isFiniteMatx33d(targetR[i]) || !isFiniteMatx33d(sourceR[i])) {
            return Result<cv::Matx33d>::failure(
                StitchErrorCode::ALIGNMENT_FAILED,
                "Non-finite rotation matrix passed to solveKabschRotation"
            );
        }
        cov = cov + targetR[i] * sourceR[i].t();
    }
    return orthonormalizeSo3(cov);
}

Result<cv::Matx33d> averageRotationsWeighted(
    const std::vector<cv::Matx33d>& rotations,
    const std::vector<double>& weights
) {
    if (rotations.empty() || rotations.size() != weights.size()) {
        return Result<cv::Matx33d>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "averageRotationsWeighted requires non-empty equal-size inputs"
        );
    }

    Quaternion ref{};
    bool hasRef = false;
    double sumW = 0.0;
    double accW = 0.0;
    double accX = 0.0;
    double accY = 0.0;
    double accZ = 0.0;

    for (std::size_t i = 0; i < rotations.size(); ++i) {
        const double w = weights[i];
        if (!std::isfinite(w) || w <= 0.0) {
            continue;
        }
        if (!isFiniteMatx33d(rotations[i])) {
            return Result<cv::Matx33d>::failure(
                StitchErrorCode::ALIGNMENT_FAILED,
                "Non-finite rotation matrix in averageRotationsWeighted"
            );
        }
        Quaternion q = mat3ToQuaternion(rotations[i]);
        if (!hasRef) {
            ref = q;
            hasRef = true;
        } else {
            const double dot = q.w * ref.w + q.x * ref.x + q.y * ref.y + q.z * ref.z;
            if (dot < 0.0) {
                q.w = -q.w;
                q.x = -q.x;
                q.y = -q.y;
                q.z = -q.z;
            }
        }
        accW += w * q.w;
        accX += w * q.x;
        accY += w * q.y;
        accZ += w * q.z;
        sumW += w;
    }

    if (!hasRef || sumW <= kMinWeightSum) {
        return Result<cv::Matx33d>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "No positive weights in averageRotationsWeighted"
        );
    }

    const double qNorm = std::sqrt(accW * accW + accX * accX + accY * accY + accZ * accZ);
    if (qNorm <= kMinSo3Norm) {
        return Result<cv::Matx33d>::failure(
            StitchErrorCode::ALIGNMENT_FAILED,
            "Degenerate antipodal quaternions canceled in averageRotationsWeighted"
        );
    }
    const Quaternion avg{accW / qNorm, accX / qNorm, accY / qNorm, accZ / qNorm};
    return orthonormalizeSo3(quaternionToMat3(avg));
}

cv::Matx33d rotationAboutCvYDeg(double angleDeg) noexcept {
    const double rad = angleDeg * kDegToRad;
    const double c = std::cos(rad);
    const double s = std::sin(rad);
    return cv::Matx33d(
        c, 0.0, s,
        0.0, 1.0, 0.0,
        -s, 0.0, c
    );
}

}  // namespace spherecam
