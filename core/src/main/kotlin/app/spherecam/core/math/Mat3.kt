package app.spherecam.core.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

// Conversion factor from degrees to radians (PI / 180).
private const val DEG_TO_RAD = PI / 180.0

// Expected matrix element count for a 3x3 matrix.
private const val MAT3_ELEMENT_COUNT = 9

// Default tolerance for orthogonality and determinant checks on 3D rotations.
private const val DEFAULT_ROTATION_EPS = 1e-6

/**
 * Immutable row-major 3x3 matrix in double precision.
 */
data class Mat3(
    val m00: Double,
    val m01: Double,
    val m02: Double,
    val m10: Double,
    val m11: Double,
    val m12: Double,
    val m20: Double,
    val m21: Double,
    val m22: Double
) {
    operator fun times(other: Mat3): Mat3 = Mat3(
        m00 = m00 * other.m00 + m01 * other.m10 + m02 * other.m20,
        m01 = m00 * other.m01 + m01 * other.m11 + m02 * other.m21,
        m02 = m00 * other.m02 + m01 * other.m12 + m02 * other.m22,
        m10 = m10 * other.m00 + m11 * other.m10 + m12 * other.m20,
        m11 = m10 * other.m01 + m11 * other.m11 + m12 * other.m21,
        m12 = m10 * other.m02 + m11 * other.m12 + m12 * other.m22,
        m20 = m20 * other.m00 + m21 * other.m10 + m22 * other.m20,
        m21 = m20 * other.m01 + m21 * other.m11 + m22 * other.m21,
        m22 = m20 * other.m02 + m21 * other.m12 + m22 * other.m22
    )

    operator fun times(v: Vec3): Vec3 = Vec3(
        x = m00 * v.x + m01 * v.y + m02 * v.z,
        y = m10 * v.x + m11 * v.y + m12 * v.z,
        z = m20 * v.x + m21 * v.y + m22 * v.z
    )

    fun transpose(): Mat3 = Mat3(
        m00 = m00, m01 = m10, m02 = m20,
        m10 = m01, m11 = m11, m12 = m21,
        m20 = m02, m21 = m12, m22 = m22
    )

    fun det(): Double =
        m00 * (m11 * m22 - m12 * m21) -
            m01 * (m10 * m22 - m12 * m20) +
            m02 * (m10 * m21 - m11 * m20)

    fun isRotation(eps: Double = DEFAULT_ROTATION_EPS): Boolean {
        val prod = transpose() * this
        val orthoOk =
            abs(prod.m00 - 1.0) <= eps && abs(prod.m01) <= eps && abs(prod.m02) <= eps &&
                abs(prod.m10) <= eps && abs(prod.m11 - 1.0) <= eps && abs(prod.m12) <= eps &&
                abs(prod.m20) <= eps && abs(prod.m21) <= eps && abs(prod.m22 - 1.0) <= eps
        return orthoOk && abs(det() - 1.0) <= eps
    }

    fun toRowMajorDoubleArray(): DoubleArray = doubleArrayOf(
        m00, m01, m02,
        m10, m11, m12,
        m20, m21, m22
    )

    fun toRowMajorFloatArray(): FloatArray = floatArrayOf(
        m00.toFloat(), m01.toFloat(), m02.toFloat(),
        m10.toFloat(), m11.toFloat(), m12.toFloat(),
        m20.toFloat(), m21.toFloat(), m22.toFloat()
    )

    companion object {
        val IDENTITY = Mat3(
            1.0, 0.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 0.0, 1.0
        )

        fun fromRowMajor(m: DoubleArray): Mat3 {
            require(m.size >= MAT3_ELEMENT_COUNT) { "Expected >= 9 elements for Mat3" }
            return Mat3(m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], m[8])
        }

        fun fromRowMajor(m: FloatArray): Mat3 {
            require(m.size >= MAT3_ELEMENT_COUNT) { "Expected >= 9 elements for Mat3" }
            return Mat3(
                m[0].toDouble(), m[1].toDouble(), m[2].toDouble(),
                m[3].toDouble(), m[4].toDouble(), m[5].toDouble(),
                m[6].toDouble(), m[7].toDouble(), m[8].toDouble()
            )
        }

        fun rotX(deg: Double): Mat3 {
            val rad = deg * DEG_TO_RAD
            val c = cos(rad)
            val s = sin(rad)
            return Mat3(
                1.0, 0.0, 0.0,
                0.0, c, -s,
                0.0, s, c
            )
        }

        fun rotY(deg: Double): Mat3 {
            val rad = deg * DEG_TO_RAD
            val c = cos(rad)
            val s = sin(rad)
            return Mat3(
                c, 0.0, s,
                0.0, 1.0, 0.0,
                -s, 0.0, c
            )
        }

        fun rotZ(deg: Double): Mat3 {
            val rad = deg * DEG_TO_RAD
            val c = cos(rad)
            val s = sin(rad)
            return Mat3(
                c, -s, 0.0,
                s, c, 0.0,
                0.0, 0.0, 1.0
            )
        }
    }
}
