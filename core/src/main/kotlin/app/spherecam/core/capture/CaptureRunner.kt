package app.spherecam.core.capture

import app.spherecam.core.grid.CameraBasis
import app.spherecam.core.grid.GridPlan
import app.spherecam.core.math.Quat
import app.spherecam.core.session.FrameRecord
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionFinalizer
import app.spherecam.core.session.SessionStore
import app.spherecam.core.stitch.StitchGps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.tan

// Minimum snapshot publish interval in nanoseconds (16 ms ~ 60 Hz UI refresh target).
private const val SNAPSHOT_MIN_INTERVAL_NS = 16_000_000L

// Watchdog polling interval in milliseconds per Prompt 09 requirement 5.
private const val WATCHDOG_POLL_INTERVAL_MS = 100L

// Reason string emitted when persisting a captured frame or session.json fails.
private const val STORAGE_FAILURE_REASON = "STORAGE"

// Fallback failure reason when an unexpected non-cancellation throwable occurs during shutter capture.
private const val UNKNOWN_FAILURE_REASON = "CAPTURE_FAILED"

// Degrees-to-radians conversion factor and half-angle multiplier for footprint corner projection.
private const val DEG_TO_RAD = PI / 180.0
private const val HALF = 0.5

// Extra event buffer capacity per CONTRACT CaptureRunner API.
private const val EVENTS_EXTRA_BUFFER_CAPACITY = 64

/**
 * Pure-Kotlin capture coordinator connecting live orientation samples -> [CaptureStateMachine] ->
 * [ShutterPort] -> [SessionStore] on a single thread-confined processing coroutine.
 */
class CaptureRunner(
    private val scope: CoroutineScope,
    private val plan: GridPlan,
    private val startHeadingDeg: Double,
    initialSession: SessionFile,
    private val store: SessionStore,
    private val shutter: ShutterPort,
    private val exposureNs: () -> Long,
    private val fxPx: Double,
    private val nowMs: () -> Long,
    private val ioDispatcher: CoroutineDispatcher,
    private val headingOffsetDeg: Double = initialSession.capture?.headingOffsetDeg ?: 0.0,
    private val hasSpaceForNextShot: suspend () -> Boolean = { true },
    private val captureHdr: Boolean = false
) {
    private sealed interface Msg {
        data class Sample(val input: OrientationInput, val receivedMs: Long) : Msg
        data class WatchdogTick(val currentMs: Long) : Msg
        data class ShotFinished(
            val nodeId: Int,
            val frameId: Int,
            val dest: File,
            val result: Result<StillResult>
        ) : Msg
        data class LowStorage(val nodeId: Int) : Msg
        data class SetGps(val gps: StitchGps) : Msg
        data object ManualShutter : Msg
        data class Undo(val reply: CompletableDeferred<Boolean>) : Msg
        data class Finish(val force: Boolean, val reply: CompletableDeferred<FinishOutcome>) : Msg
    }

    private val sessionId: String = initialSession.sessionId
    private val tanH: Double = tan(plan.portraitHFovDeg * DEG_TO_RAD * HALF)
    private val tanV: Double = tan(plan.portraitVFovDeg * DEG_TO_RAD * HALF)
    private val nodeIdToIndex: Map<String, Int> = plan.nodes.associate { it.nodeId to it.id }
    private val stateHeadingDeg: Double = startHeadingDeg + headingOffsetDeg

    private var currentSession: SessionFile = initialSession
    private val session = CaptureSession(plan, startHeadingDeg, initialSession.frames)
    private var machine = CaptureStateMachine(
        plan = plan,
        startHeadingDeg = stateHeadingDeg,
        alreadyCaptured = session.capturedNodeIds(),
        hdrMode = captureHdr
    )

    private var footprints: List<Footprint> = buildFootprints(initialSession.frames)
    private var lastSampleWallMs: Long = nowMs()
    private var newestSampleTimestampNs: Long = 0L
    private var latestQuat: Quat? = null
    private var lastPublishedSampleNs: Long = Long.MIN_VALUE
    private var lastPublishedUi: CaptureUiState = machine.currentUi()
    private var isStalled: Boolean = false
    private var allNodesEmitted: Boolean = false

    private val channel = Channel<Msg>(Channel.UNLIMITED)

    private val _snapshot = MutableStateFlow(
        CaptureSnapshot(
            q = null,
            timestampNs = 0L,
            ui = lastPublishedUi,
            footprints = footprints
        )
    )
    val snapshot: StateFlow<CaptureSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<CaptureEvent>(
        replay = 0,
        extraBufferCapacity = EVENTS_EXTRA_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<CaptureEvent> = _events.asSharedFlow()

    private var orientationFlow: Flow<OrientationInput>? = null
    private var loopJob: Job? = null
    private var sensorJob: Job? = null
    private var watchdogJob: Job? = null
    private var started: Boolean = false
    private var stopped: Boolean = false

    fun start(orientation: Flow<OrientationInput>) {
        if (started || stopped) return
        started = true
        orientationFlow = orientation
        lastSampleWallMs = nowMs()

        loopJob = scope.launch {
            try {
                for (msg in channel) {
                    if (stopped) break
                    when (msg) {
                        is Msg.Sample -> handleSample(msg)
                        is Msg.WatchdogTick -> handleWatchdogTick(msg.currentMs)
                        is Msg.ShotFinished -> handleShotFinished(msg)
                        is Msg.LowStorage -> handleLowStorage(msg.nodeId)
                        is Msg.SetGps -> handleSetGps(msg.gps)
                        Msg.ManualShutter -> handleManualShutter()
                        is Msg.Undo -> handleUndo(msg.reply)
                        is Msg.Finish -> handleFinish(msg.force, msg.reply)
                    }
                    if (stopped) break
                }
            } finally {
                channel.close()
            }
        }

        startSensorAndWatchdog()
    }

    fun pause() {
        if (!started || stopped) return
        sensorJob?.cancel()
        sensorJob = null
        watchdogJob?.cancel()
        watchdogJob = null
    }

    fun resume() {
        if (!started || stopped) return
        if (sensorJob?.isActive == true) return
        lastSampleWallMs = nowMs()
        startSensorAndWatchdog()
    }

    fun manualShutter() {
        if (!started || stopped) return
        channel.trySend(Msg.ManualShutter)
    }

    fun updateGps(gps: StitchGps) {
        if (!started || stopped) return
        channel.trySend(Msg.SetGps(gps))
    }

    suspend fun undo(): Boolean {
        if (!started || stopped) return false
        val reply = CompletableDeferred<Boolean>()
        if (channel.trySend(Msg.Undo(reply)).isFailure) return false
        return try {
            reply.await()
        } catch (_: CancellationException) {
            false
        }
    }

    suspend fun finish(force: Boolean): FinishOutcome {
        if (!started || stopped) return FinishOutcome.Busy
        val reply = CompletableDeferred<FinishOutcome>()
        if (channel.trySend(Msg.Finish(force, reply)).isFailure) return FinishOutcome.Busy
        return reply.await()
    }

    suspend fun discard() {
        stopped = true
        sensorJob?.cancel()
        sensorJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        channel.close()
        loopJob?.cancelAndJoin()
        loopJob = null
        withContext(ioDispatcher) {
            store.delete(sessionId)
        }
    }

    fun stop() {
        stopped = true
        sensorJob?.cancel()
        sensorJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        channel.close()
        loopJob?.cancel()
        loopJob = null
    }

    private fun startSensorAndWatchdog() {
        val flow = orientationFlow ?: return
        sensorJob?.cancel()
        sensorJob = scope.launch {
            flow.collect { input ->
                channel.trySend(Msg.Sample(input, nowMs()))
            }
        }

        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (currentCoroutineContext().isActive && !stopped) {
                delay(WATCHDOG_POLL_INTERVAL_MS)
                if (!stopped) {
                    channel.trySend(Msg.WatchdogTick(nowMs()))
                }
            }
        }
    }

    private fun handleSample(msg: Msg.Sample) {
        val input = msg.input
        lastSampleWallMs = msg.receivedMs
        newestSampleTimestampNs = maxOf(newestSampleTimestampNs, input.timestampNs)
        latestQuat = input.quat

        var stallCleared = false
        if (isStalled) {
            isStalled = false
            machine.onSensorStall(false)
            _events.tryEmit(CaptureEvent.SensorStalled(false))
            stallCleared = true
        }

        val prevPhase = machine.currentUi().phase
        val maxSpeed = BlurBudget.maxAngularSpeedRadPerSec(exposureNs(), fxPx)
        session.onSample(input.timestampNs, input.quat)
        val step = machine.onOrientation(input, maxSpeed)

        if (prevPhase == CapturePhase.READY && step.ui.phase == CapturePhase.HOLDING) {
            val holdNode = step.ui.candidateId ?: step.ui.guidedTargetId ?: 0
            _events.tryEmit(CaptureEvent.HoldStarted(holdNode))
        }

        val cmd = step.command
        if (cmd is CaptureCommand.FireShutter) {
            launchShutter(cmd.nodeId)
        }

        val uiChanged = step.ui != lastPublishedUi
        val cmdEmitted = cmd != null
        val intervalElapsed = lastPublishedSampleNs == Long.MIN_VALUE ||
            (input.timestampNs - lastPublishedSampleNs) >= SNAPSHOT_MIN_INTERVAL_NS

        if (stallCleared || uiChanged || cmdEmitted || intervalElapsed) {
            publishSnapshot(input.quat, input.timestampNs, step.ui)
        }
    }

    private fun handleWatchdogTick(currentMs: Long) {
        if (!isStalled && (currentMs - lastSampleWallMs) > CaptureTuning.SENSOR_STALL_MS) {
            isStalled = true
            machine.onSensorStall(true)
            _events.tryEmit(CaptureEvent.SensorStalled(true))
            publishSnapshot(latestQuat, newestSampleTimestampNs, machine.currentUi())
        }
    }

    private fun handleManualShutter() {
        val step = machine.onManualShutter()
        val cmd = step.command
        if (cmd is CaptureCommand.FireShutter) {
            launchShutter(cmd.nodeId)
            publishSnapshot(latestQuat, newestSampleTimestampNs, step.ui)
        } else if (step.ui != lastPublishedUi) {
            publishSnapshot(latestQuat, newestSampleTimestampNs, step.ui)
        }
    }

    private fun launchShutter(nodeId: Int) {
        val frameId = session.frames.size
        val relFile = String.format(Locale.US, "frames/f%03d.jpg", frameId)
        val dest = store.frameFile(sessionId, frameId)

        scope.launch {
            val spaceOk = try {
                hasSpaceForNextShot()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                true
            }
            if (!spaceOk) {
                channel.trySend(Msg.LowStorage(nodeId))
                return@launch
            }
            _events.tryEmit(CaptureEvent.ShutterFired(nodeId))
            val result = try {
                Result.success(
                    shutter.takeStill(
                        StillRequest(
                            frameId = frameId,
                            nodeId = nodeId,
                            destination = dest,
                            relativeFile = relFile,
                            captureHdr = captureHdr
                        )
                    )
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            channel.trySend(Msg.ShotFinished(nodeId, frameId, dest, result))
        }
    }

    private fun handleLowStorage(nodeId: Int) {
        machine.onStorageLow(nodeId)
        pause()
        publishSnapshot(latestQuat, newestSampleTimestampNs, machine.currentUi())
        _events.tryEmit(CaptureEvent.LowStorage)
    }

    private suspend fun handleSetGps(gps: StitchGps) {
        val cap = currentSession.capture ?: return
        val updated = currentSession.copy(capture = cap.copy(gps = gps))
        val writeResult = withContext(ioDispatcher) {
            runCatching { store.write(updated) }
        }
        if (writeResult.isSuccess) {
            currentSession = updated
        }
    }

    private suspend fun handleShotFinished(msg: Msg.ShotFinished) {
        val tNs = newestSampleTimestampNs
        val result = msg.result
        if (result.isSuccess) {
            val still = result.getOrThrow()
            val record = session.addFrame(msg.nodeId, still, tNs)
            val updatedSession = session.toSessionFile(currentSession)
            val writeResult = withContext(ioDispatcher) {
                runCatching { store.write(updatedSession) }
            }
            if (writeResult.isSuccess) {
                currentSession = updatedSession
                footprints = footprints + footprintFor(record, msg.nodeId)
                machine.onShutterCompleted(msg.nodeId, tNs)
                val ui = machine.currentUi()
                publishSnapshot(latestQuat, newestSampleTimestampNs, ui)
                _events.tryEmit(CaptureEvent.ShotSaved(record.id, session.frames.size))
                if (ui.phase == CapturePhase.FINISHED && !allNodesEmitted) {
                    allNodesEmitted = true
                    _events.tryEmit(CaptureEvent.AllNodesCaptured)
                }
            } else {
                session.removeLast()
                val sessionDir = store.sessionDir(sessionId)
                withContext(ioDispatcher) {
                    if (msg.dest.exists()) {
                        msg.dest.delete()
                    }
                    for (rel in still.exposureFiles.orEmpty()) {
                        val expFile = File(sessionDir, rel)
                        if (expFile.exists()) {
                            expFile.delete()
                        }
                    }
                }
                machine.onShutterFailed(msg.nodeId, STORAGE_FAILURE_REASON, tNs)
                publishSnapshot(latestQuat, newestSampleTimestampNs, machine.currentUi())
                _events.tryEmit(CaptureEvent.ShotFailed(STORAGE_FAILURE_REASON))
            }
        } else {
            val ex = result.exceptionOrNull()
            val reason = (ex as? CaptureFailedException)?.reason
                ?: ex?.message
                ?: UNKNOWN_FAILURE_REASON
            machine.onShutterFailed(msg.nodeId, reason, tNs)
            publishSnapshot(latestQuat, newestSampleTimestampNs, machine.currentUi())
            _events.tryEmit(CaptureEvent.ShotFailed(reason))
        }
    }

    private suspend fun handleUndo(reply: CompletableDeferred<Boolean>) {
        try {
            if (machine.currentUi().phase == CapturePhase.CAPTURING || session.frames.isEmpty()) {
                reply.complete(false)
                return
            }
            val removedFrame = session.removeLast()
            if (removedFrame == null) {
                reply.complete(false)
                return
            }
            val undoneNodeId = machine.undoLast()
            val removedNodeId = resolveNodeId(removedFrame)
            if (undoneNodeId == null || removedNodeId == null || undoneNodeId != removedNodeId) {
                machine = CaptureStateMachine(
                    plan = plan,
                    startHeadingDeg = stateHeadingDeg,
                    alreadyCaptured = session.capturedNodeIds(),
                    hdrMode = captureHdr
                )
            }

            val frameFile = store.frameFile(sessionId, removedFrame.id)
            val sessionDir = store.sessionDir(sessionId)
            withContext(ioDispatcher) {
                if (frameFile.exists()) {
                    frameFile.delete()
                }
                for (rel in removedFrame.exposureFiles.orEmpty()) {
                    val expFile = File(sessionDir, rel)
                    if (expFile.exists()) {
                        expFile.delete()
                    }
                }
            }
            val updatedSession = session.toSessionFile(currentSession)
            withContext(ioDispatcher) {
                store.write(updatedSession)
            }
            currentSession = updatedSession
            footprints = buildFootprints(updatedSession.frames)
            allNodesEmitted = false
            publishSnapshot(latestQuat, newestSampleTimestampNs, machine.currentUi())
            reply.complete(true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            if (!reply.isCompleted) {
                reply.complete(false)
            }
        }
    }

    private suspend fun handleFinish(force: Boolean, reply: CompletableDeferred<FinishOutcome>) {
        try {
            if (machine.currentUi().phase == CapturePhase.CAPTURING) {
                reply.complete(FinishOutcome.Busy)
                return
            }
            val capturedCount = session.frames.size
            if (capturedCount < CaptureTuning.MIN_FRAMES_TO_FINISH) {
                reply.complete(FinishOutcome.TooFewFrames(capturedCount))
                return
            }
            val report = machine.finishReport()
            if (!report.complete && !force) {
                reply.complete(FinishOutcome.NeedsReview(report))
                return
            }
            val finalized = SessionFinalizer.finalizeCapture(
                session = session.toSessionFile(currentSession),
                portraitHFovDeg = plan.portraitHFovDeg,
                portraitVFovDeg = plan.portraitVFovDeg
            )
            withContext(ioDispatcher) {
                store.write(finalized)
            }
            currentSession = finalized
            stopped = true
            sensorJob?.cancel()
            sensorJob = null
            watchdogJob?.cancel()
            watchdogJob = null
            reply.complete(FinishOutcome.Finished(report, finalized))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!reply.isCompleted) {
                reply.completeExceptionally(t)
            }
        }
    }

    private fun publishSnapshot(q: Quat?, timestampNs: Long, ui: CaptureUiState) {
        lastPublishedUi = ui
        lastPublishedSampleNs = timestampNs
        _snapshot.value = CaptureSnapshot(
            q = q,
            timestampNs = timestampNs,
            ui = ui,
            footprints = footprints
        )
    }

    private fun buildFootprints(frames: List<FrameRecord>): List<Footprint> =
        frames.map { frame ->
            val nodeId = resolveNodeId(frame) ?: 0
            footprintFor(frame, nodeId)
        }

    private fun footprintFor(frame: FrameRecord, nodeId: Int): Footprint {
        val basis = CameraBasis.fromQuaternion(frame.quat.toQuat())
        val rightOffset = basis.right * tanH
        val upOffset = basis.up * tanV
        val tl = (basis.forward - rightOffset + upOffset).normalized()
        val tr = (basis.forward + rightOffset + upOffset).normalized()
        val br = (basis.forward + rightOffset - upOffset).normalized()
        val bl = (basis.forward - rightOffset - upOffset).normalized()
        return Footprint(
            frameId = frame.id,
            nodeId = nodeId,
            corners = listOf(tl, tr, br, bl)
        )
    }

    private fun resolveNodeId(frame: FrameRecord): Int? {
        frame.nodeId?.let { nodeIdToIndex[it]?.let { idx -> return idx } }
        return plan.nodes.firstOrNull { it.ring == frame.ring && it.index == frame.index }?.id
    }
}
