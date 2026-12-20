package app.spherecam.core.math

import kotlin.math.atan2
import kotlin.math.sqrt

// Numerical floor below which vector norms are treated as zero to avoid division by zero.
private const val VEC_NORM_EPSILON = 1e-12

/**
 * Immutable 3D vector in double precision for orientation, frame, and capture geometry math.
 */
data class Vec3(
    val x: Double,
    val y: Double,
    val z: Double
) {
    operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)

    operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)

    operator fun times(scalar: Double): Vec3 = Vec3(x * scalar, y * scalar, z * scalar)

    operator fun div(scalar: Double): Vec3 = Vec3(x / scalar, y / scalar, z / scalar)

    operator fun unaryMinus(): Vec3 = Vec3(-x, -y, -z)

    fun dot(other: Vec3): Double = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3): Vec3 = Vec3(
        x = y * other.z - z * other.y,
        y = z * other.x - x * other.z,
        z = x * other.y - y * other.x
    )

    fun normSq(): Double = x * x + y * y + z * z

    fun norm(): Double = sqrt(normSq())

    fun normalized(): Vec3 {
        val len = norm()
        if (!len.isFinite() || len <= VEC_NORM_EPSILON) return ZERO
        val inv = 1.0 / len
        return Vec3(x * inv, y * inv, z * inv)
    }

    /**
     * Numerically stable unsigned angle in radians in `[0, PI]` between this vector and [other].
     */
    fun angleTo(other: Vec3): Double {
        val lenProduct = norm() * other.norm()
        if (!lenProduct.isFinite() || lenProduct <= VEC_NORM_EPSILON) return 0.0
        val crossNorm = cross(other).norm()
        val dotVal = dot(other)
        return atan2(crossNorm, dotVal)
    }

    companion object {
        val ZERO = Vec3(0.0, 0.0, 0.0)
        val UNIT_X = Vec3(1.0, 0.0, 0.0)
        val UNIT_Y = Vec3(0.0, 1.0, 0.0)
        val UNIT_Z = Vec3(0.0, 0.0, 1.0)
    }
}
