package app.spherecam.core.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Numerical norm floor below which quaternion normalization falls back to IDENTITY.
private const val QUAT_NORM_EPSILON = 1e-12

// Cosine threshold above which SLERP uses normalized linear interpolation (nlerp) to avoid 0/0.
private const val SLERP_DOT_THRESHOLD = 0.9995

// Scale factor for half-angle extraction in fromAxisAngle.
private const val HALF_ANGLE_FACTOR = 0.5

// Scale factor for Shepperd diagonal branch sqrt terms.
private const val SHEPPERD_TWO = 2.0

// Inverse scale factor 1/4 for Shepperd diagonal component recovery.
private const val SHEPPERD_QUARTER = 0.25

/**
 * Unit quaternion in Hamilton `(w, x, y, z)` convention representing `R_W_from_D`.
 */
data class Quat(
    val w: Double,
    val x: Double,
    val y: Double,
    val z: Double
) {
    constructor(w: Float, x: Float, y: Float, z: Float) : this(
        w = w.toDouble(),
        x = x.toDouble(),
        y = y.toDouble(),
        z = z.toDouble()
    )

    fun normalized(): Quat {
        val len = sqrt(w * w + x * x + y * y + z * z)
        if (!len.isFinite() || len <= QUAT_NORM_EPSILON) return IDENTITY
        val inv = 1.0 / len
        return Quat(w * inv, x * inv, y * inv, z * inv)
    }

    /** Alias preserved for existing viewer callers. */
    fun normalize(): Quat = normalized()

    fun conjugate(): Quat = Quat(w, -x, -y, -z)

    operator fun times(other: Quat): Quat = Quat(
        w = w * other.w - x * other.x - y * other.y - z * other.z,
        x = w * other.x + x * other.w + y * other.z - z * other.y,
        y = w * other.y - x * other.z + y * other.w + z * other.x,
        z = w * other.z + x * other.y - y * other.x + z * other.w
    )

    fun dot(other: Quat): Double = w * other.w + x * other.x + y * other.y + z * other.z

    /**
     * Rotates vector [v] by this quaternion (`q * (0, v) * q*`).
     */
    fun rotate(v: Vec3): Vec3 {
        val q = normalized()
        val u = Vec3(q.x, q.y, q.z)
        val t = u.cross(v) * 2.0
        return v + t * q.w + u.cross(t)
    }

    /**
     * Shortest-arc spherical linear interpolation; falls back to nlerp for tiny angles.
     */
    fun slerp(other: Quat, t: Double): Quat {
        val a = normalized()
        var b = other.normalized()
        if (t <= 0.0) return a
        if (t >= 1.0) return b

        var cosHalfTheta = a.dot(b)
        if (cosHalfTheta < 0.0) {
            b = Quat(-b.w, -b.x, -b.y, -b.z)
            cosHalfTheta = -cosHalfTheta
        }

        if (cosHalfTheta > SLERP_DOT_THRESHOLD) {
            return Quat(
                w = a.w + (b.w - a.w) * t,
                x = a.x + (b.x - a.x) * t,
                y = a.y + (b.y - a.y) * t,
                z = a.z + (b.z - a.z) * t
            ).normalized()
        }

        val halfTheta = acos(cosHalfTheta.coerceIn(-1.0, 1.0))
        val sinHalfTheta = sin(halfTheta)
        if (sinHalfTheta <= QUAT_NORM_EPSILON) return a

        val ratioA = sin((1.0 - t) * halfTheta) / sinHalfTheta
        val ratioB = sin(t * halfTheta) / sinHalfTheta
        return Quat(
            w = a.w * ratioA + b.w * ratioB,
            x = a.x * ratioA + b.x * ratioB,
            y = a.y * ratioA + b.y * ratioB,
            z = a.z * ratioA + b.z * ratioB
        ).normalized()
    }

    /** Float-weight overload preserved for viewer callers. */
    fun slerp(other: Quat, t: Float): Quat = slerp(other, t.toDouble())

    /**
     * Shortest geodesic rotation angle in radians in `[0, PI]`, treating `q` and `-q` identically.
     */
    fun angleTo(other: Quat): Double {
        val a = normalized()
        val b = other.normalized()
        val rel = a.conjugate() * b
        val vecNorm = sqrt(rel.x * rel.x + rel.y * rel.y + rel.z * rel.z)
        return 2.0 * atan2(vecNorm, abs(rel.w))
    }

    /**
     * Converts this unit quaternion to row-major [Mat3] matching CONTRACT `frames` and
     * `SensorManager.getRotationMatrixFromVector`.
     */
    fun toMat3(): Mat3 {
        val q = normalized()
        val xx = q.x * q.x
        val yy = q.y * q.y
        val zz = q.z * q.z
        val xy = q.x * q.y
        val xz = q.x * q.z
        val yz = q.y * q.z
        val wx = q.w * q.x
        val wy = q.w * q.y
        val wz = q.w * q.z

        return Mat3(
            m00 = 1.0 - 2.0 * (yy + zz), m01 = 2.0 * (xy - wz), m02 = 2.0 * (xz + wy),
            m10 = 2.0 * (xy + wz), m11 = 1.0 - 2.0 * (xx + zz), m12 = 2.0 * (yz - wx),
            m20 = 2.0 * (xz - wy), m21 = 2.0 * (yz + wx), m22 = 1.0 - 2.0 * (xx + yy)
        )
    }

    /** Row-major FloatArray alias preserved for existing GL viewer callers. */
    fun toMatrix(): FloatArray = toMat3().toRowMajorFloatArray()

    companion object {
        val IDENTITY = Quat(1.0, 0.0, 0.0, 0.0)

        fun fromAxisAngle(axis: Vec3, angleRad: Double): Quat {
            val unitAxis = axis.normalized()
            if (unitAxis == Vec3.ZERO) return IDENTITY
            val half = angleRad * HALF_ANGLE_FACTOR
            val s = sin(half)
            return Quat(
                w = cos(half),
                x = unitAxis.x * s,
                y = unitAxis.y * s,
                z = unitAxis.z * s
            ).normalized()
        }

        /**
         * Shepperd's method selecting the largest of `{trace, m00, m11, m22}` for
         * full numerical stability even when `trace` is near `-1`.
         */
        fun fromMat3(m: Mat3): Quat {
            val trace = m.m00 + m.m11 + m.m22
            val q = when {
                trace >= m.m00 && trace >= m.m11 && trace >= m.m22 -> {
                    val s = sqrt((trace + 1.0).coerceAtLeast(0.0)) * SHEPPERD_TWO
                    Quat(
                        w = SHEPPERD_QUARTER * s,
                        x = (m.m21 - m.m12) / s,
                        y = (m.m02 - m.m20) / s,
                        z = (m.m10 - m.m01) / s
                    )
                }
                m.m00 >= m.m11 && m.m00 >= m.m22 -> {
                    val s = sqrt((1.0 + m.m00 - m.m11 - m.m22).coerceAtLeast(0.0)) * SHEPPERD_TWO
                    Quat(
                        w = (m.m21 - m.m12) / s,
                        x = SHEPPERD_QUARTER * s,
                        y = (m.m01 + m.m10) / s,
                        z = (m.m02 + m.m20) / s
                    )
                }
                m.m11 >= m.m22 -> {
                    val s = sqrt((1.0 + m.m11 - m.m00 - m.m22).coerceAtLeast(0.0)) * SHEPPERD_TWO
                    Quat(
                        w = (m.m02 - m.m20) / s,
                        x = (m.m01 + m.m10) / s,
                        y = SHEPPERD_QUARTER * s,
                        z = (m.m12 + m.m21) / s
                    )
                }
                else -> {
                    val s = sqrt((1.0 + m.m22 - m.m00 - m.m11).coerceAtLeast(0.0)) * SHEPPERD_TWO
                    Quat(
                        w = (m.m10 - m.m01) / s,
                        x = (m.m02 + m.m20) / s,
                        y = (m.m12 + m.m21) / s,
                        z = SHEPPERD_QUARTER * s
                    )
                }
            }
            return q.normalized()
        }

        /** FloatArray overload preserved for existing viewer callers. */
        fun fromMatrix(m: FloatArray): Quat = fromMat3(Mat3.fromRowMajor(m))
    }
}
