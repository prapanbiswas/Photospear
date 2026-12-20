package app.spherecam.ui.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.AppContainer
import app.spherecam.FeatureFlags
import app.spherecam.R
import app.spherecam.camera.CameraGateway
import app.spherecam.camera.CameraInfo
import app.spherecam.camera.CameraUnavailableException
import app.spherecam.camera.CameraUnavailableReason
import app.spherecam.camera.CaptureOptions
import app.spherecam.core.camera.PixelSize
import app.spherecam.core.capture.CaptureEvent
import app.spherecam.core.capture.CaptureRunner
import app.spherecam.core.capture.CaptureSnapshot
import app.spherecam.core.capture.CaptureTuning
import app.spherecam.core.capture.CaptureWarningType
import app.spherecam.core.capture.CaptureWarnings
import app.spherecam.core.capture.FinishOutcome
import app.spherecam.core.capture.FinishReport
import app.spherecam.core.capture.OrientationInput
import app.spherecam.core.capture.ShutterPort
import app.spherecam.core.capture.StillRequest
import app.spherecam.core.capture.StillResult
import app.spherecam.core.grid.GridPlan
import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.math.Angles
import app.spherecam.core.math.Quat
import app.spherecam.core.session.CAPTURE_FRAME_JPEG_QUALITY
import app.spherecam.core.session.CaptureSection
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.settings.AppSettings
import app.spherecam.core.settings.JPEG_QUALITY_USE_PRESET_DEFAULT
import app.spherecam.core.stitch.GpsPicker
import app.spherecam.core.stitch.LocationFixSample
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.data.StorageCheckResult
import app.spherecam.sensors.OrientationProvider
import app.spherecam.sensors.SensorKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.EnumSet
import kotlin.math.abs

private const val THUMB_CAPTURE_FILENAME = "thumb_capture.jpg"

// Automatic delay after the final node is captured before invoking finish(false) (Prompt 09).
private const val ALL_NODES_AUTO_FINISH_DELAY_MS = 800L
private const val FULL_CIRCLE_DEG = 360.0
private const val HALF_CIRCLE_DEG = 180.0
private const val DEFAULT_SENSOR_ORIENTATION = 90
private const val MAX_BATTERY_PERCENT = 100

enum class CaptureStage {
    PREPARING,
    STORAGE_BLOCKED,
    READY,
    ACTIVE,
    FINISH_REVIEW,
    SAVING,
    SAVED,
    ERROR
}

data class HotFrame(
    val q: Quat? = null,
    val capture: CaptureSnapshot? = null
)

data class CaptureScreenState(
    val stage: CaptureStage = CaptureStage.PREPARING,
    @StringRes val errorResId: Int? = null,
    val errorArg: String? = null,
    val lastErrorReason: CameraUnavailableReason? = null,
    val sensorKind: SensorKind = SensorKind.NONE,
    val sensorOrientation: Int = DEFAULT_SENSOR_ORIENTATION,
    val canStart: Boolean = false,
    val isResuming: Boolean = false,
    val resumedCapturedCount: Int = 0,
    val resumedPlannedCount: Int = 0,
    val storageCheck: StorageCheckResult? = null,
    val lowStoragePaused: Boolean = false,
    val activeWarnings: List<CaptureWarningType> = emptyList(),
    val batteryPercent: Int? = null,
    val showCoachOverlay: Boolean = false,
    val lastSavedSessionId: String? = null,
    val plan: GridPlan? = null,
    val startHeadingDeg: Double = 0.0,
    val finishReport: FinishReport? = null,
    val showLeaveDialog: Boolean = false,
    val paused: Boolean = false,
    val savedFrameCount: Int = 0,
    val hapticsEnabled: Boolean = true,
    val shutterSoundEnabled: Boolean = false,
    val portraitBlocked: Boolean = false,
    val defaultPreset: QualityPreset = QualityPreset.HIGH,
    val defaultJpegQualitySetting: Int = JPEG_QUALITY_USE_PRESET_DEFAULT,
    val hdrEnabled: Boolean = false
)

sealed interface CaptureUiEvent {
    data object HapticHoldStarted : CaptureUiEvent
    data object HapticShotSaved : CaptureUiEvent
    data object PlayShutterSound : CaptureUiEvent
    data class ShowSnackbar(
        @StringRes val messageResId: Int,
        val argInt: Int? = null
    ) : CaptureUiEvent
    data object NavigateBack : CaptureUiEvent
    data object OpenGallery : CaptureUiEvent
    data object CaptureAgain : CaptureUiEvent
}

class CaptureViewModel(
    private val container: AppContainer
) : ViewModel() {

    private val appContext = container.appContext
    private val cameraGateway: CameraGateway = container.cameraGateway()
    private val settingsRepository = container.settingsRepository
    private val store = container.sessionStore
    private val sessionLibrary = container.sessionLibrary
    private val sessionFactory = container.captureSessionFactory
    private val storageGuard = container.storageGuard
    private val thumbnailWriter = container.thumbnailWriter
    private val ioDispatcher = container.ioDispatcher
    private val defaultDispatcher = container.defaultDispatcher

    // Consumed once per ViewModel instance from AppContainer's one-shot holder.
    private val initialResumeSessionId: String? = container.resumeRequest.consume()

    val previewSize: StateFlow<PixelSize?> = cameraGateway.previewSize

    private val _uiState = MutableStateFlow(CaptureScreenState())
    val uiState: StateFlow<CaptureScreenState> = _uiState.asStateFlow()

    private val _hotFrame = MutableStateFlow(HotFrame())
    val hotFrame: StateFlow<HotFrame> = _hotFrame.asStateFlow()

    private val _events = Channel<CaptureUiEvent>(Channel.BUFFERED)
    val uiEvents: Flow<CaptureUiEvent> = _events.receiveAsFlow()

    private var latestSettings: AppSettings = AppSettings()
    private var lastCaptureOptions: CaptureOptions = CaptureOptions(
        awbLock = true,
        hdr = false,
        jpegQuality = CAPTURE_FRAME_JPEG_QUALITY
    )
    private var activeProvider: OrientationProvider? = null
    private var openedCameraInfo: CameraInfo? = null
    private var runner: CaptureRunner? = null
    private var pendingResumeSession: SessionFile? = null

    private val triggeredWarnings = EnumSet.noneOf(CaptureWarningType::class.java)

    private var prepareJob: Job? = null
    private var readyPreviewJob: Job? = null
    private var autoFinishJob: Job? = null
    private var pausedByPortraitGuard: Boolean = false
    private var isStartingCapture: Boolean = false
    private var cameraClosedForBackground: Boolean = false
    private var hadCaptureBegun: Boolean = false
    private var lastKnownHeadingDeg: Double? = null

    init {
        observeSettings()
        observeCameraErrors()
        prepareCapture()
    }

    fun setPreviewSurface(surface: Surface?) {
        cameraGateway.setPreviewSurface(surface)
    }

    private fun observeSettings() {
        viewModelScope.launch {
            settingsRepository.settings.collect { current ->
                latestSettings = current
                _uiState.update { state ->
                    if (state.hapticsEnabled == current.haptics &&
                        state.shutterSoundEnabled == current.shutterSound
                    ) {
                        state
                    } else {
                        state.copy(
                            hapticsEnabled = current.haptics,
                            shutterSoundEnabled = current.shutterSound
                        )
                    }
                }
            }
        }
    }

    private fun observeCameraErrors() {
        viewModelScope.launch {
            cameraGateway.cameraError.collect { reason ->
                if (reason != null && !cameraClosedForBackground) {
                    val stage = _uiState.value.stage
                    if (stage == CaptureStage.READY ||
                        stage == CaptureStage.ACTIVE ||
                        stage == CaptureStage.FINISH_REVIEW
                    ) {
                        handleRuntimeCameraUnavailable(reason)
                    }
                }
            }
        }
        viewModelScope.launch {
            cameraGateway.liveExposureTimeNs.collect { exposureNs ->
                if (_uiState.value.stage == CaptureStage.ACTIVE) {
                    evaluateAndPublishWarnings(exposureNs)
                }
            }
        }
    }

    private fun handleRuntimeCameraUnavailable(reason: CameraUnavailableReason) {
        readyPreviewJob?.cancel()
        readyPreviewJob = null
        autoFinishJob?.cancel()
        runner?.pause()
        cameraGateway.endCapture()
        cameraGateway.close()
        _uiState.update {
            it.copy(
                stage = CaptureStage.ERROR,
                errorResId = errorStringFor(reason),
                errorArg = errorArgFor(reason),
                lastErrorReason = reason,
                paused = runner != null
            )
        }
    }

    fun retry() {
        val activeRunner = runner
        if (activeRunner != null && openedCameraInfo != null) {
            reopenCameraForActiveSession()
        } else {
            prepareCapture()
        }
    }

    fun onCheckStorageAgain() {
        prepareCapture()
    }

    fun onPermissionGrantedResume() {
        val state = _uiState.value
        if (state.stage == CaptureStage.ERROR &&
            state.lastErrorReason == CameraUnavailableReason.NO_PERMISSION
        ) {
            retry()
        }
    }

    private fun prepareCapture() {
        prepareJob?.cancel()
        prepareJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    stage = CaptureStage.PREPARING,
                    errorResId = null,
                    errorArg = null,
                    lastErrorReason = null
                )
            }
            try {
                val settings = settingsRepository.settings.first()
                latestSettings = settings
                val provider = container.orientationProvider()
                activeProvider = provider

                if (provider.sensorKind == SensorKind.NONE) {
                    _uiState.update {
                        it.copy(
                            stage = CaptureStage.ERROR,
                            errorResId = R.string.capture_error_no_sensor,
                            errorArg = null,
                            lastErrorReason = null,
                            sensorKind = SensorKind.NONE,
                            hapticsEnabled = settings.haptics,
                            shutterSoundEnabled = settings.shutterSound
                        )
                    }
                    return@launch
                }

                val resumeCandidate = if (pendingResumeSession != null) {
                    pendingResumeSession
                } else if (initialResumeSessionId != null) {
                    withContext(ioDispatcher) {
                        runCatching { store.read(initialResumeSessionId) }.getOrNull()
                    }?.takeIf { it.status == SessionStatus.CAPTURING }
                } else {
                    null
                }
                pendingResumeSession = resumeCandidate
                if (resumeCandidate != null) {
                    sessionLibrary.setActiveCaptureSession(resumeCandidate.sessionId)
                }

                val options = CaptureOptions(
                    awbLock = settings.awbLock,
                    hdr = settings.hdrEnabled && FeatureFlags.PRO_HDR,
                    jpegQuality = CAPTURE_FRAME_JPEG_QUALITY
                )
                lastCaptureOptions = options
                val cameraInfo = cameraGateway.open(options)
                openedCameraInfo = cameraInfo
                cameraClosedForBackground = false

                val gridPlan = withContext(defaultDispatcher) {
                    val cap = resumeCandidate?.capture
                    if (cap?.portraitHFovDeg != null && cap.portraitVFovDeg != null) {
                        GridPlanner.plan(
                            portraitHFovDeg = cap.portraitHFovDeg!!,
                            portraitVFovDeg = cap.portraitVFovDeg!!,
                            overlapTarget = cap.overlapTarget
                        )
                    } else {
                        GridPlanner.plan(
                            portraitHFovDeg = cameraInfo.portraitHFovDeg,
                            portraitVFovDeg = cameraInfo.portraitVFovDeg,
                            density = settings.gridDensity
                        )
                    }
                }

                val hdrActive = options.hdr && cameraGateway.hdrSupportedActual
                val framesNeeded = if (resumeCandidate != null) {
                    (gridPlan.nodes.size - resumeCandidate.frames.size).coerceAtLeast(1)
                } else {
                    gridPlan.nodes.size
                }
                val storageResult = storageGuard.checkStart(
                    plannedFrames = framesNeeded,
                    imageWidth = cameraInfo.imageWidth,
                    imageHeight = cameraInfo.imageHeight,
                    hdr = hdrActive
                )
                if (!storageResult.sufficient) {
                    cameraGateway.close()
                    _uiState.update {
                        it.copy(
                            stage = CaptureStage.STORAGE_BLOCKED,
                            storageCheck = storageResult,
                            plan = gridPlan,
                            sensorKind = provider.sensorKind,
                            sensorOrientation = cameraInfo.sensorOrientation,
                            isResuming = resumeCandidate != null,
                            resumedCapturedCount = resumeCandidate?.frames?.size ?: 0,
                            resumedPlannedCount = gridPlan.nodes.size,
                            hdrEnabled = hdrActive
                        )
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        stage = CaptureStage.READY,
                        errorResId = null,
                        errorArg = null,
                        lastErrorReason = null,
                        sensorKind = provider.sensorKind,
                        sensorOrientation = cameraInfo.sensorOrientation,
                        canStart = false,
                        isResuming = resumeCandidate != null,
                        resumedCapturedCount = resumeCandidate?.frames?.size ?: 0,
                        resumedPlannedCount = gridPlan.nodes.size,
                        storageCheck = storageResult,
                        showCoachOverlay = !settings.captureCoachSeen,
                        plan = gridPlan,
                        hapticsEnabled = settings.haptics,
                        shutterSoundEnabled = settings.shutterSound,
                        hdrEnabled = hdrActive
                    )
                }
                startReadyPreviewCollection(provider)
            } catch (unavailable: CameraUnavailableException) {
                cameraGateway.close()
                _uiState.update {
                    it.copy(
                        stage = CaptureStage.ERROR,
                        errorResId = errorStringFor(unavailable.reason),
                        errorArg = errorArgFor(unavailable.reason),
                        lastErrorReason = unavailable.reason
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                cameraGateway.close()
                _uiState.update {
                    it.copy(
                        stage = CaptureStage.ERROR,
                        errorResId = R.string.capture_error_session_failed,
                        errorArg = null,
                        lastErrorReason = null
                    )
                }
            }
        }
    }

    private fun reopenCameraForActiveSession() {
        prepareJob?.cancel()
        prepareJob = viewModelScope.launch {
            try {
                cameraGateway.open(lastCaptureOptions)
                cameraClosedForBackground = false
                if (hadCaptureBegun) {
                    cameraGateway.beginCapture()
                }
                val currentStage = _uiState.value.stage
                val resumeStage = when {
                    currentStage == CaptureStage.FINISH_REVIEW -> CaptureStage.FINISH_REVIEW
                    runner != null -> CaptureStage.ACTIVE
                    else -> CaptureStage.READY
                }
                _uiState.update {
                    it.copy(
                        stage = resumeStage,
                        errorResId = null,
                        errorArg = null,
                        lastErrorReason = null
                    )
                }
                if (resumeStage == CaptureStage.READY) {
                    activeProvider?.let { startReadyPreviewCollection(it) }
                }
            } catch (unavailable: CameraUnavailableException) {
                cameraGateway.close()
                _uiState.update {
                    it.copy(
                        stage = CaptureStage.ERROR,
                        errorResId = errorStringFor(unavailable.reason),
                        errorArg = errorArgFor(unavailable.reason),
                        lastErrorReason = unavailable.reason
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                cameraGateway.close()
                _uiState.update {
                    it.copy(
                        stage = CaptureStage.ERROR,
                        errorResId = R.string.capture_error_camera_unknown,
                        errorArg = null,
                        lastErrorReason = CameraUnavailableReason.UNKNOWN
                    )
                }
            }
        }
    }

    private fun startReadyPreviewCollection(provider: OrientationProvider) {
        readyPreviewJob?.cancel()
        readyPreviewJob = viewModelScope.launch {
            provider.samples().collect { sample ->
                val q = Quat(
                    sample.qw.toDouble(),
                    sample.qx.toDouble(),
                    sample.qy.toDouble(),
                    sample.qz.toDouble()
                ).normalized()
                _hotFrame.value = HotFrame(q = q, capture = null)

                val angles = Angles.fromQuaternion(q, lastKnownHeadingDeg)
                if (angles.headingDeg != null) {
                    lastKnownHeadingDeg = angles.headingDeg
                }
                val startAllowed = abs(angles.pitchDeg) <= CaptureTuning.START_MAX_ABS_PITCH_DEG
                if (_uiState.value.canStart != startAllowed) {
                    _uiState.update { state ->
                        if (state.stage == CaptureStage.READY && state.canStart != startAllowed) {
                            state.copy(canStart = startAllowed)
                        } else {
                            state
                        }
                    }
                }
            }
        }
    }

    fun onDismissCaptureCoach() {
        _uiState.update { it.copy(showCoachOverlay = false) }
        viewModelScope.launch {
            runCatching { settingsRepository.markCaptureCoachSeen() }
        }
    }

    fun onDismissWarnings() {
        _uiState.update { it.copy(activeWarnings = emptyList()) }
    }

    fun onStart() {
        val current = _uiState.value
        if (isStartingCapture ||
            current.stage != CaptureStage.READY ||
            !current.canStart ||
            current.portraitBlocked ||
            current.showCoachOverlay
        ) {
            return
        }
        val info = openedCameraInfo ?: return
        val plan = current.plan ?: return
        val provider = activeProvider ?: return
        isStartingCapture = true

        viewModelScope.launch {
            try {
                val resumed = pendingResumeSession
                val framesNeeded = if (resumed != null) {
                    (plan.nodes.size - resumed.frames.size).coerceAtLeast(1)
                } else {
                    plan.nodes.size
                }
                val hdrActive = lastCaptureOptions.hdr && cameraGateway.hdrSupportedActual
                val storageResult = storageGuard.checkStart(
                    plannedFrames = framesNeeded,
                    imageWidth = info.imageWidth,
                    imageHeight = info.imageHeight,
                    hdr = hdrActive
                )
                if (!storageResult.sufficient) {
                    readyPreviewJob?.cancel()
                    readyPreviewJob = null
                    cameraGateway.close()
                    _uiState.update {
                        it.copy(
                            stage = CaptureStage.STORAGE_BLOCKED,
                            storageCheck = storageResult
                        )
                    }
                    return@launch
                }

                readyPreviewJob?.cancel()
                readyPreviewJob = null

                val initialQuat = _hotFrame.value.q ?: Quat.IDENTITY
                val liveHeading = Angles.fromQuaternion(initialQuat, lastKnownHeadingDeg).headingDeg ?: 0.0
                val settings = settingsRepository.settings.first()
                latestSettings = settings

                hadCaptureBegun = true
                cameraGateway.beginCapture()

                val originalStartHeadingDeg: Double
                val headingOffsetDeg: Double
                val initialSession: SessionFile

                if (resumed != null) {
                    originalStartHeadingDeg = resumed.capture?.startHeadingDeg ?: 0.0
                    headingOffsetDeg = shortestAngleDiffDeg(liveHeading, originalStartHeadingDeg)
                    val updatedCapture = (resumed.capture ?: CaptureSection(
                        portraitHFovDeg = plan.portraitHFovDeg,
                        portraitVFovDeg = plan.portraitVFovDeg,
                        startHeadingDeg = originalStartHeadingDeg,
                        plannedFrameCount = plan.nodes.size
                    )).copy(headingOffsetDeg = headingOffsetDeg)
                    val updatedSession = resumed.copy(capture = updatedCapture)
                    val persisted = try {
                        withContext(ioDispatcher) {
                            store.write(updatedSession)
                        }
                        updatedSession
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        hadCaptureBegun = false
                        cameraGateway.endCapture()
                        _uiState.update {
                            it.copy(
                                stage = CaptureStage.ERROR,
                                errorResId = R.string.capture_error_session_failed,
                                errorArg = null,
                                lastErrorReason = null
                            )
                        }
                        return@launch
                    }
                    pendingResumeSession = null
                    initialSession = persisted
                } else {
                    originalStartHeadingDeg = liveHeading
                    headingOffsetDeg = 0.0
                    initialSession = try {
                        val created = sessionFactory.create(
                            cameraInfo = info,
                            sensorKind = provider.sensorKind,
                            settings = settings,
                            startHeadingDeg = originalStartHeadingDeg,
                            plannedFrameCount = plan.nodes.size,
                            awbLocked = cameraGateway.awbLockedActual
                        )
                        withContext(ioDispatcher) {
                            store.write(created)
                        }
                        created
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        hadCaptureBegun = false
                        cameraGateway.endCapture()
                        _uiState.update {
                            it.copy(
                                stage = CaptureStage.ERROR,
                                errorResId = R.string.capture_error_session_failed,
                                errorArg = null,
                                lastErrorReason = null
                            )
                        }
                        return@launch
                    }
                }

                sessionLibrary.setActiveCaptureSession(initialSession.sessionId)

                val trackedShutter = object : ShutterPort {
                    override suspend fun takeStill(request: StillRequest): StillResult {
                        return cameraGateway.takeStill(request)
                    }
                }

                val captureRunner = CaptureRunner(
                    scope = viewModelScope,
                    plan = plan,
                    startHeadingDeg = originalStartHeadingDeg,
                    initialSession = initialSession,
                    store = store,
                    shutter = trackedShutter,
                    exposureNs = { cameraGateway.liveExposureTimeNs.value },
                    fxPx = info.fxPx,
                    nowMs = { SystemClock.elapsedRealtime() },
                    ioDispatcher = ioDispatcher,
                    headingOffsetDeg = headingOffsetDeg,
                    hasSpaceForNextShot = { storageGuard.hasEnoughForNextShot(hdr = hdrActive) },
                    captureHdr = hdrActive
                )
                runner = captureRunner

                val orientationInputFlow = provider.samples().map { sample ->
                    OrientationInput(
                        timestampNs = sample.timestampNs,
                        quat = Quat(
                            sample.qw.toDouble(),
                            sample.qx.toDouble(),
                            sample.qy.toDouble(),
                            sample.qz.toDouble()
                        ).normalized()
                    )
                }
                captureRunner.start(orientationInputFlow)
                observeRunner(captureRunner)
                if (settings.locationTagging) {
                    launchGpsTagLookup(captureRunner)
                }

                val effectiveHeadingDeg = wrap360(originalStartHeadingDeg + headingOffsetDeg)
                triggeredWarnings.clear()
                _uiState.update {
                    it.copy(
                        stage = CaptureStage.ACTIVE,
                        startHeadingDeg = effectiveHeadingDeg,
                        isResuming = false,
                        paused = false,
                        lowStoragePaused = false,
                        activeWarnings = emptyList(),
                        finishReport = null,
                        showLeaveDialog = false
                    )
                }
                evaluateAndPublishWarnings(cameraGateway.liveExposureTimeNs.value)
            } finally {
                isStartingCapture = false
            }
        }
    }

    private fun launchGpsTagLookup(targetRunner: CaptureRunner) {
        viewModelScope.launch(ioDispatcher) {
            val best = runCatching { readBestLastKnownGps() }.getOrNull() ?: return@launch
            targetRunner.updateGps(best)
        }
    }

    @SuppressLint("MissingPermission")
    private fun readBestLastKnownGps(): app.spherecam.core.stitch.StitchGps? {
        val fineGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) return null

        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        val samples = providers.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }.map { loc ->
            LocationFixSample(
                latitude = loc.latitude,
                longitude = loc.longitude,
                altitudeMeters = if (loc.hasAltitude()) loc.altitude else null,
                accuracyMeters = if (loc.hasAccuracy()) loc.accuracy else Float.MAX_VALUE,
                timeEpochMs = loc.time
            )
        }
        return GpsPicker.selectBest(samples, System.currentTimeMillis())
    }

    private fun evaluateAndPublishWarnings(exposureNs: Long) {
        val battery = readBatteryState()
        val thermalStatus = readThermalStatus()
        val evaluated = CaptureWarnings.evaluate(
            batteryPercent = battery.first,
            isCharging = battery.second,
            thermalStatus = thermalStatus,
            exposureTimeNs = exposureNs.takeIf { it > 0L }
        )
        val newWarnings = evaluated.filter { triggeredWarnings.add(it) }
        if (newWarnings.isNotEmpty() || _uiState.value.batteryPercent != battery.first) {
            _uiState.update { state ->
                state.copy(
                    batteryPercent = battery.first,
                    activeWarnings = if (newWarnings.isEmpty()) {
                        state.activeWarnings
                    } else {
                        state.activeWarnings + newWarnings
                    }
                )
            }
        }
    }

    private fun readBatteryState(): Pair<Int?, Boolean> {
        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..MAX_BATTERY_PERCENT }
        val intent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0
        return pct to charging
    }

    private fun readThermalStatus(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return null
        }
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.currentThermalStatus
    }


    private fun observeRunner(captureRunner: CaptureRunner) {
        viewModelScope.launch {
            captureRunner.snapshot.collect { snap ->
                _hotFrame.value = HotFrame(q = snap.q ?: _hotFrame.value.q, capture = snap)
            }
        }
        viewModelScope.launch {
            captureRunner.events.collect { event ->
                when (event) {
                    is CaptureEvent.HoldStarted -> {
                        if (latestSettings.haptics) {
                            _events.trySend(CaptureUiEvent.HapticHoldStarted)
                        }
                    }

                    is CaptureEvent.ShutterFired -> Unit

                    is CaptureEvent.ShotSaved -> {
                        if (latestSettings.haptics) {
                            _events.trySend(CaptureUiEvent.HapticShotSaved)
                        }
                        if (latestSettings.shutterSound) {
                            _events.trySend(CaptureUiEvent.PlayShutterSound)
                        }
                    }

                    is CaptureEvent.ShotFailed -> {
                        _events.trySend(CaptureUiEvent.ShowSnackbar(R.string.capture_hint_capture_failed))
                    }

                    CaptureEvent.AllNodesCaptured -> {
                        autoFinishJob?.cancel()
                        autoFinishJob = viewModelScope.launch {
                            delay(ALL_NODES_AUTO_FINISH_DELAY_MS)
                            if (_uiState.value.stage == CaptureStage.ACTIVE && !_uiState.value.paused) {
                                finishCapture(force = false)
                            }
                        }
                    }

                    is CaptureEvent.SensorStalled -> Unit

                    CaptureEvent.LowStorage -> {
                        autoFinishJob?.cancel()
                        _uiState.update {
                            it.copy(
                                paused = true,
                                lowStoragePaused = true
                            )
                        }
                    }
                }
            }
        }
    }

    fun onManualShutter() {
        if (_uiState.value.stage != CaptureStage.ACTIVE || _uiState.value.paused) return
        runner?.manualShutter()
    }

    fun onUndo() {
        if (_uiState.value.stage != CaptureStage.ACTIVE) return
        autoFinishJob?.cancel()
        viewModelScope.launch {
            runner?.undo()
        }
    }

    fun onDone() {
        if (_uiState.value.stage != CaptureStage.ACTIVE) return
        finishCapture(force = false)
    }

    fun onCaptureMissing() {
        if (_uiState.value.stage != CaptureStage.FINISH_REVIEW) return
        _uiState.update {
            it.copy(
                stage = CaptureStage.ACTIVE,
                finishReport = null,
                paused = false,
                lowStoragePaused = false
            )
        }
        runner?.resume()
    }

    fun onFinishAnyway() {
        finishCapture(force = true)
    }

    fun onLeaveRequested() {
        when (_uiState.value.stage) {
            CaptureStage.PREPARING,
            CaptureStage.STORAGE_BLOCKED,
            CaptureStage.READY,
            CaptureStage.ERROR -> {
                sessionLibrary.setActiveCaptureSession(null)
                hadCaptureBegun = false
                cameraGateway.endCapture()
                cameraGateway.close()
                _events.trySend(CaptureUiEvent.NavigateBack)
            }

            CaptureStage.ACTIVE, CaptureStage.FINISH_REVIEW -> {
                val capturedCount = _hotFrame.value.capture?.ui?.capturedCount ?: 0
                if (capturedCount == 0) {
                    onDiscardCapture()
                } else {
                    _uiState.update { it.copy(showLeaveDialog = true) }
                }
            }

            CaptureStage.SAVING -> Unit
            CaptureStage.SAVED -> {
                sessionLibrary.setActiveCaptureSession(null)
                hadCaptureBegun = false
                cameraGateway.endCapture()
                cameraGateway.close()
                _events.trySend(CaptureUiEvent.NavigateBack)
            }
        }
    }

    fun onContinueCapture() {
        _uiState.update { it.copy(showLeaveDialog = false) }
    }

    fun onDiscardCapture() {
        autoFinishJob?.cancel()
        hadCaptureBegun = false
        cameraGateway.endCapture()
        cameraGateway.close()
        sessionLibrary.setActiveCaptureSession(null)
        _uiState.update { it.copy(showLeaveDialog = false, lowStoragePaused = false) }
        viewModelScope.launch {
            runner?.discard()
            sessionLibrary.refresh()
            _events.trySend(CaptureUiEvent.NavigateBack)
        }
    }

    fun onLifecycleStop() {
        val stage = _uiState.value.stage
        if (stage == CaptureStage.ACTIVE && !_uiState.value.paused) {
            autoFinishJob?.cancel()
            runner?.pause()
            _uiState.update { it.copy(paused = true) }
        }
        if (stage == CaptureStage.READY ||
            stage == CaptureStage.ACTIVE ||
            stage == CaptureStage.FINISH_REVIEW
        ) {
            readyPreviewJob?.cancel()
            readyPreviewJob = null
            cameraClosedForBackground = true
            cameraGateway.endCapture()
            cameraGateway.close()
        }
    }

    fun onLifecycleStart() {
        val stage = _uiState.value.stage
        if (stage == CaptureStage.STORAGE_BLOCKED) {
            prepareCapture()
            return
        }
        if (!cameraClosedForBackground) return
        if (stage == CaptureStage.READY ||
            stage == CaptureStage.ACTIVE ||
            stage == CaptureStage.FINISH_REVIEW
        ) {
            reopenCameraForActiveSession()
        }
    }

    fun onResumeCapture() {
        val state = _uiState.value
        if (state.stage != CaptureStage.ACTIVE || !state.paused || state.portraitBlocked) {
            return
        }
        if (state.lowStoragePaused) {
            viewModelScope.launch {
                val hdrActive = lastCaptureOptions.hdr && cameraGateway.hdrSupportedActual
                if (!storageGuard.hasEnoughForNextShot(hdr = hdrActive)) {
                    _events.trySend(CaptureUiEvent.ShowSnackbar(R.string.capture_storage_almost_full))
                    return@launch
                }
                pausedByPortraitGuard = false
                runner?.resume()
                _uiState.update { it.copy(paused = false, lowStoragePaused = false) }
            }
            return
        }
        pausedByPortraitGuard = false
        runner?.resume()
        _uiState.update { it.copy(paused = false) }
    }

    fun onPortraitViolationChanged(blocked: Boolean) {
        val prev = _uiState.value
        if (prev.portraitBlocked == blocked) return

        if (blocked && prev.stage == CaptureStage.ACTIVE && !prev.paused) {
            pausedByPortraitGuard = true
            autoFinishJob?.cancel()
            runner?.pause()
            _uiState.update { it.copy(portraitBlocked = true, paused = true) }
        } else if (!blocked && prev.stage == CaptureStage.ACTIVE && pausedByPortraitGuard) {
            pausedByPortraitGuard = false
            runner?.resume()
            _uiState.update { it.copy(portraitBlocked = false, paused = false) }
        } else {
            _uiState.update { it.copy(portraitBlocked = blocked) }
        }
    }

    fun onOpenGallery() {
        _events.trySend(CaptureUiEvent.OpenGallery)
    }

    fun onCaptureAgain() {
        _events.trySend(CaptureUiEvent.CaptureAgain)
    }

    fun onStitchNow(
        preset: QualityPreset? = null,
        jpegQuality: Int? = null
    ) {
        if (!FeatureFlags.STITCHING) return
        val sessionId = _uiState.value.lastSavedSessionId ?: return
        val enqueuer = container.stitchEnqueuer
        viewModelScope.launch {
            val result = runCatching {
                withContext(ioDispatcher) {
                    enqueuer.enqueue(
                        sessionId = sessionId,
                        preset = preset,
                        jpegQuality = jpegQuality
                    )
                }
            }.getOrNull()
            if (result is app.spherecam.stitch.EnqueueResult.Enqueued) {
                _events.trySend(CaptureUiEvent.ShowSnackbar(R.string.gallery_stitch_queued_snackbar))
            }
        }
    }

    private fun finishCapture(force: Boolean) {
        val activeRunner = runner ?: return
        autoFinishJob?.cancel()

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    showLeaveDialog = false,
                    lowStoragePaused = false
                )
            }
            try {
                when (val outcome = activeRunner.finish(force)) {
                    FinishOutcome.Busy -> Unit

                    is FinishOutcome.TooFewFrames -> {
                        _events.trySend(
                            CaptureUiEvent.ShowSnackbar(
                                messageResId = R.string.capture_too_few_frames,
                                argInt = CaptureTuning.MIN_FRAMES_TO_FINISH
                            )
                        )
                    }

                    is FinishOutcome.NeedsReview -> {
                        activeRunner.pause()
                        _uiState.update {
                            it.copy(
                                stage = CaptureStage.FINISH_REVIEW,
                                finishReport = outcome.report,
                                paused = false
                            )
                        }
                    }

                    is FinishOutcome.Finished -> {
                        hadCaptureBegun = false
                        cameraGateway.endCapture()
                        cameraGateway.close()
                        _uiState.update {
                            it.copy(
                                stage = CaptureStage.SAVING,
                                savedFrameCount = outcome.session.frames.size,
                                finishReport = outcome.report,
                                lastSavedSessionId = outcome.session.sessionId
                            )
                        }
                        writeCaptureThumbnailSafely(outcome.session)
                        sessionLibrary.setActiveCaptureSession(null)
                        sessionLibrary.refresh()
                        _uiState.update {
                            it.copy(
                                stage = CaptureStage.SAVED,
                                defaultPreset = latestSettings.defaultPreset,
                                defaultJpegQualitySetting = latestSettings.jpegQuality
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _uiState.update {
                    it.copy(
                        stage = CaptureStage.ERROR,
                        errorResId = R.string.capture_error_session_failed,
                        errorArg = null,
                        lastErrorReason = null
                    )
                }
            }
        }
    }

    private suspend fun writeCaptureThumbnailSafely(session: SessionFile) {
        val frame0 = session.frames.firstOrNull() ?: return
        runCatching {
            val frame0File = store.frameFile(session.sessionId, frame0.id)
            val thumbDest = File(store.sessionDir(session.sessionId), THUMB_CAPTURE_FILENAME)
            val sensorOrientation = session.camera?.sensorOrientation ?: _uiState.value.sensorOrientation
            thumbnailWriter.writeFromFrame0(
                frame0File = frame0File,
                destThumbFile = thumbDest,
                sensorOrientation = sensorOrientation
            )
        }
    }

    @StringRes
    private fun errorStringFor(reason: CameraUnavailableReason): Int = when (reason) {
        CameraUnavailableReason.NO_PERMISSION -> R.string.capture_error_camera_unavailable
        CameraUnavailableReason.IN_USE -> R.string.capture_error_camera_in_use
        CameraUnavailableReason.DISABLED -> R.string.capture_error_camera_disabled
        CameraUnavailableReason.NO_CAMERA -> R.string.capture_error_camera_no_camera
        CameraUnavailableReason.UNKNOWN -> R.string.capture_error_camera_unknown
    }

    private fun errorArgFor(reason: CameraUnavailableReason): String? = when (reason) {
        CameraUnavailableReason.NO_PERMISSION -> reason.name
        CameraUnavailableReason.IN_USE,
        CameraUnavailableReason.DISABLED,
        CameraUnavailableReason.NO_CAMERA,
        CameraUnavailableReason.UNKNOWN -> null
    }

    override fun onCleared() {
        prepareJob?.cancel()
        readyPreviewJob?.cancel()
        autoFinishJob?.cancel()
        runner?.stop()
        sessionLibrary.setActiveCaptureSession(null)
        hadCaptureBegun = false
        cameraGateway.endCapture()
        cameraGateway.close()
        super.onCleared()
    }

    companion object {
        private fun wrap360(deg: Double): Double {
            val m = deg % FULL_CIRCLE_DEG
            return if (m < 0.0) m + FULL_CIRCLE_DEG else m
        }

        private fun shortestAngleDiffDeg(targetDeg: Double, currentDeg: Double): Double {
            return ((targetDeg - currentDeg + FULL_CIRCLE_DEG + HALF_CIRCLE_DEG) % FULL_CIRCLE_DEG) -
                HALF_CIRCLE_DEG
        }

        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return CaptureViewModel(container) as T
                }
            }
    }
}
