package app.spherecam.ui.settings.camera

import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.camera.Camera2Controller
import app.spherecam.camera.CameraCapabilities
import app.spherecam.camera.CameraMetadataLabels
import app.spherecam.camera.CameraUnavailableException
import app.spherecam.camera.CameraUnavailableReason
import app.spherecam.camera.ControllerState
import app.spherecam.camera.LiveInfo
import app.spherecam.camera.ResolvedCamera
import app.spherecam.core.camera.CameraGeometry
import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.settings.GridDensity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class CameraCheckUiState(
    val isLoading: Boolean = true,
    val resolvedCamera: ResolvedCamera? = null,
    val plannedFrameCount: Int = 0,
    val equivalent35mm: Double? = null,
    val noSuitableCamera: Boolean = false,
    val errorReason: CameraUnavailableReason? = null
)

class CameraCheckViewModel(
    private val cameraManager: CameraManager,
    private val defaultDispatcher: CoroutineDispatcher
) : ViewModel() {

    val controller = Camera2Controller(cameraManager)
    val controllerState: StateFlow<ControllerState> = controller.state
    val liveInfo: StateFlow<LiveInfo> = controller.live

    private val _uiState = MutableStateFlow(CameraCheckUiState())
    val uiState: StateFlow<CameraCheckUiState> = _uiState.asStateFlow()

    private var openJob: Job? = null

    fun onStart() {
        if (openJob?.isActive == true) return
        openJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, noSuitableCamera = false, errorReason = null) }
            try {
                val analysis = withContext(defaultDispatcher) {
                    val desc = CameraCapabilities.pickMain(cameraManager) ?: return@withContext null
                    val resolved = CameraCapabilities.resolve(desc)
                    val plannedCount = GridPlanner.plan(
                        portraitHFovDeg = resolved.portraitHFovDeg,
                        portraitVFovDeg = resolved.portraitVFovDeg,
                        density = GridDensity.NORMAL
                    ).nodes.size
                    val focalMm = desc.candidate.focalLengthsMm.firstOrNull()
                    val phys = desc.physicalSize
                    val eq35 = if (focalMm != null && focalMm > 0.0 && phys != null && phys.first > 0.0 && phys.second > 0.0) {
                        CameraGeometry.equivalentFocal35mm(focalMm, phys.first, phys.second)
                    } else {
                        null
                    }
                    Triple(resolved, plannedCount, eq35)
                }

                if (analysis == null) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            resolvedCamera = null,
                            noSuitableCamera = true
                        )
                    }
                    return@launch
                }

                val (resolved, plannedCount, eq35) = analysis
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        resolvedCamera = resolved,
                        plannedFrameCount = plannedCount,
                        equivalent35mm = eq35,
                        noSuitableCamera = false,
                        errorReason = null
                    )
                }
                controller.open(resolved.description)
            } catch (ce: CancellationException) {
                throw ce
            } catch (unavailable: CameraUnavailableException) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorReason = unavailable.reason
                    )
                }
            } catch (_: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorReason = CameraUnavailableReason.UNKNOWN
                    )
                }
            }
        }
    }

    fun onStop() {
        openJob?.cancel()
        openJob = null
        controller.close()
    }

    override fun onCleared() {
        onStop()
        super.onCleared()
    }

    fun buildReportText(state: CameraCheckUiState, live: LiveInfo): String {
        val resolved = state.resolvedCamera ?: return ""
        val desc = resolved.description
        val intr = resolved.intrinsics
        val eq35Text = state.equivalent35mm?.let {
            String.format(Locale.US, "%.2f mm", it)
        } ?: "n/a"

        return buildString {
            appendLine("cameraId: ${desc.candidate.id}")
            appendLine("eq35mm: $eq35Text")
            appendLine("hardwareLevel: ${hardwareLevelName(desc.hardwareLevel)}")
            appendLine("stillSize: ${resolved.stillSize.width} x ${resolved.stillSize.height}")
            appendLine("previewSize: ${resolved.previewSize.width} x ${resolved.previewSize.height}")
            appendLine(
                String.format(
                    Locale.US,
                    "intrinsics: fx=%.1f fy=%.1f cx=%.1f cy=%.1f (%s)",
                    intr.fx,
                    intr.fy,
                    intr.cx,
                    intr.cy,
                    intr.source.name
                )
            )
            appendLine(
                String.format(
                    Locale.US,
                    "fovStored: H=%.2f° V=%.2f°",
                    resolved.hfovDeg,
                    resolved.vfovDeg
                )
            )
            appendLine(
                String.format(
                    Locale.US,
                    "fovPortrait: H=%.2f° V=%.2f°",
                    resolved.portraitHFovDeg,
                    resolved.portraitVFovDeg
                )
            )
            appendLine("plannedFrames (NORMAL): ${state.plannedFrameCount}")
            appendLine("timestampSource: ${timestampSourceName(desc.timestampSource)}")
            appendLine("awbLockAvailable: ${desc.awbLockAvailable}")
            appendLine("oisModes: ${formatOisModes(desc.oisModes)}")
            appendLine("distortionModes: ${formatDistortionModes(desc.distortionModes)}")
            appendLine(
                "live: exp=${CameraMetadataLabels.formatExposureFraction(live.exposureTimeNs)}, " +
                    "iso=${if (live.iso > 0) live.iso else "—"}, " +
                    "AE=${CameraMetadataLabels.aeStateName(live.aeState)}, " +
                    "AF=${CameraMetadataLabels.afStateName(live.afState)}, " +
                    "AWB=${CameraMetadataLabels.awbStateName(live.awbState)}"
            )
        }.trimEnd()
    }

    private fun hardwareLevelName(level: Int): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL
        ) {
            return "EXTERNAL"
        }
        return when (level) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            else -> "UNKNOWN($level)"
        }
    }

    private fun timestampSourceName(source: Int): String = when (source) {
        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
        else -> "UNKNOWN($source)"
    }

    private fun formatOisModes(modes: IntArray): String {
        if (modes.isEmpty()) return "none"
        return modes.joinToString(", ") { mode ->
            when (mode) {
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF -> "OFF"
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON -> "ON"
                else -> "MODE($mode)"
            }
        }
    }

    private fun formatDistortionModes(modes: IntArray): String {
        if (modes.isEmpty()) return "unsupported"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return "unsupported"
        return modes.joinToString(", ") { mode ->
            when (mode) {
                CameraMetadata.DISTORTION_CORRECTION_MODE_OFF -> "OFF"
                CameraMetadata.DISTORTION_CORRECTION_MODE_FAST -> "FAST"
                CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
                else -> "MODE($mode)"
            }
        }
    }

    class Factory(
        private val cameraManager: CameraManager,
        private val defaultDispatcher: CoroutineDispatcher
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return CameraCheckViewModel(cameraManager, defaultDispatcher) as T
        }
    }
}
