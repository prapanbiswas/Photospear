package app.spherecam.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import app.spherecam.core.camera.PixelSize
import app.spherecam.core.capture.CaptureFailedException
import app.spherecam.core.capture.HdrBracketPlanner
import app.spherecam.core.capture.HdrBracketShot
import app.spherecam.core.capture.HdrMode
import app.spherecam.core.capture.StillMetadataMapper
import app.spherecam.core.capture.StillRequest
import app.spherecam.core.capture.StillResult
import app.spherecam.core.session.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private const val TAG_CAMERA2_GATEWAY = "SphereCamCapture"

// Maximum JPEG buffers held in ImageReader for single-frame captures (Prompt 11 Section 4.1).
private const val IMAGE_READER_MAX_IMAGES = 2

// Minimum JPEG buffers held in ImageReader for 3-shot HDR bursts plus 1 buffer headroom (Prompt 24).
private const val IMAGE_READER_MAX_IMAGES_HDR = 4

// Number of shots in one Pro HDR exposure bracket (−2 EV, 0 EV, +2 EV).
private const val HDR_BRACKET_COUNT = 3

// Bracket order indices inside a 3-shot HDR captureBurst submission.
private const val IDX_BRACKET_M2 = 0
private const val IDX_BRACKET_ZERO = 1
private const val IDX_BRACKET_P2 = 2

// Maximum base duration waiting for TotalCaptureResult + Image before aborting the shot.
private const val STILL_CAPTURE_TIMEOUT_MS = 4_000L

// Default fallback ISO until repeating preview metadata updates liveIso.
private const val DEFAULT_LIVE_ISO = 100

// Nanoseconds per millisecond conversion factor for burst timeout calculation.
private const val NS_PER_MS = 1_000_000L

// Minimum sensor frame duration (30 fps = 33.3 ms) when manual exposure is shorter than 1/30 s.
private const val MIN_MANUAL_FRAME_DURATION_NS = 33_333_333L

// Valid Android CaptureRequest.JPEG_QUALITY range.
private const val MIN_JPEG_QUALITY = 1
private const val MAX_JPEG_QUALITY = 100

/**
 * Hardware [CameraGateway] backed by [Camera2Controller] and a high-resolution JPEG [ImageReader].
 * Captures frames in sensor layout (`JPEG_ORIENTATION = 0`), writes them atomically, and maps
 * [TotalCaptureResult] timestamps and exposure metadata to [StillResult]. Supports 3-shot
 * `captureBurst` HDR brackets (−2 EV, 0 EV, +2 EV) with locked AWB and partial-burst rollback.
 */
class Camera2Gateway(
    private val appContext: Context,
    private val cameraManager: CameraManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : CameraGateway {

    private val gatewayLock = Any()

    private var imageReader: ImageReader? = null
    private var openOptions: CaptureOptions = CaptureOptions(awbLock = true, hdr = false, jpegQuality = 95)
    private var openedDescription: CameraDescription? = null
    private var openedFxPx: Double = 0.0
    private var pendingPreviewSurface: Surface? = null
    private var pendingImageDeferred: CompletableDeferred<Image>? = null
    private var pendingResultDeferred: CompletableDeferred<TotalCaptureResult>? = null
    private var pendingAcquiredImage: Image? = null
    private var pendingBurstResults: Array<CompletableDeferred<TotalCaptureResult>>? = null
    private var pendingBurstImageChannel: Channel<Image>? = null

    private var observerScope: CoroutineScope? = null
    private var liveObserverJob: Job? = null
    private var errorObserverJob: Job? = null

    private val loggedMissingFields = HashSet<String>()

    private val controller = Camera2Controller(
        cameraManager = cameraManager,
        extraSurfaces = {
            synchronized(gatewayLock) {
                val reader = imageReader
                if (reader != null) listOf(reader.surface) else emptyList()
            }
        }
    )

    private val _liveExposureTimeNs = MutableStateFlow(0L)
    override val liveExposureTimeNs: StateFlow<Long> = _liveExposureTimeNs.asStateFlow()

    private val _liveIso = MutableStateFlow(DEFAULT_LIVE_ISO)
    override val liveIso: StateFlow<Int> = _liveIso.asStateFlow()

    private val _previewSize = MutableStateFlow<PixelSize?>(null)
    override val previewSize: StateFlow<PixelSize?> = _previewSize.asStateFlow()

    private val _cameraError = MutableStateFlow<CameraUnavailableReason?>(null)
    override val cameraError: StateFlow<CameraUnavailableReason?> = _cameraError.asStateFlow()

    @Volatile
    override var awbLockedActual: Boolean = false
        private set

    @Volatile
    override var hdrSupportedActual: Boolean = false
        private set

    override suspend fun open(options: CaptureOptions): CameraInfo {
        closeInternal(clearPreviewSurface = false)

        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw CameraUnavailableException(CameraUnavailableReason.NO_PERMISSION)
        }

        val (description, resolved) = withContext(defaultDispatcher) {
            val desc = CameraCapabilities.pickMain(cameraManager)
                ?: throw CameraUnavailableException(CameraUnavailableReason.NO_CAMERA)
            desc to CameraCapabilities.resolve(desc)
        }

        val hdrSupport = description.hdrSupport()
        val maxImages = if (options.hdr && hdrSupport.isSupported) {
            IMAGE_READER_MAX_IMAGES_HDR
        } else {
            IMAGE_READER_MAX_IMAGES
        }

        val reader = ImageReader.newInstance(
            resolved.stillSize.width,
            resolved.stillSize.height,
            ImageFormat.JPEG,
            maxImages
        )

        synchronized(gatewayLock) {
            openOptions = options
            openedDescription = description
            openedFxPx = resolved.intrinsics.fx
            imageReader = reader
            awbLockedActual = false
            hdrSupportedActual = hdrSupport.isSupported
            _cameraError.value = null
            _previewSize.value = resolved.previewSize
        }

        try {
            controller.open(description)
        } catch (t: Throwable) {
            closeInternal(clearPreviewSurface = false)
            throw t
        }

        val cameraHandler = controller.cameraHandlerOrNull()
        if (cameraHandler == null) {
            closeInternal(clearPreviewSurface = false)
            throw CameraUnavailableException(CameraUnavailableReason.UNKNOWN)
        }

        reader.setOnImageAvailableListener(onImageAvailableListener, cameraHandler)

        val surfaceToAttach = synchronized(gatewayLock) {
            pendingPreviewSurface?.takeIf { it.isValid }
        }
        if (surfaceToAttach != null) {
            controller.setPreviewSurface(surfaceToAttach)
        }

        startObservers()
        return resolved.toCameraInfo()
    }

    override fun setPreviewSurface(surface: Surface?) {
        synchronized(gatewayLock) {
            pendingPreviewSurface = surface
        }
        controller.setPreviewSurface(surface)
    }

    override suspend fun beginCapture() {
        val (desc, opts) = synchronized(gatewayLock) { openedDescription to openOptions }
        val hdrActive = opts.hdr && (desc?.hdrSupport()?.isSupported == true)
        val wantsLock = opts.awbLock || hdrActive
        if (wantsLock && desc?.awbLockAvailable == true) {
            controller.awaitAwbConverged()
            controller.setAwbLock(true)
            awbLockedActual = true
        } else {
            controller.setAwbLock(false)
            awbLockedActual = false
        }
    }

    override fun endCapture() {
        awbLockedActual = false
        controller.setAwbLock(false)
    }

    override suspend fun takeStill(request: StillRequest): StillResult {
        return controller.stillCaptureMutex.withLock {
            val reader = synchronized(gatewayLock) { imageReader }
                ?: throw CaptureFailedException("CAMERA_CLOSED")

            val optionsSnapshot = synchronized(gatewayLock) { openOptions }
            val fxSnapshot = synchronized(gatewayLock) { openedFxPx }
            val hdrSupport = synchronized(gatewayLock) { openedDescription?.hdrSupport() }
                ?: HdrSupportInfo.UNSUPPORTED

            if (request.captureHdr && optionsSnapshot.hdr && hdrSupport.isSupported) {
                takeHdrBurst(
                    request = request,
                    reader = reader,
                    optionsSnapshot = optionsSnapshot,
                    fxPx = fxSnapshot,
                    hdrSupport = hdrSupport
                )
            } else {
                takeSingleStill(
                    request = request,
                    reader = reader,
                    optionsSnapshot = optionsSnapshot
                )
            }
        }
    }

    private suspend fun takeSingleStill(
        request: StillRequest,
        reader: ImageReader,
        optionsSnapshot: CaptureOptions
    ): StillResult {
        drainReader(reader)

        val resultDeferred = CompletableDeferred<TotalCaptureResult>()
        val imageDeferred = CompletableDeferred<Image>()

        val captureCtx = controller.awaitStillSession { abortEx ->
            failPendingShot(resultDeferred, imageDeferred, abortEx)
        }

        synchronized(gatewayLock) {
            if (imageReader !== reader) {
                controller.finishStillSession()
                throw CaptureFailedException("CAMERA_CLOSED")
            }
            pendingResultDeferred = resultDeferred
            pendingImageDeferred = imageDeferred
        }

        var capturedImage: Image? = null
        try {
            val captureRequest = buildStillRequest(
                ctx = captureCtx,
                targetSurface = reader.surface,
                options = optionsSnapshot
            )

            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    req: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    resultDeferred.complete(result)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    req: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    resultDeferred.completeExceptionally(
                        CaptureFailedException("CAMERA_FAILED_${failure.reason}")
                    )
                }
            }

            try {
                captureCtx.session.capture(captureRequest, captureCallback, captureCtx.handler)
            } catch (cae: CameraAccessException) {
                throw CaptureFailedException("CAMERA_ACCESS_${cae.reason}", cae)
            } catch (ise: IllegalStateException) {
                throw CaptureFailedException("CAMERA_CLOSED", ise)
            }

            val pair = withTimeoutOrNull(STILL_CAPTURE_TIMEOUT_MS) {
                val result = resultDeferred.await()
                val image = imageDeferred.await()
                result to image
            } ?: throw CaptureFailedException("TIMEOUT")

            val (totalResult, image) = pair
            capturedImage = image

            val jpegBytes = extractJpegBytes(image)
            synchronized(gatewayLock) {
                if (pendingAcquiredImage === image) pendingAcquiredImage = null
            }
            image.close()
            capturedImage = null

            withContext(ioDispatcher) {
                AtomicFile.writeAtomically(request.destination, jpegBytes)
            }

            val mapped = StillMetadataMapper.map(
                relativeFile = request.relativeFile,
                raw = StillMetadataMapper.RawStillMetadata(
                    exposureTimeNs = totalResult.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    iso = totalResult.get(CaptureResult.SENSOR_SENSITIVITY),
                    focusDistanceDiopters = totalResult.get(CaptureResult.LENS_FOCUS_DISTANCE),
                    sensorTimestampNs = totalResult.get(CaptureResult.SENSOR_TIMESTAMP),
                    timestampSource = captureCtx.description.timestampSource
                )
            )
            logMissingMetadataOnce(mapped.missingFields)
            return mapped.stillResult
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            capturedImage?.close()
            val leftoverImage = synchronized(gatewayLock) {
                if (pendingImageDeferred === imageDeferred) pendingImageDeferred = null
                if (pendingResultDeferred === resultDeferred) pendingResultDeferred = null
                pendingAcquiredImage.also { pendingAcquiredImage = null }
            }
            leftoverImage?.close()
            imageDeferred.cancel()
            resultDeferred.cancel()
            controller.finishStillSession()
        }
    }

    private suspend fun takeHdrBurst(
        request: StillRequest,
        reader: ImageReader,
        optionsSnapshot: CaptureOptions,
        fxPx: Double,
        hdrSupport: HdrSupportInfo
    ): StillResult {
        val limits = hdrSupport.limits ?: throw CaptureFailedException("HDR_UNSUPPORTED")
        val plan = HdrBracketPlanner.plan(
            baseExposureNs = _liveExposureTimeNs.value,
            baseIso = _liveIso.value,
            fxPx = fxPx,
            limits = limits
        )

        drainReader(reader)

        val resultDeferreds = Array(HDR_BRACKET_COUNT) { CompletableDeferred<TotalCaptureResult>() }
        val imageChannel = Channel<Image>(
            capacity = HDR_BRACKET_COUNT,
            onUndeliveredElement = { img -> runCatching { img.close() } }
        )

        val captureCtx = controller.awaitStillSession { abortEx ->
            failPendingBurst(resultDeferreds, imageChannel, abortEx)
        }

        synchronized(gatewayLock) {
            if (imageReader !== reader) {
                imageChannel.close()
                controller.finishStillSession()
                throw CaptureFailedException("CAMERA_CLOSED")
            }
            pendingBurstResults = resultDeferreds
            pendingBurstImageChannel = imageChannel
        }

        val (m2File, p2File) = bracketSiblingFiles(request.destination)
        val (m2Rel, p2Rel) = bracketSiblingRelPaths(request.relativeFile, m2File.name, p2File.name)
        val acquiredImages = ArrayList<Image>(HDR_BRACKET_COUNT)

        try {
            val requests = plan.shots.mapIndexed { idx, shot ->
                buildHdrBracketRequest(
                    ctx = captureCtx,
                    targetSurface = reader.surface,
                    options = optionsSnapshot,
                    mode = limits.mode,
                    shot = shot,
                    tag = idx
                )
            }

            val burstCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    req: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val idx = req.tag as? Int ?: return
                    if (idx in 0 until HDR_BRACKET_COUNT) {
                        resultDeferreds[idx].complete(result)
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    req: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    val err = CaptureFailedException("HDR_BURST_FAILED_${failure.reason}")
                    failPendingBurst(resultDeferreds, imageChannel, err)
                }

                override fun onCaptureSequenceAborted(
                    session: CameraCaptureSession,
                    sequenceId: Int
                ) {
                    val err = CaptureFailedException("HDR_BURST_ABORTED")
                    failPendingBurst(resultDeferreds, imageChannel, err)
                }
            }

            try {
                captureCtx.session.captureBurst(requests, burstCallback, captureCtx.handler)
            } catch (cae: CameraAccessException) {
                throw CaptureFailedException("CAMERA_ACCESS_${cae.reason}", cae)
            } catch (ise: IllegalStateException) {
                throw CaptureFailedException("CAMERA_CLOSED", ise)
            }

            val totalExposureMs = plan.shots.sumOf { it.exposureNs } / NS_PER_MS
            val timeoutMs = maxOf(STILL_CAPTURE_TIMEOUT_MS, totalExposureMs + STILL_CAPTURE_TIMEOUT_MS)

            val burstPair = withTimeoutOrNull(timeoutMs) {
                val results = ArrayList<TotalCaptureResult>(HDR_BRACKET_COUNT)
                for (i in 0 until HDR_BRACKET_COUNT) {
                    results.add(resultDeferreds[i].await())
                }
                val payloads = ArrayList<ByteArray>(HDR_BRACKET_COUNT)
                for (i in 0 until HDR_BRACKET_COUNT) {
                    val img = try {
                        imageChannel.receive()
                    } catch (t: Throwable) {
                        throw (t as? CaptureFailedException)
                            ?: CaptureFailedException("HDR_IMAGE_CHANNEL_CLOSED", t)
                    }
                    acquiredImages.add(img)
                    payloads.add(extractJpegBytes(img))
                    img.close()
                    acquiredImages.removeAt(acquiredImages.lastIndex)
                }
                results to payloads
            } ?: throw CaptureFailedException("TIMEOUT")

            val (totalResults, jpegPayloads) = burstPair

            withContext(ioDispatcher) {
                AtomicFile.writeAtomically(m2File, jpegPayloads[IDX_BRACKET_M2])
                AtomicFile.writeAtomically(request.destination, jpegPayloads[IDX_BRACKET_ZERO])
                AtomicFile.writeAtomically(p2File, jpegPayloads[IDX_BRACKET_P2])
            }

            val zeroResult = totalResults[IDX_BRACKET_ZERO]
            val mapped = StillMetadataMapper.map(
                relativeFile = request.relativeFile,
                raw = StillMetadataMapper.RawStillMetadata(
                    exposureTimeNs = zeroResult.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    iso = zeroResult.get(CaptureResult.SENSOR_SENSITIVITY),
                    focusDistanceDiopters = zeroResult.get(CaptureResult.LENS_FOCUS_DISTANCE),
                    sensorTimestampNs = zeroResult.get(CaptureResult.SENSOR_TIMESTAMP),
                    timestampSource = captureCtx.description.timestampSource
                )
            )
            logMissingMetadataOnce(mapped.missingFields)

            val firstTimestamp = totalResults[IDX_BRACKET_M2].get(CaptureResult.SENSOR_TIMESTAMP)
            val lastTimestamp = totalResults[IDX_BRACKET_P2].get(CaptureResult.SENSOR_TIMESTAMP)
            val lastExposureNs = (totalResults[IDX_BRACKET_P2].get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
                .coerceAtLeast(0L)
            val burstStart = if (mapped.stillResult.timestampsComparable && firstTimestamp != null) {
                firstTimestamp
            } else {
                null
            }
            val burstEnd = if (mapped.stillResult.timestampsComparable && lastTimestamp != null) {
                lastTimestamp + lastExposureNs
            } else {
                null
            }

            return mapped.stillResult.copy(
                exposureFiles = listOf(m2Rel, p2Rel),
                burstStartNs = burstStart,
                burstEndNs = burstEnd
            )
        } catch (t: Throwable) {
            deleteQuietly(m2File)
            deleteQuietly(request.destination)
            deleteQuietly(p2File)
            throw t
        } finally {
            for (img in acquiredImages) {
                runCatching { img.close() }
            }
            synchronized(gatewayLock) {
                if (pendingBurstResults === resultDeferreds) pendingBurstResults = null
                if (pendingBurstImageChannel === imageChannel) pendingBurstImageChannel = null
            }
            imageChannel.close()
            for (d in resultDeferreds) {
                d.cancel()
            }
            controller.finishStillSession()
        }
    }

    override fun close() {
        closeInternal(clearPreviewSurface = false)
    }

    private fun closeInternal(clearPreviewSurface: Boolean) {
        val readerToClose: ImageReader?
        val scopeToCancel: CoroutineScope?
        val imgDef: CompletableDeferred<Image>?
        val resDef: CompletableDeferred<TotalCaptureResult>?
        val burstResDefs: Array<CompletableDeferred<TotalCaptureResult>>?
        val burstChannel: Channel<Image>?
        synchronized(gatewayLock) {
            readerToClose = imageReader
            imageReader = null
            openedDescription = null
            openedFxPx = 0.0
            if (clearPreviewSurface) {
                pendingPreviewSurface = null
            }
            imgDef = pendingImageDeferred
            resDef = pendingResultDeferred
            burstResDefs = pendingBurstResults
            burstChannel = pendingBurstImageChannel
            pendingImageDeferred = null
            pendingResultDeferred = null
            pendingBurstResults = null
            pendingBurstImageChannel = null
            scopeToCancel = observerScope
            observerScope = null
            liveObserverJob = null
            errorObserverJob = null
        }

        awbLockedActual = false
        hdrSupportedActual = false
        _previewSize.value = null
        _cameraError.value = null

        val abortEx = CaptureFailedException("CAMERA_CLOSED")
        resDef?.completeExceptionally(abortEx)
        imgDef?.completeExceptionally(abortEx)
        if (burstResDefs != null && burstChannel != null) {
            failPendingBurst(burstResDefs, burstChannel, abortEx)
        } else {
            burstChannel?.close(abortEx)
        }

        scopeToCancel?.cancel()
        controller.close()
        runCatching { readerToClose?.setOnImageAvailableListener(null, null) }
        runCatching { readerToClose?.close() }
    }

    private fun startObservers() {
        val scope = CoroutineScope(SupervisorJob() + defaultDispatcher)
        synchronized(gatewayLock) {
            observerScope?.cancel()
            observerScope = scope
            liveObserverJob = scope.launch {
                controller.live.collect { live ->
                    _liveExposureTimeNs.value = live.exposureTimeNs
                    if (live.iso > 0) {
                        _liveIso.value = live.iso
                    }
                }
            }
            errorObserverJob = scope.launch {
                controller.state.collect { controllerState ->
                    if (controllerState is ControllerState.Error) {
                        _cameraError.value = controllerState.reason
                    }
                }
            }
        }
    }

    private fun buildStillRequest(
        ctx: StillCaptureContext,
        targetSurface: Surface,
        options: CaptureOptions
    ): CaptureRequest {
        val builder = ctx.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        applySharedStillBuilderOptions(
            builder = builder,
            ctx = ctx,
            targetSurface = targetSurface,
            options = options,
            lockAwb = ctx.awbLocked
        )
        return builder.build()
    }

    private fun buildHdrBracketRequest(
        ctx: StillCaptureContext,
        targetSurface: Surface,
        options: CaptureOptions,
        mode: HdrMode,
        shot: HdrBracketShot,
        tag: Int
    ): CaptureRequest {
        val builder = ctx.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        // Lock AWB across all three bracket exposures to prevent hue banding in Mertens fusion.
        applySharedStillBuilderOptions(
            builder = builder,
            ctx = ctx,
            targetSurface = targetSurface,
            options = options,
            lockAwb = true
        )
        when (mode) {
            HdrMode.MANUAL_SENSOR -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shot.exposureNs)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, shot.iso)
                val maxDur = ctx.description.maxFrameDurationNs
                val frameDur = if (maxDur != null) {
                    maxOf(shot.exposureNs, MIN_MANUAL_FRAME_DURATION_NS).coerceAtMost(maxDur)
                } else {
                    maxOf(shot.exposureNs, MIN_MANUAL_FRAME_DURATION_NS)
                }
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDur)
            }

            HdrMode.AE_COMPENSATION -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, shot.aeCompIndex)
            }
        }
        builder.setTag(tag)
        return builder.build()
    }

    private fun applySharedStillBuilderOptions(
        builder: CaptureRequest.Builder,
        ctx: StillCaptureContext,
        targetSurface: Surface,
        options: CaptureOptions,
        lockAwb: Boolean
    ) {
        builder.addTarget(targetSurface)
        builder.set(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
        )
        controller.applyCommonRequestControls(builder, ctx.description, lockAwb)
        builder.set(CaptureRequest.JPEG_ORIENTATION, 0)
        builder.set(
            CaptureRequest.JPEG_QUALITY,
            options.jpegQuality.coerceIn(MIN_JPEG_QUALITY, MAX_JPEG_QUALITY).toByte()
        )
        if (ctx.description.jpegThumbnailSizes.any { it.width == 0 && it.height == 0 }) {
            builder.set(CaptureRequest.JPEG_THUMBNAIL_SIZE, Size(0, 0))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            ctx.description.distortionModes.contains(CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        ) {
            builder.set(
                CaptureRequest.DISTORTION_CORRECTION_MODE,
                CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
            )
        }
    }

    private fun extractJpegBytes(image: Image): ByteArray {
        val plane = image.planes.firstOrNull()
            ?: throw CaptureFailedException("EMPTY_IMAGE")
        val buffer = plane.buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    private fun drainReader(reader: ImageReader) {
        while (true) {
            val stale = runCatching { reader.acquireNextImage() }.getOrNull() ?: break
            stale.close()
        }
    }

    private fun failPendingShot(
        resultDeferred: CompletableDeferred<TotalCaptureResult>,
        imageDeferred: CompletableDeferred<Image>,
        error: CaptureFailedException
    ) {
        resultDeferred.completeExceptionally(error)
        imageDeferred.completeExceptionally(error)
    }

    private fun failPendingBurst(
        resultDeferreds: Array<CompletableDeferred<TotalCaptureResult>>,
        imageChannel: Channel<Image>,
        error: CaptureFailedException
    ) {
        for (deferred in resultDeferreds) {
            deferred.completeExceptionally(error)
        }
        imageChannel.close(error)
    }

    private fun bracketSiblingFiles(zeroFile: File): Pair<File, File> {
        val parent = zeroFile.parentFile
        val stem = zeroFile.nameWithoutExtension
        val ext = zeroFile.extension.ifEmpty { "jpg" }
        return File(parent, "${stem}_m2.$ext") to File(parent, "${stem}_p2.$ext")
    }

    private fun bracketSiblingRelPaths(
        zeroRelPath: String,
        m2Name: String,
        p2Name: String
    ): Pair<String, String> {
        val slash = zeroRelPath.lastIndexOf('/')
        return if (slash >= 0) {
            val prefix = zeroRelPath.substring(0, slash + 1)
            (prefix + m2Name) to (prefix + p2Name)
        } else {
            m2Name to p2Name
        }
    }

    private fun deleteQuietly(file: File) {
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    private fun logMissingMetadataOnce(fields: List<String>) {
        if (fields.isEmpty()) return
        synchronized(loggedMissingFields) {
            for (field in fields) {
                if (loggedMissingFields.add(field)) {
                    Log.w(TAG_CAMERA2_GATEWAY, "Camera still metadata missing $field; using fallback default")
                }
            }
        }
    }

    private val onImageAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
        val burstChannel = synchronized(gatewayLock) { pendingBurstImageChannel }
        if (burstChannel != null) {
            val sent = burstChannel.trySend(image)
            if (!sent.isSuccess) {
                image.close()
            }
            return@OnImageAvailableListener
        }
        val completed = synchronized(gatewayLock) {
            val target = pendingImageDeferred
            if (target != null && target.complete(image)) {
                pendingAcquiredImage = image
                true
            } else {
                false
            }
        }
        if (!completed) {
            image.close()
        }
    }
}
