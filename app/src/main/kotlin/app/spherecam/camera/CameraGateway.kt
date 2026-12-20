package app.spherecam.camera

import android.view.Surface
import app.spherecam.core.camera.PixelSize
import app.spherecam.core.capture.ShutterPort
import app.spherecam.core.session.CameraBootstrapSpec
import app.spherecam.core.session.CameraSection
import app.spherecam.core.session.SessionBootstrap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class CaptureOptions(
    val awbLock: Boolean,
    val hdr: Boolean,
    val jpegQuality: Int
)

data class CameraInfo(
    val cameraId: String,
    val sensorOrientation: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val fxPx: Double,
    val fyPx: Double,
    val cxPx: Double,
    val cyPx: Double,
    val intrinsicsSource: String,
    val hfovDeg: Double,
    val vfovDeg: Double,
    val portraitHFovDeg: Double,
    val portraitVFovDeg: Double
) {
    fun toSection(): CameraSection = CameraSection(
        cameraId = cameraId,
        sensorOrientation = sensorOrientation,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        fxPx = fxPx,
        fyPx = fyPx,
        cxPx = cxPx,
        cyPx = cyPx,
        intrinsicsSource = SessionBootstrap.parseIntrinsicsSource(intrinsicsSource),
        hfovDeg = hfovDeg,
        vfovDeg = vfovDeg
    )

    fun toBootstrapSpec(): CameraBootstrapSpec = CameraBootstrapSpec(
        cameraId = cameraId,
        sensorOrientation = sensorOrientation,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        fxPx = fxPx,
        fyPx = fyPx,
        cxPx = cxPx,
        cyPx = cyPx,
        intrinsicsSource = SessionBootstrap.parseIntrinsicsSource(intrinsicsSource),
        hfovDeg = hfovDeg,
        vfovDeg = vfovDeg,
        portraitHFovDeg = portraitHFovDeg,
        portraitVFovDeg = portraitVFovDeg
    )
}

enum class CameraUnavailableReason {
    NO_PERMISSION,
    NO_CAMERA,
    IN_USE,
    DISABLED,
    UNKNOWN
}

class CameraUnavailableException(
    val reason: CameraUnavailableReason,
    cause: Throwable? = null
) : Exception(reason.name, cause)

private val NullPreviewSizeFlow: StateFlow<PixelSize?> = MutableStateFlow(null)
private val NoCameraErrorFlow: StateFlow<CameraUnavailableReason?> = MutableStateFlow(null)
private val DefaultLiveIsoFlow: StateFlow<Int> = MutableStateFlow(100)

interface CameraGateway : ShutterPort {
    suspend fun open(options: CaptureOptions): CameraInfo
    val liveExposureTimeNs: StateFlow<Long>
    val liveIso: StateFlow<Int>
        get() = DefaultLiveIsoFlow
    val previewSize: StateFlow<PixelSize?>
        get() = NullPreviewSizeFlow
    val awbLockedActual: Boolean
        get() = false
    val hdrSupportedActual: Boolean
        get() = false
    val cameraError: StateFlow<CameraUnavailableReason?>
        get() = NoCameraErrorFlow
    fun setPreviewSurface(surface: Surface?) {}
    suspend fun beginCapture() {}
    fun endCapture() {}
    fun close()
}
