package app.spherecam.ui.settings

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.camera.CameraCapabilities
import app.spherecam.camera.HdrSupportStatus
import app.spherecam.core.settings.AppSettings
import app.spherecam.core.settings.GridDensity
import app.spherecam.core.settings.JPEG_QUALITY_USE_PRESET_DEFAULT
import app.spherecam.core.settings.JpegQualityRule
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.data.SessionLibrary
import app.spherecam.data.SettingsRepository
import app.spherecam.data.StorageStats
import app.spherecam.data.StorageUsage
import app.spherecam.diagnostics.DiagnosticsExporter
import app.spherecam.diagnostics.DiagnosticsPreview
import app.spherecam.stitch.StitchClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DiagnosticsUiState(
    val isLoadingPreview: Boolean = false,
    val isExporting: Boolean = false,
    val preview: DiagnosticsPreview? = null
)

data class SettingsUiState(
    val isLoading: Boolean = true,
    val settings: AppSettings = AppSettings(),
    val storageStats: StorageStats = StorageStats(),
    val isMeasuringStorage: Boolean = true,
    val isDeletingRawFrames: Boolean = false,
    val errorMessage: String? = null,
    val hdrSupported: Boolean = true,
    val hdrSupportStatus: HdrSupportStatus = HdrSupportStatus.MANUAL_SENSOR,
    val diagnosticsPreview: DiagnosticsPreview? = null,
    val isLoadingDiagnosticsPreview: Boolean = false,
    val isExportingDiagnostics: Boolean = false
)

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val storageUsage: StorageUsage,
    private val stitchClient: StitchClient? = null,
    private val cameraManager: CameraManager? = null,
    private val diagnosticsExporter: DiagnosticsExporter? = null,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val storageStatsFlow = MutableStateFlow(StorageStats())
    private val measuringStorageFlow = MutableStateFlow(true)
    private val deletingRawFlow = MutableStateFlow(false)
    private val errorFlow = MutableStateFlow<String?>(null)
    private val hdrSupportStatusFlow = MutableStateFlow(HdrSupportStatus.MANUAL_SENSOR)
    private val diagnosticsFlow = MutableStateFlow(DiagnosticsUiState())

    val uiState: StateFlow<SettingsUiState> = combine(
        combine(
            settingsRepository.settings,
            storageStatsFlow,
            measuringStorageFlow,
            deletingRawFlow,
            errorFlow
        ) { settings, storage, isMeasuring, isDeleting, error ->
            SettingsUiState(
                isLoading = false,
                settings = settings,
                storageStats = storage,
                isMeasuringStorage = isMeasuring,
                isDeletingRawFrames = isDeleting,
                errorMessage = error
            )
        },
        combine(
            hdrSupportStatusFlow,
            diagnosticsFlow
        ) { hdrStatus, diag -> hdrStatus to diag }
    ) { base, (hdrStatus, diag) ->
        base.copy(
            hdrSupported = hdrStatus != HdrSupportStatus.UNSUPPORTED,
            hdrSupportStatus = hdrStatus,
            diagnosticsPreview = diag.preview,
            isLoadingDiagnosticsPreview = diag.isLoadingPreview,
            isExportingDiagnostics = diag.isExporting
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = SettingsUiState()
    )

    init {
        refreshStorageUsage()
        inspectHdrCapability()
    }

    private fun inspectHdrCapability() {
        val manager = cameraManager ?: return
        viewModelScope.launch {
            val status = withContext(defaultDispatcher) {
                runCatching { CameraCapabilities.inspectMainHdrSupport(manager).status }
                    .getOrDefault(HdrSupportStatus.UNSUPPORTED)
            }
            hdrSupportStatusFlow.value = status
        }
    }

    fun refreshStorageUsage() {
        viewModelScope.launch {
            measuringStorageFlow.value = true
            try {
                storageStatsFlow.value = storageUsage.measure()
                errorFlow.value = null
            } catch (t: Throwable) {
                errorFlow.value = t.message
            } finally {
                measuringStorageFlow.value = false
            }
        }
    }

    fun setAwbLock(enabled: Boolean) {
        updateSettings { copy(awbLock = enabled) }
    }

    fun setHdrEnabled(enabled: Boolean) {
        updateSettings { copy(hdrEnabled = enabled) }
    }

    fun setGridDensity(density: GridDensity) {
        updateSettings { copy(gridDensity = density) }
    }

    fun setHaptics(enabled: Boolean) {
        updateSettings { copy(haptics = enabled) }
    }

    fun setShutterSound(enabled: Boolean) {
        updateSettings { copy(shutterSound = enabled) }
    }

    fun setDefaultPreset(preset: QualityPreset) {
        updateSettings {
            copy(
                defaultPreset = preset,
                jpegQuality = JpegQualityRule.clampOrDefault(preset, jpegQuality)
            )
        }
    }

    fun setJpegQuality(quality: Int) {
        updateSettings {
            copy(jpegQuality = JpegQualityRule.clampOrDefault(defaultPreset, quality))
        }
    }

    fun resetJpegQualityToPresetDefault() {
        updateSettings { copy(jpegQuality = JPEG_QUALITY_USE_PRESET_DEFAULT) }
    }

    fun setKeepRawFrames(enabled: Boolean) {
        updateSettings { copy(keepRawFrames = enabled) }
    }

    fun setStitchOnlyCharging(enabled: Boolean) {
        updateSettings { copy(stitchOnlyCharging = enabled) }
        stitchClient?.updateStitchOnlyCharging(enabled)
    }

    fun setLocationTagging(enabled: Boolean) {
        updateSettings { copy(locationTagging = enabled) }
    }

    fun setViewerGyroDefault(enabled: Boolean) {
        updateSettings { copy(viewerGyroDefault = enabled) }
    }

    fun prepareDiagnosticsShare(onError: (String?) -> Unit) {
        val exporter = diagnosticsExporter ?: return
        if (diagnosticsFlow.value.isLoadingPreview || diagnosticsFlow.value.isExporting) return
        viewModelScope.launch {
            diagnosticsFlow.value = diagnosticsFlow.value.copy(isLoadingPreview = true)
            try {
                val preview = exporter.previewContents()
                diagnosticsFlow.value = DiagnosticsUiState(
                    isLoadingPreview = false,
                    isExporting = false,
                    preview = preview
                )
            } catch (t: Throwable) {
                diagnosticsFlow.value = DiagnosticsUiState()
                onError(t.message)
            }
        }
    }

    fun dismissDiagnosticsDialog() {
        diagnosticsFlow.value = DiagnosticsUiState()
    }

    fun exportAndShareDiagnostics(
        chooserTitle: String,
        onReady: (Intent) -> Unit,
        onError: (String?) -> Unit
    ) {
        val exporter = diagnosticsExporter ?: return
        if (diagnosticsFlow.value.isExporting) return
        viewModelScope.launch {
            diagnosticsFlow.value = diagnosticsFlow.value.copy(isExporting = true)
            try {
                val intent = exporter.createShareIntent(chooserTitle)
                diagnosticsFlow.value = DiagnosticsUiState()
                onReady(intent)
            } catch (t: Throwable) {
                diagnosticsFlow.value = DiagnosticsUiState()
                onError(t.message)
            }
        }
    }

    fun deleteRawFramesOfStitchedSpheres(onComplete: (Long) -> Unit) {
        if (deletingRawFlow.value) return
        viewModelScope.launch {
            deletingRawFlow.value = true
            try {
                val beforeRaw = storageStatsFlow.value.stitchedRawBytes
                val afterStats = storageUsage.deleteRawFramesOfStitchedSpheres()
                storageStatsFlow.value = afterStats
                val freed = (beforeRaw - afterStats.stitchedRawBytes).coerceAtLeast(0L)
                onComplete(freed)
            } catch (t: Throwable) {
                errorFlow.value = t.message
            } finally {
                deletingRawFlow.value = false
            }
        }
    }

    private fun updateSettings(transform: AppSettings.() -> AppSettings) {
        viewModelScope.launch {
            try {
                settingsRepository.update(transform)
            } catch (t: Throwable) {
                errorFlow.value = t.message
            }
        }
    }

    class Factory(
        private val appContext: Context,
        private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        @Suppress("UNUSED_PARAMETER") private val sessionLibrary: SessionLibrary? = null,
        private val stitchClient: StitchClient? = null,
        private val cameraManager: CameraManager? = null,
        private val settingsRepository: SettingsRepository? = null,
        private val diagnosticsExporter: DiagnosticsExporter? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(
                settingsRepository = settingsRepository ?: SettingsRepository(appContext),
                storageUsage = StorageUsage(appContext, ioDispatcher),
                stitchClient = stitchClient,
                cameraManager = cameraManager,
                diagnosticsExporter = diagnosticsExporter
            ) as T
        }
    }
}
