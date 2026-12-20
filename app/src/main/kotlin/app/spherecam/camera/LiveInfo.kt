package app.spherecam.camera

import android.hardware.camera2.CaptureResult
import kotlin.math.roundToInt

// One second in nanoseconds for shutter fraction formatting.
private const val NS_PER_SECOND = 1_000_000_000.0
private const val EXPOSURE_DECIMALS_THRESHOLD_NS = 500_000_000L

sealed interface ControllerState {
    data object Closed : ControllerState
    data object Opening : ControllerState
    data object Previewing : ControllerState
    data class Error(val reason: CameraUnavailableReason) : ControllerState
}

/**
 * Throttled live Camera2 capture metadata snapshot emitted from repeating preview completions.
 */
data class LiveInfo(
    val exposureTimeNs: Long = 0L,
    val iso: Int = 0,
    val aeState: Int = 0,
    val afState: Int = 0,
    val awbState: Int = 0,
    val focusDistanceDiopters: Float = 0f
)

object CameraMetadataLabels {

    fun formatExposureFraction(exposureTimeNs: Long): String {
        if (exposureTimeNs <= 0L) return "—"
        if (exposureTimeNs >= EXPOSURE_DECIMALS_THRESHOLD_NS) {
            val sec = exposureTimeNs / NS_PER_SECOND
            return String.format(java.util.Locale.US, "%.2f s", sec)
        }
        val denom = (NS_PER_SECOND / exposureTimeNs.toDouble()).roundToInt().coerceAtLeast(1)
        return "1/$denom s"
    }

    fun aeStateName(state: Int): String = when (state) {
        CaptureResult.CONTROL_AE_STATE_INACTIVE -> "INACTIVE"
        CaptureResult.CONTROL_AE_STATE_SEARCHING -> "SEARCHING"
        CaptureResult.CONTROL_AE_STATE_CONVERGED -> "CONVERGED"
        CaptureResult.CONTROL_AE_STATE_LOCKED -> "LOCKED"
        CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> "FLASH_REQUIRED"
        CaptureResult.CONTROL_AE_STATE_PRECAPTURE -> "PRECAPTURE"
        else -> "UNKNOWN($state)"
    }

    fun afStateName(state: Int): String = when (state) {
        CaptureResult.CONTROL_AF_STATE_INACTIVE -> "INACTIVE"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "PASSIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "PASSIVE_FOCUSED"
        CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "ACTIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "NOT_FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "PASSIVE_UNFOCUSED"
        else -> "UNKNOWN($state)"
    }

    fun awbStateName(state: Int): String = when (state) {
        CaptureResult.CONTROL_AWB_STATE_INACTIVE -> "INACTIVE"
        CaptureResult.CONTROL_AWB_STATE_SEARCHING -> "SEARCHING"
        CaptureResult.CONTROL_AWB_STATE_CONVERGED -> "CONVERGED"
        CaptureResult.CONTROL_AWB_STATE_LOCKED -> "LOCKED"
        else -> "UNKNOWN($state)"
    }
}
