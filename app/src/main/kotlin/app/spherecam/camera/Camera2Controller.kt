package app.spherecam.camera

import android.annotation.SuppressLint
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import app.spherecam.core.capture.CaptureFailedException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Dedicated Camera2 callback thread name (Prompt 10 Section 5.3).
private const val CAMERA_THREAD_NAME = "SphereCam-Camera"

// Live metadata UI publish throttle in milliseconds (max ~5 Hz) (Prompt 10 Section 5.3).
private const val LIVE_INFO_MIN_INTERVAL_MS = 200L

// Target AE frame-rate upper cap matching 30 fps sphere capture cadence (Prompt 10 Section 5.3).
private const val MAX_PREVIEW_FPS = 30

// Default AWB convergence wait timeout in milliseconds (Prompt 10 Section 5.3).
private const val DEFAULT_AWB_TIMEOUT_MS = 1500L

// Unity zoom ratio for API 30+ preview and still capture requests.
private const val UNITY_ZOOM_RATIO = 1.0f

data class StillCaptureContext(
    val device: CameraDevice,
    val session: CameraCaptureSession,
    val description: CameraDescription,
    val handler: Handler,
    val awbLocked: Boolean
)

/**
 * Direct Camera2 preview controller managing a dedicated background thread, camera open/close
 * lifecycle, session configuration with extra output surfaces (e.g., JPEG [ImageReader]),
 * repeating `TEMPLATE_PREVIEW`, AWB lock, live metadata, and serialized still-capture access.
 */
class Camera2Controller(
    private val cameraManager: CameraManager,
    private val extraSurfaces: () -> List<Surface> = { emptyList() }
) {
    private val lock = Any()

    // Serializes concurrent still requests in coroutine callers (Prompt 11 Section 4.2 & Pitfall 3).
    val stillCaptureMutex: Mutex = Mutex()

    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var handlerExecutor: Executor? = null

    private var activeDescription: CameraDescription? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var awbLocked: Boolean = false
    private var closedOrClosing: Boolean = false
    private var lastLivePublishMs: Long = 0L

    private var sessionReady: CompletableDeferred<CameraCaptureSession> = CompletableDeferred()
    private var stillInFlightCount: Int = 0
    private var pendingSurfaceReconfigure: Boolean = false
    private var onInFlightAbort: ((CaptureFailedException) -> Unit)? = null

    private val _state = MutableStateFlow<ControllerState>(ControllerState.Closed)
    val state: StateFlow<ControllerState> = _state.asStateFlow()

    private val _live = MutableStateFlow(LiveInfo())
    val live: StateFlow<LiveInfo> = _live.asStateFlow()

    private val _latestAwbState = MutableStateFlow(CaptureResult.CONTROL_AWB_STATE_INACTIVE)

    fun cameraHandlerOrNull(): Handler? = synchronized(lock) { cameraHandler }

    suspend fun open(description: CameraDescription) {
        close()

        val handler: Handler
        val executor: Executor
        synchronized(lock) {
            closedOrClosing = false
            activeDescription = description
            lastLivePublishMs = 0L
            stillInFlightCount = 0
            pendingSurfaceReconfigure = false
            onInFlightAbort = null
            sessionReady = CompletableDeferred()
            _state.value = ControllerState.Opening
            val thread = HandlerThread(CAMERA_THREAD_NAME).apply { start() }
            val h = Handler(thread.looper)
            handlerThread = thread
            cameraHandler = h
            executor = Executor { command -> h.post(command) }
            handler = h
            handlerExecutor = executor
        }

        try {
            val device = openDeviceInternal(description.candidate.id, handler, executor)
            val shouldConfigure = synchronized(lock) {
                if (closedOrClosing) {
                    runCatching { device.close() }
                    false
                } else {
                    cameraDevice = device
                    true
                }
            }
            if (shouldConfigure) {
                handler.post { configureSessionLocked() }
            }
        } catch (ce: CancellationException) {
            close()
            throw ce
        } catch (unavailable: CameraUnavailableException) {
            _state.value = ControllerState.Error(unavailable.reason)
            closeResourcesOnly()
            throw unavailable
        }
    }

    fun setPreviewSurface(surface: Surface?) {
        val handlerToPost: Handler?
        var abortInFlight: ((CaptureFailedException) -> Unit)? = null
        synchronized(lock) {
            previewSurface = surface
            handlerToPost = cameraHandler
            if (surface == null) {
                abortInFlight = onInFlightAbort
                onInFlightAbort = null
                pendingSurfaceReconfigure = false
                runCatching { captureSession?.close() }
                captureSession = null
                sessionReady.completeExceptionally(CaptureFailedException("SURFACE_DESTROYED"))
                sessionReady = CompletableDeferred()
                if (_state.value is ControllerState.Previewing) {
                    _state.value = ControllerState.Opening
                }
            } else if (!closedOrClosing && cameraDevice != null) {
                if (stillInFlightCount > 0) {
                    pendingSurfaceReconfigure = true
                    return
                }
                sessionReady.completeExceptionally(CaptureFailedException("SESSION_RECONFIGURING"))
                sessionReady = CompletableDeferred()
            } else {
                return
            }
        }
        abortInFlight?.invoke(CaptureFailedException("SURFACE_DESTROYED"))
        if (surface != null) {
            handlerToPost?.post { configureSessionLocked() }
        }
    }

    fun setAwbLock(locked: Boolean) {
        val handlerToPost: Handler?
        synchronized(lock) {
            if (awbLocked == locked) return
            awbLocked = locked
            handlerToPost = cameraHandler
            if (closedOrClosing || captureSession == null || previewSurface == null) {
                return
            }
        }
        handlerToPost?.post { startRepeatingLocked() }
    }

    suspend fun awaitAwbConverged(timeoutMs: Long = DEFAULT_AWB_TIMEOUT_MS): Boolean {
        val current = _latestAwbState.value
        if (isAwbReady(current)) return true
        val matched = withTimeoutOrNull(timeoutMs) {
            _latestAwbState.first { isAwbReady(it) }
        }
        return matched != null
    }

    /**
     * Waits until an active [CameraCaptureSession] is configured (unless closing) and acquires a
     * still-capture window preventing concurrent preview-surface reconfiguration until
     * [finishStillSession] runs.
     */
    suspend fun awaitStillSession(
        onAbort: (CaptureFailedException) -> Unit
    ): StillCaptureContext {
        while (true) {
            val (deferred, closed) = synchronized(lock) {
                sessionReady to closedOrClosing
            }
            if (closed) {
                throw CaptureFailedException("CAMERA_CLOSED")
            }
            val session = try {
                deferred.await()
            } catch (ce: CancellationException) {
                if (!currentCoroutineContext().isActive) {
                    throw ce
                }
                throw CaptureFailedException("CAMERA_CLOSED", ce)
            } catch (cfe: CaptureFailedException) {
                val retryOnReconfig = synchronized(lock) {
                    !closedOrClosing && cfe.reason == "SESSION_RECONFIGURING"
                }
                if (retryOnReconfig) continue
                throw cfe
            } catch (t: Throwable) {
                throw CaptureFailedException("CAMERA_CLOSED", t)
            }

            synchronized(lock) {
                if (closedOrClosing) {
                    throw CaptureFailedException("CAMERA_CLOSED")
                }
                val device = cameraDevice ?: throw CaptureFailedException("CAMERA_CLOSED")
                val activeSession = captureSession ?: throw CaptureFailedException("SESSION_NOT_READY")
                if (activeSession !== session) {
                    throw CaptureFailedException("SESSION_NOT_READY")
                }
                val desc = activeDescription ?: throw CaptureFailedException("CAMERA_CLOSED")
                val handler = cameraHandler ?: throw CaptureFailedException("CAMERA_CLOSED")
                stillInFlightCount++
                onInFlightAbort = onAbort
                return StillCaptureContext(
                    device = device,
                    session = activeSession,
                    description = desc,
                    handler = handler,
                    awbLocked = awbLocked
                )
            }
        }
    }

    fun finishStillSession() {
        var handlerToPost: Handler? = null
        synchronized(lock) {
            stillInFlightCount = (stillInFlightCount - 1).coerceAtLeast(0)
            onInFlightAbort = null
            if (stillInFlightCount == 0 &&
                pendingSurfaceReconfigure &&
                !closedOrClosing &&
                cameraDevice != null &&
                previewSurface?.isValid == true
            ) {
                pendingSurfaceReconfigure = false
                sessionReady.completeExceptionally(CaptureFailedException("SESSION_RECONFIGURING"))
                sessionReady = CompletableDeferred()
                handlerToPost = cameraHandler
            }
        }
        handlerToPost?.post { configureSessionLocked() }
    }

    /**
     * Populates common AE/AF/AWB-lock, stabilization-off, and zoom-1 parameters shared between
     * `TEMPLATE_PREVIEW` and `TEMPLATE_STILL_CAPTURE`.
     */
    fun applyCommonRequestControls(
        builder: CaptureRequest.Builder,
        description: CameraDescription,
        lockAwb: Boolean
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        if (description.afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        if (description.awbLockAvailable) {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, lockAwb)
        }
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
        if (description.oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, UNITY_ZOOM_RATIO)
        } else {
            description.activeArray?.let { active ->
                builder.set(
                    CaptureRequest.SCALER_CROP_REGION,
                    Rect(
                        active.left,
                        active.top,
                        active.left + active.width,
                        active.top + active.height
                    )
                )
            }
        }
    }

    fun close() {
        closeResourcesOnly()
        _state.value = ControllerState.Closed
    }

    private fun closeResourcesOnly() {
        val sessionToClose: CameraCaptureSession?
        val deviceToClose: CameraDevice?
        val threadToQuit: HandlerThread?
        val abortInFlight: ((CaptureFailedException) -> Unit)?
        val readyToFail: CompletableDeferred<CameraCaptureSession>
        synchronized(lock) {
            closedOrClosing = true
            pendingSurfaceReconfigure = false
            abortInFlight = onInFlightAbort
            onInFlightAbort = null
            readyToFail = sessionReady
            sessionReady = CompletableDeferred()
            sessionToClose = captureSession
            deviceToClose = cameraDevice
            threadToQuit = handlerThread
            captureSession = null
            cameraDevice = null
            previewSurface = null
            cameraHandler = null
            handlerExecutor = null
            handlerThread = null
        }

        abortInFlight?.invoke(CaptureFailedException("CAMERA_CLOSED"))
        readyToFail.completeExceptionally(CaptureFailedException("CAMERA_CLOSED"))
        runCatching { sessionToClose?.stopRepeating() }
        runCatching { sessionToClose?.close() }
        runCatching { deviceToClose?.close() }
        runCatching { threadToQuit?.quitSafely() }
        _live.value = LiveInfo()
        _latestAwbState.value = CaptureResult.CONTROL_AWB_STATE_INACTIVE
    }

    @SuppressLint("MissingPermission")
    private suspend fun openDeviceInternal(
        cameraId: String,
        handler: Handler,
        executor: Executor
    ): CameraDevice = suspendCancellableCoroutine { cont ->
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                val cancelledOrClosed = synchronized(lock) { closedOrClosing || !cont.isActive }
                if (cancelledOrClosed) {
                    runCatching { device.close() }
                    return
                }
                cont.resume(device)
            }

            override fun onDisconnected(device: CameraDevice) {
                handleAsyncDeviceClose(device, cont, CameraUnavailableReason.UNKNOWN)
            }

            override fun onError(device: CameraDevice, error: Int) {
                handleAsyncDeviceClose(device, cont, mapDeviceError(error))
            }
        }

        cont.invokeOnCancellation {
            synchronized(lock) {
                closedOrClosing = true
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cameraManager.openCamera(cameraId, executor, callback)
            } else {
                @Suppress("DEPRECATION")
                cameraManager.openCamera(cameraId, callback, handler)
            }
        } catch (se: SecurityException) {
            if (cont.isActive) {
                cont.resumeWithException(CameraUnavailableException(CameraUnavailableReason.NO_PERMISSION, se))
            }
        } catch (cae: CameraAccessException) {
            if (cont.isActive) {
                cont.resumeWithException(CameraUnavailableException(mapAccessException(cae), cae))
            }
        } catch (iae: IllegalArgumentException) {
            if (cont.isActive) {
                cont.resumeWithException(CameraUnavailableException(CameraUnavailableReason.NO_CAMERA, iae))
            }
        }
    }

    private fun handleAsyncDeviceClose(
        device: CameraDevice,
        cont: CancellableContinuation<CameraDevice>,
        reason: CameraUnavailableReason
    ) {
        var abortInFlight: ((CaptureFailedException) -> Unit)? = null
        val readyToFail: CompletableDeferred<CameraCaptureSession>
        val wasClosed = synchronized(lock) {
            if (cameraDevice === device) {
                cameraDevice = null
                captureSession = null
            }
            abortInFlight = onInFlightAbort
            onInFlightAbort = null
            readyToFail = sessionReady
            sessionReady = CompletableDeferred()
            closedOrClosing
        }
        abortInFlight?.invoke(CaptureFailedException("CAMERA_CLOSED"))
        readyToFail.completeExceptionally(CaptureFailedException("CAMERA_CLOSED"))
        runCatching { device.close() }
        if (cont.isActive) {
            cont.resumeWithException(CameraUnavailableException(reason))
        } else if (!wasClosed) {
            _state.value = ControllerState.Error(reason)
        }
    }

    private fun configureSessionLocked() {
        val device: CameraDevice
        val targets: List<Surface>
        val handler: Handler
        val executor: Executor
        val readyTarget: CompletableDeferred<CameraCaptureSession>
        synchronized(lock) {
            if (closedOrClosing) return
            device = cameraDevice ?: return
            handler = cameraHandler ?: return
            executor = handlerExecutor ?: return
            readyTarget = sessionReady
            val preview = previewSurface
            if (preview == null || !preview.isValid) {
                runCatching { captureSession?.close() }
                captureSession = null
                return
            }
            val list = ArrayList<Surface>()
            list.add(preview)
            for (extra in extraSurfaces()) {
                if (extra.isValid && extra !== preview) {
                    list.add(extra)
                }
            }
            targets = list
        }

        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                val valid = synchronized(lock) {
                    if (closedOrClosing || cameraDevice == null || readyTarget !== sessionReady) {
                        runCatching { session.close() }
                        false
                    } else {
                        captureSession = session
                        true
                    }
                }
                if (valid) {
                    startRepeatingLocked()
                    readyTarget.complete(session)
                } else {
                    readyTarget.completeExceptionally(CaptureFailedException("CAMERA_CLOSED"))
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
                val shouldReport = synchronized(lock) {
                    if (captureSession === session) captureSession = null
                    !closedOrClosing
                }
                readyTarget.completeExceptionally(CaptureFailedException("SESSION_CONFIG_FAILED"))
                if (shouldReport) {
                    _state.value = ControllerState.Error(CameraUnavailableReason.UNKNOWN)
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputConfigs = targets.map { OutputConfiguration(it) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputConfigs,
                    executor,
                    sessionCallback
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(targets, sessionCallback, handler)
            }
        } catch (cae: CameraAccessException) {
            readyTarget.completeExceptionally(CaptureFailedException("CAMERA_ACCESS_${cae.reason}"))
            _state.value = ControllerState.Error(mapAccessException(cae))
        } catch (ise: IllegalStateException) {
            readyTarget.completeExceptionally(CaptureFailedException("CAMERA_CLOSED", ise))
        }
    }

    private fun startRepeatingLocked() {
        val device: CameraDevice
        val session: CameraCaptureSession
        val preview: Surface
        val desc: CameraDescription
        val handler: Handler
        val lockAwb: Boolean
        synchronized(lock) {
            if (closedOrClosing) return
            device = cameraDevice ?: return
            session = captureSession ?: return
            preview = previewSurface?.takeIf { it.isValid } ?: return
            desc = activeDescription ?: return
            handler = cameraHandler ?: return
            lockAwb = awbLocked
        }

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                applyCommonRequestControls(this, desc, lockAwb)
                selectAeFpsRange(desc.fpsRanges)?.let { fpsRange ->
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                }
            }

            session.setRepeatingRequest(builder.build(), previewCaptureCallback, handler)
            _state.value = ControllerState.Previewing
        } catch (cae: CameraAccessException) {
            _state.value = ControllerState.Error(mapAccessException(cae))
        } catch (_: IllegalStateException) {
            // Session or surface closed concurrently.
        }
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val awb = result.get(CaptureResult.CONTROL_AWB_STATE)
                ?: CaptureResult.CONTROL_AWB_STATE_INACTIVE
            _latestAwbState.value = awb

            val nowMs = SystemClock.elapsedRealtime()
            val shouldPublish = synchronized(lock) {
                if (closedOrClosing) {
                    false
                } else if (nowMs - lastLivePublishMs >= LIVE_INFO_MIN_INTERVAL_MS) {
                    lastLivePublishMs = nowMs
                    true
                } else {
                    false
                }
            }
            if (shouldPublish) {
                _live.value = LiveInfo(
                    exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                    iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                    aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                        ?: CaptureResult.CONTROL_AE_STATE_INACTIVE,
                    afState = result.get(CaptureResult.CONTROL_AF_STATE)
                        ?: CaptureResult.CONTROL_AF_STATE_INACTIVE,
                    awbState = awb,
                    focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                )
            }
        }
    }

    private fun selectAeFpsRange(ranges: List<Range<Int>>): Range<Int>? {
        val capped = ranges.filter { it.upper <= MAX_PREVIEW_FPS }
        if (capped.isEmpty()) return null
        return capped.maxWithOrNull(
            compareBy<Range<Int>> { it.upper }
                .thenByDescending { -it.lower }
        )
    }

    private fun isAwbReady(state: Int): Boolean =
        state == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
            state == CaptureResult.CONTROL_AWB_STATE_LOCKED

    private fun mapDeviceError(error: Int): CameraUnavailableReason = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE,
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> CameraUnavailableReason.IN_USE

        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> CameraUnavailableReason.DISABLED

        else -> CameraUnavailableReason.UNKNOWN
    }

    private fun mapAccessException(cae: CameraAccessException): CameraUnavailableReason = when (cae.reason) {
        CameraAccessException.CAMERA_IN_USE,
        CameraAccessException.MAX_CAMERAS_IN_USE -> CameraUnavailableReason.IN_USE

        CameraAccessException.CAMERA_DISABLED -> CameraUnavailableReason.DISABLED

        else -> CameraUnavailableReason.UNKNOWN
    }
}
