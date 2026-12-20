package app.spherecam.stitcher

import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.HeadingSection
import app.spherecam.core.session.OutputSection
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.stitch.DegradeDecision
import app.spherecam.core.stitch.DegradePolicy
import app.spherecam.core.stitch.JobQueueStore
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchJob
import app.spherecam.core.stitch.StitchJson
import app.spherecam.core.stitch.StitchMessages
import app.spherecam.core.stitch.StitchReportParser
import app.spherecam.core.stitch.StitchRequestFactory
import app.spherecam.core.stitch.StitchStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

// Output proxy & thumbnail relative paths matching CONTRACT `runtime_files`.
private const val OUTPUT_PROXY_REL = "out/pano_view.jpg"
private const val OUTPUT_THUMB_REL = "out/pano_thumb.jpg"

// Minimum interval between progress disk writes to queue.json so flash isn't thrashed mid-stitch.
private const val PROGRESS_PERSIST_MIN_INTERVAL_MS = 1000L

// Complete progress scale in tenths of a percent (`1000 == 100.0%`).
private const val COMPLETE_TENTHS = 1000
private const val NS_TO_MS = 1_000_000L
private const val LOG_TAG_RUNNER = "JobRunner"
private const val LOG_TAG_STAGE = "Stage"
private const val LOG_TAG_NATIVE = "Native"

interface JobCallbacks {
    fun onQueueSnapshot(queueJson: String)
    fun onJobProgress(jobId: String, stageId: Int, tenthsOfPercent: Int, current: Int, total: Int)
    fun onJobStateChanged(
        jobId: String,
        state: JobState,
        errorCode: Int,
        errorMessage: String?,
        mediaUri: String?
    )
    fun onJobSucceeded(job: StitchJob)
    fun onJobFailed(job: StitchJob, errorLabel: String)
}

/**
 * Runs one queued [StitchJob] to completion using [StitchEngine], applying the degradation ladder,
 * thermal thread throttling, rolling file logging, work cleanup on DONE, and single-writer rules
 * on `session.json` and `queue/queue.json` inside the `:stitcher` process.
 */
class JobRunner(
    private val sessionsRoot: File,
    private val queueStore: JobQueueStore,
    private val memoryProbe: MemoryBudgetProvider,
    private val softwareLabel: String,
    private val engineFactory: () -> StitchEngine,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
    private val thermalThrottledProvider: () -> Boolean = { false },
    private val stitchLogger: RollingStitchLogger? = null
) {

    @Volatile
    private var activeCancelFlag: AtomicBoolean? = null

    @Volatile
    private var activeTimeoutFlag: AtomicBoolean? = null

    @Volatile
    private var activePauseReason: app.spherecam.core.stitch.GatePauseReason? = null

    @Volatile
    var activeJobId: String? = null
        private set

    fun requestCancel(jobId: String? = null): Boolean {
        val current = activeJobId ?: return false
        if (jobId != null && jobId != current) return false
        activeCancelFlag?.set(true)
        return true
    }

    fun requestTimeoutPause(): Boolean {
        val flag = activeTimeoutFlag ?: return false
        flag.set(true)
        activeCancelFlag?.set(true)
        return true
    }

    fun requestGatePause(reason: app.spherecam.core.stitch.GatePauseReason): Boolean {
        if (reason == app.spherecam.core.stitch.GatePauseReason.NONE) return false
        if (activeJobId == null) return false
        activePauseReason = reason
        activeCancelFlag?.set(true)
        return true
    }

    suspend fun runJob(
        job: StitchJob,
        callbacks: JobCallbacks
    ) {
        val cancelFlag = AtomicBoolean(false)
        val timeoutFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        activeTimeoutFlag = timeoutFlag
        activePauseReason = null
        activeJobId = job.jobId

        val store = FileSessionStore(sessionsRoot)

        try {
            stitchLogger?.logInfo(
                LOG_TAG_RUNNER,
                "Starting job=${job.jobId} session=${job.sessionId} preset=${job.preset} width=${job.canvasWidth} degrade=${job.degradeLevel} attempt=${job.attempt}"
            )

            val runningQueue = withContext(ioDispatcher) {
                queueStore.markRunning(job.jobId, nowEpochMs())
            }
            callbacks.onJobStateChanged(job.jobId, JobState.RUNNING, StitchErrorCode.OK.code, null, null)
            callbacks.onQueueSnapshot(String(StitchJson.encodeQueue(runningQueue)))

            val initialSession = withContext(ioDispatcher) { store.read(job.sessionId) }
            if (initialSession == null) {
                val notice = StitchMessages.forError(StitchErrorCode.INVALID_REQUEST)
                val failedQueue = withContext(ioDispatcher) {
                    queueStore.markFailed(
                        jobId = job.jobId,
                        errorCode = StitchErrorCode.INVALID_REQUEST.code,
                        errorMessage = notice.formatFull(),
                        nowEpochMs = nowEpochMs()
                    )
                }
                val failedJob = failedQueue.jobs.firstOrNull { it.jobId == job.jobId } ?: job
                stitchLogger?.logError(LOG_TAG_RUNNER, "Job ${job.jobId} failed: session missing")
                callbacks.onJobStateChanged(
                    job.jobId,
                    JobState.FAILED,
                    StitchErrorCode.INVALID_REQUEST.code,
                    notice.formatFull(),
                    null
                )
                callbacks.onQueueSnapshot(String(StitchJson.encodeQueue(failedQueue)))
                callbacks.onJobFailed(failedJob, notice.formatFull())
                return
            }

            withContext(ioDispatcher) {
                store.write(initialSession.copy(status = SessionStatus.STITCHING))
            }

            val sessionDir = store.sessionDir(job.sessionId)
            var currentJob = runningQueue.jobs.firstOrNull { it.jobId == job.jobId } ?: job

            while (true) {
                val pauseReason = activePauseReason
                if (timeoutFlag.get() || pauseReason != null) {
                    handleCleanPause(
                        job = currentJob,
                        reasonLabel = pauseReason?.name ?: "FGS_TIMEOUT",
                        store = store,
                        callbacks = callbacks
                    )
                    return
                }
                if (cancelFlag.get()) {
                    handleCancelled(currentJob, initialSession, store, callbacks)
                    return
                }

                val throttled = thermalThrottledProvider()
                val threads = StitchRequestFactory.computeMaxThreads(
                    cores = Runtime.getRuntime().availableProcessors(),
                    isThermalThrottled = throttled
                )
                val budgetMb = withContext(ioDispatcher) { memoryProbe.budgetMb() }

                val latestSession = withContext(ioDispatcher) { store.read(currentJob.sessionId) } ?: initialSession
                val request = StitchRequestFactory.build(
                    session = latestSession,
                    sessionDir = sessionDir,
                    job = currentJob,
                    memoryBudgetMb = budgetMb,
                    maxThreads = threads,
                    software = softwareLabel
                )

                stitchLogger?.logInfo(
                    LOG_TAG_RUNNER,
                    "Attempt=${currentJob.attempt} degrade=${currentJob.degradeLevel} threads=$threads thermal=$throttled budgetMb=$budgetMb width=${request.canvasWidth}"
                )

                var lastPersistStage = -1
                var lastPersistElapsedMs = 0L
                var lastLoggedStage = -1
                var lastOverallTenths = 0

                val listener = object : ProgressListener {
                    override fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) {
                        val overall = maxOf(lastOverallTenths, tenthsOfPercent.coerceIn(0, COMPLETE_TENTHS))
                        lastOverallTenths = overall

                        if (stageId != lastLoggedStage) {
                            lastLoggedStage = stageId
                            val stageName = StitchStage.fromId(stageId).name
                            val pctText = String.format(Locale.US, "%.1f%%", overall / 10.0)
                            stitchLogger?.logInfo(
                                LOG_TAG_STAGE,
                                "job=${currentJob.jobId} stage=$stageName ($pctText, $current/$total)"
                            )
                        }

                        val nowMonotonicMs = System.nanoTime() / NS_TO_MS
                        if (stageId != lastPersistStage ||
                            (nowMonotonicMs - lastPersistElapsedMs) >= PROGRESS_PERSIST_MIN_INTERVAL_MS
                        ) {
                            lastPersistStage = stageId
                            lastPersistElapsedMs = nowMonotonicMs
                            queueStore.updateProgress(currentJob.jobId, stageId, overall)
                        }
                        callbacks.onJobProgress(currentJob.jobId, stageId, overall, current, total)
                    }

                    override fun onLog(level: Int, message: String) {
                        stitchLogger?.log(level, LOG_TAG_NATIVE, message)
                    }
                }

                val engine = engineFactory()

                val result = try {
                    engine.run(request, listener, CancelSignal { cancelFlag.get() })
                } catch (ce: CancellationException) {
                    if (timeoutFlag.get() || activePauseReason != null) {
                        StitchErrorCode.CANCELLED
                    } else {
                        throw ce
                    }
                } catch (t: Throwable) {
                    stitchLogger?.logError(
                        LOG_TAG_RUNNER,
                        "Engine threw ${t::class.simpleName}: ${t.message ?: "unknown"}"
                    )
                    StitchErrorCode.INTERNAL_ERROR
                }

                val pauseAfterRun = activePauseReason
                if (timeoutFlag.get() || pauseAfterRun != null) {
                    handleCleanPause(
                        job = currentJob,
                        reasonLabel = pauseAfterRun?.name ?: "FGS_TIMEOUT",
                        store = store,
                        callbacks = callbacks
                    )
                    return
                }

                when (result) {
                    StitchErrorCode.OK -> {
                        handleDone(currentJob, latestSession, sessionDir, request.canvasWidth, request.jpegQuality, request.poseHeadingDeg, store, callbacks)
                        return
                    }

                    StitchErrorCode.CANCELLED -> {
                        handleCancelled(currentJob, latestSession, store, callbacks)
                        return
                    }

                    else -> {
                        stitchLogger?.logWarn(
                            LOG_TAG_RUNNER,
                            "Attempt=${currentJob.attempt} degrade=${currentJob.degradeLevel} failed with ${result.name}"
                        )
                        when (val decision = DegradePolicy.nextAfter(result, currentJob.attempt, currentJob.degradeLevel)) {
                            is DegradeDecision.Retry -> {
                                stitchLogger?.logInfo(
                                    LOG_TAG_RUNNER,
                                    "Auto-retrying job=${currentJob.jobId}: nextAttempt=${decision.nextAttempt}, nextDegrade=${decision.nextDegradeLevel}"
                                )
                                val nextQueue = withContext(ioDispatcher) {
                                    queueStore.scheduleAutoRetry(
                                        jobId = currentJob.jobId,
                                        nextAttempt = decision.nextAttempt,
                                        nextDegradeLevel = decision.nextDegradeLevel
                                    )
                                    queueStore.markRunning(currentJob.jobId, nowEpochMs())
                                }
                                currentJob = nextQueue.jobs.firstOrNull { it.jobId == currentJob.jobId }
                                    ?: currentJob.copy(
                                        attempt = decision.nextAttempt,
                                        degradeLevel = decision.nextDegradeLevel
                                    )
                                callbacks.onJobStateChanged(currentJob.jobId, JobState.RUNNING, StitchErrorCode.OK.code, null, null)
                                callbacks.onQueueSnapshot(String(StitchJson.encodeQueue(nextQueue)))
                            }

                            DegradeDecision.Fail -> {
                                handleFailed(currentJob, latestSession, sessionDir, request.canvasWidth, result, store, callbacks)
                                return
                            }
                        }
                    }
                }
            }
        } finally {
            activeCancelFlag = null
            activeTimeoutFlag = null
            activePauseReason = null
            activeJobId = null
        }
    }

    private suspend fun handleCleanPause(
        job: StitchJob,
        reasonLabel: String,
        store: FileSessionStore,
        callbacks: JobCallbacks
    ) {
        val requeued = withContext(ioDispatcher) {
            val latest = store.read(job.sessionId)
            if (latest != null && latest.status == SessionStatus.STITCHING) {
                store.write(latest.copy(status = SessionStatus.QUEUED))
            }
            queueStore.requeueForPause(job.jobId)
        }
        stitchLogger?.logWarn(LOG_TAG_RUNNER, "Job ${job.jobId} paused cleanly ($reasonLabel)")
        callbacks.onJobStateChanged(job.jobId, JobState.QUEUED, StitchErrorCode.OK.code, null, null)
        callbacks.onQueueSnapshot(String(StitchJson.encodeQueue(requeued)))
    }

    private suspend fun handleDone(
        job: StitchJob,
        fallbackSession: app.spherecam.core.session.SessionFile,
        sessionDir: File,
        requestedCanvasWidth: Int,
        jpegQuality: Int,
        poseHeadingDeg: Double?,
        store: FileSessionStore,
        callbacks: JobCallbacks
    ) {
        val finishedMs = nowEpochMs()
        var existingUri: String? = null
        var elapsedSummary = "—"
        var peakRssSummary = "—"

        val doneQueue = withContext(ioDispatcher) {
            val report = StitchReportParser.readFromSessionDir(sessionDir)
            if (report != null) {
                elapsedSummary = report.formattedElapsed()
                peakRssSummary = report.formattedPeakRss()
            }
            val effectiveW = report?.resolvedCanvasWidth?.takeIf { it > 0 } ?: requestedCanvasWidth
            val effectiveH = report?.resolvedCanvasHeight?.takeIf { it > 0 } ?: (requestedCanvasWidth / 2)

            // Prompt 23 cleanup: remove intermediate work/ on DONE while preserving out/* & stitch_report.json.
            val workDir = File(sessionDir, ServiceIpc.WORK_DIR_NAME)
            if (workDir.exists()) {
                runCatching { workDir.deleteRecursively() }
            }

            val latest = store.read(job.sessionId) ?: fallbackSession
            existingUri = if (job.keepBothOnExport) null else latest.output?.mediaUri
            val updatedSession = latest.copy(
                status = SessionStatus.DONE,
                output = OutputSection(
                    mediaUri = existingUri,
                    width = effectiveW,
                    height = effectiveH,
                    preset = job.preset,
                    jpegQuality = jpegQuality,
                    viewerProxy = OUTPUT_PROXY_REL,
                    thumb = OUTPUT_THUMB_REL,
                    stitchedAtEpochMs = finishedMs,
                    heading = HeadingSection(
                        initialViewHeadingDeg = latest.capture?.startHeadingDeg,
                        poseHeadingDeg = poseHeadingDeg
                    )
                )
            )
            store.write(updatedSession)
            queueStore.markDone(job.jobId, finishedMs)
        }

        stitchLogger?.logInfo(
            LOG_TAG_RUNNER,
            "Completed job=${job.jobId} session=${job.sessionId} elapsed=$elapsedSummary peakRss=$peakRssSummary degrade=${job.degradeLevel}"
        )

        val doneJob = doneQueue.jobs.firstOrNull { it.jobId == job.jobId } ?: job
        callbacks.onJobProgress(job.jobId, StitchStage.FINALIZE.id, COMPLETE_TENTHS, 0, 0)
        callbacks.onJobStateChanged(
            job.jobId,
            JobState.DONE,
            StitchErrorCode.OK.code,
            null,
            existingUri
        )
        callbacks.onQueueSnapshot(String(StitchJson.encodeQueue(doneQueue)))
        callbacks.onJobSucceeded(doneJob)
    }

    private suspend fun handleCancelled(
        job: StitchJob,
        fallbackSession: app.spherecam.core.session.SessionFile,
        store: FileSessionStore,
        callbacks: JobCallbacks
    ) {
        val cancelledMs = nowEpochMs()
        val cancelledQueue = withContext(ioDispatcher) {
            val latest = store.read(job.sessionId) ?: fallbackSession
            // Acceptance #4: cancel mid-stitch returns the session back to CAPTURED.
            store.write(latest.copy(status = SessionStatus.CAPTURED))
            queueStore.markCancelled(job.jobId, cancelledMs)
        }
        stitchLogger?.logInfo(LOG_TAG_RUNNER, "Cancelled job=${job.jobId}")
        callbacks.onJobStateChanged(
            job.jobId,
            JobState.CANCELLED,
            StitchErrorCode.CANCELLED.code,
            null,
            null
        )
        callbacks.onQueueSnapshot(String(StitchJson.encodeQueue(cancelledQueue)))
    }

    private suspend fun handleFailed(
        job: StitchJob,
        fallbackSession: app.spherecam.core.session.SessionFile,
        sessionDir: File,
        canvasWidth: Int,
        result: StitchErrorCode,
        store: FileSessionStore,
        callbacks: JobCallbacks
    ) {
        val failedMs = nowEpochMs()
        var noticeMessage = StitchMessages.forError(result, null, canvasWidth).formatFull()

        val failedQueue = withContext(ioDispatcher) {
            val report = StitchReportParser.readFromSessionDir(sessionDir)
            val detail = report?.errorMessage?.takeIf { it.isNotBlank() }
            noticeMessage = StitchMessages.forError(result, detail, canvasWidth).formatFull()

            // Prompt 23 cleanup rule: keep work/ on FAILED for debugging & recovery inspection.
            val latest = store.read(job.sessionId) ?: fallbackSession
            store.write(latest.copy(status = SessionStatus.FAILED))
            queueStore.markFailed(
                jobId = job.jobId,
                errorCode = result.code,
                errorMessage = noticeMessage,
                nowEpochMs = failedMs
            )
        }

        stitchLogger?.logError(
            LOG_TAG_RUNNER,
            "Failed job=${job.jobId} code=${result.name} degrade=${job.degradeLevel}: $noticeMessage"
        )

        val failedJob = failedQueue.jobs.firstOrNull { it.jobId == job.jobId } ?: job
        callbacks.onJobStateChanged(
            job.jobId,
            JobState.FAILED,
            result.code,
            noticeMessage,
            null
        )
        callbacks.onQueueSnapshot(String(StitchJson.encodeQueue(failedQueue)))
        callbacks.onJobFailed(failedJob, noticeMessage)
    }
}
