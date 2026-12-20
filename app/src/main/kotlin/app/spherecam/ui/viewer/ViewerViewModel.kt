package app.spherecam.ui.viewer

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.BuildConfig
import app.spherecam.FeatureFlags
import app.spherecam.R
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionStore
import app.spherecam.core.session.SessionSummary
import app.spherecam.core.settings.JPEG_QUALITY_USE_PRESET_DEFAULT
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.core.stitch.StitchMessages
import app.spherecam.core.stitch.StitchReport
import app.spherecam.core.stitch.StitchReportParser
import app.spherecam.core.stitch.StitchWarningNotice
import app.spherecam.core.viewer.CropResolution
import app.spherecam.core.viewer.GpanoMetadata
import app.spherecam.data.MediaStoreExporter
import app.spherecam.data.SessionLibrary
import app.spherecam.data.SettingsRepository
import app.spherecam.data.ShareHelper
import app.spherecam.sensors.OrientationProvider
import app.spherecam.sensors.OrientationSample
import app.spherecam.sensors.SensorKind
import app.spherecam.stitch.EnqueueResult
import app.spherecam.stitch.StitchEnqueuer
import app.spherecam.viewer.gl.PanoSource
import app.spherecam.viewer.gl.TextureLoader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val OUTPUT_PANO_REL = "out/pano.jpg"

data class ViewerUiState(
    val isLoading: Boolean = true,
    val source: PanoSource? = null,
    val sessionSummary: SessionSummary? = null,
    val fullResPath: String? = null,
    val mediaUri: String? = null,
    val presetName: String? = null,
    val defaultPreset: QualityPreset = QualityPreset.HIGH,
    val defaultJpegQualitySetting: Int = JPEG_QUALITY_USE_PRESET_DEFAULT,
    val canOpenFullRes: Boolean = false,
    val showSaveToPhotos: Boolean = false,
    val canRestitch: Boolean = false,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val fileSizeBytes: Long = 0L,
    val gpano: GpanoMetadata? = null,
    val cropResolution: CropResolution.Supported? = null,
    val isTextureUploaded: Boolean = false,
    val sensorKind: SensorKind = SensorKind.NONE,
    val initialGyroDefault: Boolean = false,
    val showFirstRunHint: Boolean = false,
    @StringRes val errorRes: Int? = null,
    val errorDetail: String? = null,
    val fps: Int = 0,
    val stitchReport: StitchReport? = null,
    val reportWarnings: List<StitchWarningNotice> = emptyList()
)

sealed interface ViewerEvent {
    data class LaunchShare(val intent: Intent) : ViewerEvent
    data class LaunchIntent(val intent: Intent, @StringRes val fallbackMessageRes: Int) : ViewerEvent
    data class ShowMessage(@StringRes val messageRes: Int, val arg: String? = null) : ViewerEvent
}

class ViewerViewModel(
    private val sessionId: String,
    private val sessionLibrary: SessionLibrary,
    private val sessionStore: SessionStore,
    private val mediaStoreExporter: MediaStoreExporter,
    private val stitchEnqueuer: StitchEnqueuer?,
    private val textureLoader: TextureLoader,
    private val orientationProvider: OrientationProvider,
    private val settingsRepository: SettingsRepository,
    private val shareHelper: ShareHelper,
    private val ioDispatcher: CoroutineDispatcher,
    private val apiLevel: Int = Build.VERSION.SDK_INT
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ViewerUiState(sensorKind = orientationProvider.sensorKind)
    )
    val uiState: StateFlow<ViewerUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ViewerEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<ViewerEvent> = _events.asSharedFlow()

    val orientationSamples: Flow<OrientationSample> = orientationProvider.samples()

    private var surfaceMaxTextureSize: Int? = null
    private var bitmapSink: ((Bitmap, Boolean) -> Unit)? = null
    private var inspectAndDecodeJob: Job? = null

    init {
        loadPreferences()
        observeSessionSource()
    }

    private fun loadPreferences() {
        viewModelScope.launch {
            val prefs = settingsRepository.viewerPreferences.first()
            _uiState.update {
                it.copy(
                    initialGyroDefault = prefs.viewerGyroDefault &&
                        orientationProvider.sensorKind != SensorKind.NONE,
                    showFirstRunHint = prefs.lastSeenVersion.isEmpty()
                )
            }
            settingsRepository.settings.collect { settings ->
                _uiState.update {
                    it.copy(
                        defaultPreset = settings.defaultPreset,
                        defaultJpegQualitySetting = settings.jpegQuality
                    )
                }
            }
        }
    }

    private fun observeSessionSource() {
        viewModelScope.launch {
            sessionLibrary.sessions.collect { sessions ->
                val session = sessions.firstOrNull { it.sessionId == sessionId }
                if (session == null || session.status != SessionStatus.DONE) {
                    setError(R.string.viewer_nothing_to_show, null)
                    return@collect
                }
                val proxyPath = session.viewerProxyPath
                val (resolvedFullRes, report) = withContext(ioDispatcher) {
                    val sessionDir = sessionStore.sessionDir(sessionId)
                    val full = File(sessionDir, OUTPUT_PANO_REL)
                        .takeIf { it.isFile && it.length() > 0L }
                        ?.absolutePath
                        ?: proxyPath
                    val parsedReport = StitchReportParser.readFromSessionDir(sessionDir)
                    full to parsedReport
                }
                val warnings = report?.let {
                    StitchMessages.forReportWarnings(it.warnings, it.uncoveredFraction)
                }.orEmpty()
                _uiState.update {
                    it.copy(
                        stitchReport = report,
                        reportWarnings = warnings
                    )
                }
                if (!proxyPath.isNullOrBlank()) {
                    setResolvedSource(PanoSource.FileSource(proxyPath), session, resolvedFullRes)
                } else {
                    setError(R.string.viewer_nothing_to_show, null)
                }
            }
        }
    }

    private fun setResolvedSource(
        source: PanoSource,
        summary: SessionSummary?,
        fullResPath: String?
    ) {
        val canOpenFull = !fullResPath.isNullOrBlank() || !summary?.mediaUri.isNullOrBlank()
        val showSaveToPhotos = apiLevel < Build.VERSION_CODES.Q &&
            summary != null &&
            !fullResPath.isNullOrBlank()
        val canRestitch = FeatureFlags.STITCHING &&
            stitchEnqueuer != null &&
            summary != null &&
            summary.status == SessionStatus.DONE

        val current = _uiState.value
        if (current.source == source &&
            current.sessionSummary == summary &&
            current.fullResPath == fullResPath &&
            current.errorRes == null &&
            current.errorDetail == null
        ) {
            _uiState.update {
                it.copy(
                    mediaUri = summary?.mediaUri,
                    presetName = summary?.preset,
                    canOpenFullRes = canOpenFull,
                    showSaveToPhotos = showSaveToPhotos,
                    canRestitch = canRestitch
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                isLoading = true,
                source = source,
                sessionSummary = summary,
                fullResPath = fullResPath,
                mediaUri = summary?.mediaUri,
                presetName = summary?.preset,
                canOpenFullRes = canOpenFull,
                showSaveToPhotos = showSaveToPhotos,
                canRestitch = canRestitch,
                cropResolution = null,
                isTextureUploaded = false,
                errorRes = null,
                errorDetail = null
            )
        }
        startInspectAndDecodeIfReady()
    }

    private fun setError(@StringRes errorRes: Int, detail: String?) {
        inspectAndDecodeJob?.cancel()
        _uiState.update {
            it.copy(
                isLoading = false,
                source = null,
                isTextureUploaded = false,
                errorRes = errorRes,
                errorDetail = detail
            )
        }
    }

    fun onSurfaceReady(maxTextureSize: Int, deliverBitmap: (Bitmap, Boolean) -> Unit) {
        surfaceMaxTextureSize = maxTextureSize
        bitmapSink = deliverBitmap
        _uiState.update { it.copy(isTextureUploaded = false) }
        startInspectAndDecodeIfReady()
    }

    fun detachSurface() {
        bitmapSink = null
        inspectAndDecodeJob?.cancel()
    }

    fun onTextureUploaded() {
        _uiState.update { it.copy(isLoading = false, isTextureUploaded = true) }
    }

    fun onRendererError(message: String) {
        inspectAndDecodeJob?.cancel()
        _uiState.update {
            it.copy(
                isLoading = false,
                isTextureUploaded = false,
                errorRes = null,
                errorDetail = message
            )
        }
    }

    fun onFpsUpdated(fps: Int) {
        if (_uiState.value.fps != fps) {
            _uiState.update { it.copy(fps = fps) }
        }
    }

    fun dismissFirstRunHint() {
        if (!_uiState.value.showFirstRunHint) return
        _uiState.update { it.copy(showFirstRunHint = false) }
        viewModelScope.launch {
            settingsRepository.setLastSeenVersion(BuildConfig.VERSION_NAME)
        }
    }

    fun onGyroToggled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setViewerGyroDefault(enabled)
        }
    }

    fun shareCurrentSphere(chooserTitle: String) {
        val state = _uiState.value
        val source = state.source ?: return
        viewModelScope.launch {
            try {
                val intent = shareHelper.createShareIntent(
                    source = source,
                    mediaUri = state.mediaUri,
                    chooserTitle = chooserTitle
                )
                _events.emit(ViewerEvent.LaunchShare(intent))
            } catch (_: Throwable) {
                _events.emit(ViewerEvent.ShowMessage(R.string.viewer_share_error))
            }
        }
    }

    fun openFullResolution() {
        val state = _uiState.value
        val fallbackPath = state.fullResPath ?: (state.source as? PanoSource.FileSource)?.path
        viewModelScope.launch {
            try {
                val intent = shareHelper.createViewIntent(
                    filePath = fallbackPath,
                    mediaUri = state.mediaUri
                )
                _events.emit(
                    ViewerEvent.LaunchIntent(
                        intent = intent,
                        fallbackMessageRes = R.string.viewer_full_res_no_app
                    )
                )
            } catch (_: Throwable) {
                _events.emit(ViewerEvent.ShowMessage(R.string.viewer_full_res_no_app))
            }
        }
    }

    fun saveToDocumentUri(targetUri: Uri) {
        viewModelScope.launch {
            val result = mediaStoreExporter.exportToDocumentUri(
                sessionId = sessionId,
                targetUri = targetUri
            )
            result.fold(
                onSuccess = { gpanoValid ->
                    if (gpanoValid) {
                        _events.emit(ViewerEvent.ShowMessage(R.string.viewer_save_to_photos_success))
                    } else {
                        _events.emit(ViewerEvent.ShowMessage(R.string.export_warning_gpano_missing))
                    }
                },
                onFailure = {
                    _events.emit(ViewerEvent.ShowMessage(R.string.viewer_save_to_photos_error))
                }
            )
        }
    }

    fun restitch(preset: QualityPreset, jpegQuality: Int, keepBoth: Boolean) {
        val enqueuer = stitchEnqueuer ?: return
        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                enqueuer.enqueue(
                    sessionId = sessionId,
                    preset = preset,
                    jpegQuality = jpegQuality,
                    keepBothOnExport = keepBoth
                )
            }
            when (result) {
                is EnqueueResult.Enqueued ->
                    _events.emit(ViewerEvent.ShowMessage(R.string.gallery_stitch_queued_snackbar))
                is EnqueueResult.Rejected ->
                    _events.emit(
                        ViewerEvent.ShowMessage(
                            R.string.gallery_stitch_rejected_snackbar,
                            result.reason
                        )
                    )
            }
        }
    }

    fun retry() {
        val src = _uiState.value.source
        if (src != null) {
            _uiState.update {
                it.copy(isLoading = true, errorRes = null, errorDetail = null)
            }
            startInspectAndDecodeIfReady()
        } else {
            observeSessionSource()
        }
    }

    private fun startInspectAndDecodeIfReady() {
        val source = _uiState.value.source ?: return
        val maxTex = surfaceMaxTextureSize ?: return
        val sink = bitmapSink ?: return

        inspectAndDecodeJob?.cancel()
        inspectAndDecodeJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorRes = null, errorDetail = null) }
            try {
                val inspection = textureLoader.inspect(source)
                when (val crop = inspection.crop) {
                    CropResolution.Unsupported -> {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                isTextureUploaded = false,
                                imageWidth = inspection.imageWidth,
                                imageHeight = inspection.imageHeight,
                                fileSizeBytes = inspection.fileSizeBytes,
                                gpano = inspection.gpano,
                                cropResolution = null,
                                errorRes = R.string.viewer_unsupported_image,
                                errorDetail = null
                            )
                        }
                        return@launch
                    }
                    is CropResolution.Supported -> {
                        _uiState.update {
                            it.copy(
                                imageWidth = inspection.imageWidth,
                                imageHeight = inspection.imageHeight,
                                fileSizeBytes = inspection.fileSizeBytes,
                                gpano = inspection.gpano,
                                cropResolution = crop
                            )
                        }
                        val bitmap = textureLoader.decode(source = source, maxTextureSize = maxTex)
                        val activeSink = bitmapSink
                        if (activeSink != null && sink == activeSink) {
                            val wrapRepeat = crop.scaleU >= 0.9999f
                            activeSink(bitmap, wrapRepeat)
                        } else if (!bitmap.isRecycled) {
                            bitmap.recycle()
                        }
                    }
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isTextureUploaded = false,
                        errorRes = R.string.viewer_load_error,
                        errorDetail = t.message
                    )
                }
            }
        }
    }

    override fun onCleared() {
        detachSurface()
        super.onCleared()
    }

    class Factory(
        private val sessionId: String,
        private val appContext: Context,
        private val sessionLibrary: SessionLibrary,
        private val sessionStore: SessionStore,
        private val mediaStoreExporter: MediaStoreExporter,
        private val stitchEnqueuer: StitchEnqueuer?,
        private val orientationProvider: OrientationProvider,
        private val ioDispatcher: CoroutineDispatcher
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ViewerViewModel(
                sessionId = sessionId,
                sessionLibrary = sessionLibrary,
                sessionStore = sessionStore,
                mediaStoreExporter = mediaStoreExporter,
                stitchEnqueuer = stitchEnqueuer,
                textureLoader = TextureLoader(ioDispatcher),
                orientationProvider = orientationProvider,
                settingsRepository = SettingsRepository(appContext),
                shareHelper = ShareHelper(appContext, ioDispatcher),
                ioDispatcher = ioDispatcher
            ) as T
        }
    }
}
