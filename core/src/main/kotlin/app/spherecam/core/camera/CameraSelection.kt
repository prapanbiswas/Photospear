package app.spherecam.core.camera

import kotlin.math.abs

data class CameraCandidate(
    val id: String,
    val facingBack: Boolean,
    val backwardCompatible: Boolean,
    val focalLengthsMm: DoubleArray,
    val physW: Double,
    val physH: Double,
    val pixelW: Int,
    val pixelH: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraCandidate) return false
        return id == other.id &&
            facingBack == other.facingBack &&
            backwardCompatible == other.backwardCompatible &&
            focalLengthsMm.contentEquals(other.focalLengthsMm) &&
            physW == other.physW &&
            physH == other.physH &&
            pixelW == other.pixelW &&
            pixelH == other.pixelH
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + facingBack.hashCode()
        result = 31 * result + backwardCompatible.hashCode()
        result = 31 * result + focalLengthsMm.contentHashCode()
        result = 31 * result + physW.hashCode()
        result = 31 * result + physH.hashCode()
        result = 31 * result + pixelW
        result = 31 * result + pixelH
        return result
    }
}

/**
 * Selects the main wide back camera suitable for spherical panorama capture.
 */
object CameraSelection {

    fun selectMainBackCamera(candidates: List<CameraCandidate>): CameraCandidate? {
        val minPixels = MIN_SENSOR_PIXELS.toLong()
        val eligible = candidates.filter { candidate ->
            candidate.facingBack &&
                candidate.backwardCompatible &&
                candidate.pixelW > 0 &&
                candidate.pixelH > 0 &&
                (candidate.pixelW.toLong() * candidate.pixelH.toLong()) >= minPixels
        }
        if (eligible.isEmpty()) return null

        val withMetrics = eligible.filter {
            it.focalLengthsMm.isNotEmpty() &&
                it.focalLengthsMm[0] > 0.0 &&
                it.physW > 0.0 &&
                it.physH > 0.0
        }

        if (withMetrics.isNotEmpty()) {
            return withMetrics.minWith(
                compareBy<CameraCandidate> {
                    val eq35 = CameraGeometry.equivalentFocal35mm(
                        focalMm = it.focalLengthsMm[0],
                        physW = it.physW,
                        physH = it.physH
                    )
                    abs(eq35 - MAIN_CAMERA_TARGET_EQ35_MM)
                }
                    .thenByDescending { it.pixelW.toLong() * it.pixelH.toLong() }
                    .thenBy { it.id }
            )
        }

        return eligible.minWith(
            compareByDescending<CameraCandidate> { it.pixelW.toLong() * it.pixelH.toLong() }
                .thenBy { it.id }
        )
    }
}
