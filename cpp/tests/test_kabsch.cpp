#include <doctest/doctest.h>

#include <cmath>
#include <limits>
#include <vector>

#include "spherecam/kabsch.hpp"

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kDegToRad = kPi / 180.0;

cv::Matx33d axisAngleRot(const cv::Vec3d& axis, double angleDeg) {
    const double n = cv::norm(axis);
    const cv::Vec3d u = (n > 0.0) ? (axis / n) : cv::Vec3d(0.0, 1.0, 0.0);
    const double half = 0.5 * angleDeg * kDegToRad;
    const double s = std::sin(half);
    return spherecam::quaternionToMat3(spherecam::Quaternion{
        std::cos(half), u[0] * s, u[1] * s, u[2] * s
    });
}

}  // namespace

TEST_CASE("orthonormalizeSo3 and isValidSo3 project perturbed matrices and reject reflections/NaNs") {
    const cv::Matx33d exact = axisAngleRot({1.0, 2.0, -0.5}, 47.0);
    CHECK(spherecam::isValidSo3(exact, 1e-9));

    // Slightly scaled & skewed matrix projects cleanly back onto SO(3).
    cv::Matx33d noisy = exact * 1.05;
    noisy(0, 1) += 0.02;
    noisy(2, 0) -= 0.015;
    CHECK(!spherecam::isValidSo3(noisy, 1e-3));
    const auto ortho = spherecam::orthonormalizeSo3(noisy);
    REQUIRE(ortho.ok);
    CHECK(spherecam::isValidSo3(ortho.value, 1e-9));
    CHECK(cv::determinant(cv::Mat(ortho.value)) == doctest::Approx(1.0).epsilon(1e-9));

    // Reflection matrix (det = -1) is rejected by isValidSo3 and fixed by orthonormalizeSo3 to det = +1.
    const cv::Matx33d reflected = cv::Matx33d(
        -1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0
    ) * exact;
    CHECK(!spherecam::isValidSo3(reflected));
    const auto fixedRef = spherecam::orthonormalizeSo3(reflected);
    REQUIRE(fixedRef.ok);
    CHECK(spherecam::isValidSo3(fixedRef.value, 1e-9));

    // Non-finite entry must fail cleanly.
    cv::Matx33d bad = exact;
    bad(1, 1) = std::numeric_limits<double>::quiet_NaN();
    CHECK(!spherecam::isValidSo3(bad));
    CHECK(!spherecam::orthonormalizeSo3(bad).ok);
}

TEST_CASE("matx33dToMat32f and matToMatx33d round-trip in CV_32F") {
    const cv::Matx33d r = axisAngleRot({-0.4, 0.8, 0.3}, 115.0);
    const cv::Mat m32 = spherecam::matx33dToMat32f(r);
    CHECK(m32.type() == CV_32F);
    CHECK(m32.rows == 3);
    CHECK(m32.cols == 3);

    const auto back = spherecam::matToMatx33d(m32);
    REQUIRE(back.ok);
    CHECK(spherecam::rotationAngleDeg(r, back.value) < 1e-4);
}

TEST_CASE("solveKabschRotation recovers exact random SO(3) offsets (< 1e-9 deg)") {
    const std::vector<cv::Matx33d> trueOffsets = {
        axisAngleRot({0.3, -0.7, 0.5}, 34.5),
        axisAngleRot({-1.0, 0.2, 0.9}, 142.0),
        axisAngleRot({0.0, 1.0, 0.0}, -85.25),
        axisAngleRot({1.0, 0.0, 0.0}, 179.5),
    };

    std::vector<cv::Matx33d> sources;
    for (int i = 0; i < 12; ++i) {
        sources.push_back(axisAngleRot(
            {std::sin(i * 1.1 + 0.3), std::cos(i * 0.7 - 0.2), std::sin(i * 1.9 + 1.0)},
            15.0 + i * 24.0
        ));
    }

    for (const cv::Matx33d& gTrue : trueOffsets) {
        std::vector<cv::Matx33d> targets;
        targets.reserve(sources.size());
        for (const auto& s : sources) {
            targets.push_back(gTrue * s);
        }
        const auto est = spherecam::solveKabschRotation(targets, sources);
        REQUIRE(est.ok);
        CHECK(spherecam::isValidSo3(est.value, 1e-9));
        CHECK(spherecam::rotationAngleDeg(est.value, gTrue) < 1e-9);
    }
}

TEST_CASE("averageRotationsWeighted aligns antipodal quaternion signs across 180 deg boundary") {
    // Rotations around +y_V near 180 deg (+175 deg and -175 deg = +185 deg) whose true midpoint is 180 deg.
    const cv::Matx33d rPlus = spherecam::rotationAboutCvYDeg(175.0);
    const cv::Matx33d rMinus = spherecam::rotationAboutCvYDeg(-175.0);

    // Check raw quaternions indeed lie in opposite hemispheres (dot < 0) without sign alignment.
    const spherecam::Quaternion qPlus = spherecam::mat3ToQuaternion(rPlus);
    const spherecam::Quaternion qMinus = spherecam::mat3ToQuaternion(rMinus);
    const double rawDot =
        qPlus.w * qMinus.w + qPlus.x * qMinus.x + qPlus.y * qMinus.y + qPlus.z * qMinus.z;
    CHECK(rawDot < 0.0);

    const auto avgSym = spherecam::averageRotationsWeighted({rPlus, rMinus}, {1.0, 1.0});
    REQUIRE(avgSym.ok);
    CHECK(spherecam::rotationAngleDeg(avgSym.value, spherecam::rotationAboutCvYDeg(180.0)) < 1e-6);

    // Asymmetric 3:1 weighting between 0 deg and 20 deg lands very close to 5 deg.
    const auto avgAsym = spherecam::averageRotationsWeighted(
        {spherecam::rotationAboutCvYDeg(0.0), spherecam::rotationAboutCvYDeg(20.0)},
        {3.0, 1.0}
    );
    REQUIRE(avgAsym.ok);
    CHECK(spherecam::rotationAngleDeg(avgAsym.value, spherecam::rotationAboutCvYDeg(5.0)) < 0.05);
}

TEST_CASE("rotationAboutCvYDeg matches CONTRACT frames positive CV yaw") {
    const cv::Matx33d r90 = spherecam::rotationAboutCvYDeg(90.0);
    const cv::Vec3d rotatedForward = r90 * cv::Vec3d(0.0, 0.0, 1.0);
    CHECK(rotatedForward[0] == doctest::Approx(1.0).epsilon(1e-9));
    CHECK(rotatedForward[1] == doctest::Approx(0.0).epsilon(1e-9));
    CHECK(rotatedForward[2] == doctest::Approx(0.0).epsilon(1e-9));
}
