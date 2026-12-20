#pragma once

#include <opencv2/core.hpp>

#include <vector>

#include "spherecam/session.hpp"
#include "spherecam/util.hpp"

namespace spherecam {

// Minimum determinant/norm threshold below which a matrix or quaternion is treated as degenerate.
inline constexpr double kMinSo3Norm = 1e-12;
// Tolerance around det = +1 and R^T R = I used when checking whether a 3x3 matrix is valid SO(3).
inline constexpr double kSo3OrthoTolerance = 1e-3;

// Projects an arbitrary finite 3x3 matrix to the closest proper rotation in SO(3) (det = +1) via SVD.
Result<cv::Matx33d> orthonormalizeSo3(const cv::Matx33d& m);
Result<cv::Matx33d> orthonormalizeSo3(const cv::Mat& m);

// Converts between CV_32F / CV_64F cv::Mat and cv::Matx33d / CV_32F cv::Mat.
cv::Mat matx33dToMat32f(const cv::Matx33d& m);
Result<cv::Matx33d> matToMatx33d(const cv::Mat& m);

// Returns true iff all entries are finite, R^T R ~= I, and det(R) ~= +1 within tol.
bool isValidSo3(const cv::Matx33d& r, double tol = kSo3OrthoTolerance) noexcept;

// Geodesic angular distance in degrees between two rotations (trace((R_a^T * R_b))).
double rotationAngleDeg(const cv::Matx33d& a, const cv::Matx33d& b) noexcept;

// Unit Hamilton quaternion conversions for 3x3 proper rotation matrices.
Quaternion mat3ToQuaternion(const cv::Matx33d& r);
cv::Matx33d quaternionToMat3(const Quaternion& q);

// Solves global SO(3) rotation G = argmin_{G in SO(3)} sum_i || target[i] - G * source[i] ||_F^2
// using SVD on sum_i target[i] * source[i]^T, enforcing det(G) = +1.
Result<cv::Matx33d> solveKabschRotation(
    const std::vector<cv::Matx33d>& targetR,
    const std::vector<cv::Matx33d>& sourceR
);

// Averages rotation matrices with positive weights via sign-aligned unit quaternion averaging
// (Markley et al. / Antipodal hemisphere alignment to the first positive-weight rotation).
Result<cv::Matx33d> averageRotationsWeighted(
    const std::vector<cv::Matx33d>& rotations,
    const std::vector<double>& weights
);

// Constructs a rotation matrix about CV vertical (+y_V) by angleDeg degrees.
cv::Matx33d rotationAboutCvYDeg(double angleDeg) noexcept;

}  // namespace spherecam
