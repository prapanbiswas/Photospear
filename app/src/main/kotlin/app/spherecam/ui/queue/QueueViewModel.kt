package app.spherecam.ui.queue

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.R
import app.spherecam.core.session.SessionStore
import app.spherecam.core.session.SessionSummary
import app.spherecam.core.stitch.EtaEstimate
import app.spherecam.core.stitch.EtaEstimator
import app.spherecam.core.stitch.GatePauseReason
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.MAX_DEGRADE_LEVEL
import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchErrorNotice
import app.spherecam.core.stitch.StitchJob
import app.spherecam.core.stitch.StitchMessages
import app.spherecam.core.stitch.StitchReport
import app.spherecam.core.stitch.StitchReportParser
import app.spherecam.core.stitch.StitchStage
import app.spherecam.core.stitch.StitchWarningNotice
import app.spherecam.data.SessionLibrary
import app.spherecam.stitch.StitchClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val ETA_TICK_MS = 1_000L

data class QueueJobItem(
    val job: StitchJob,
    val thumbPath: String?,
    val createdAtEpochMs: Long?,
    val stageLabel: String,
    val currentItem: Int,
    val totalItems: Int,
    val eta: EtaEstimate?,
    val gpanoWarning: Boolean,
    val canLowerQualityRetry: Boolean,
    @StringRes val errorStringRes: Int?,
    val errorNotice: StitchErrorNotice? = null,
    val report: StitchReport? = null,
    val reportWarnings: List<StitchWarningNotice> = emptyList()
)

data class QueueUiState(
    val isLoading: Boolean = true,
    val runningJob: QueueJobItem? = null,
    val queuedJobs: List<QueueJobItem> = emptyList(),
    val finishedJobs: List<QueueJobItem> = emptyList(),
    val gateReason: GatePauseReason = GatePauseReason.NONE,
    val errorMessage: String? = null
) {
    val isEmpty: Boolean
        get() = !isLoading &&
            errorMessage == null &&
            runningJob == null &&
            queuedJobs.isEmpty() &&
            finishedJobs.isEmpty()
}

class QueueViewModel(
    private val stitchClient: StitchClient,
    private val sessionLibrary: SessionLibrary,
    private val ioDispatcher: CoroutineDispatcher,
    private val sessionStore: SessionStore? = null,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() }
) : ViewModel() {

    private data class ReportCacheKey(
        val jobId: String,
        val state: JobState,
        val finishedAtEpochMs: Long?
    )

    private val _uiState = MutableStateFlow(QueueUiState())
    val uiState: StateFlow<QueueUiState> = _uiState.asStateFlow()

    private val reportCache = HashMap<ReportCacheKey, StitchReport?>()

    private val tickerFlow = flow {
        while (true) {
            emit(nowEpochMs())
            delay(ETA_TICK_MS)
        }
    }

    init {
        stitchClient.refreshSnapshotFromDisk()
        observeQueue()
    }

    fun refresh() {
        reportCache.clear()
        stitchClient.refreshSnapshotFromDisk()
        viewModelScope.launch {
            sessionLibrary.refresh()
        }
    }

    fun cancelJob(jobId: String) {
        stitchClient.cancel(jobId)
    }

    fun removeJob(jobId: String) {
        stitchClient.remove(jobId)
    }

    fun retryJob(jobId: String, lowerQuality: Boolean) {
        stitchClient.retry(jobId = jobId, lowerQuality = lowerQuality)
    }

    fun startNowAnyway() {
        stitchClient.resumeQueue(forceChargingOverride = true)
    }

    private fun observeQueue() {
        viewModelScope.launch {
            combine(
                stitchClient.snapshot,
                sessionLibrary.sessions,
                tickerFlow
            ) { snapshot, sessions, nowMs ->
                val bySessionId: Map<String, SessionSummary> = sessions.associateBy { it.sessionId }
                val items = snapshot.jobs.map { job ->
                    val summary = bySessionId[job.sessionId]
                    val live = snapshot.liveProgress[job.jobId]
                    val stage = StitchStage.fromId(job.lastStageId ?: StitchStage.PREFLIGHT.id)
                    val eta = if (job.state == JobState.RUNNING) {
                        EtaEstimator.estimate(
                            startedAtEpochMs = job.startedAtEpochMs,
                            nowEpochMs = nowMs,
                            tenthsOfPercent = job.tenthsOfPercent
                        )
                    } else {
                        null
                    }
                    val report = readCachedReport(job)
                    val errorCode = StitchErrorCode.fromCode(job.errorCode ?: StitchErrorCode.INTERNAL_ERROR.code)
                    val errorRes = if (job.state == JobState.FAILED) {
                        errorResForCode(errorCode)
                    } else {
                        null
                    }
                    val errorNotice = if (job.state == JobState.FAILED) {
                        val detail = report?.errorMessage?.takeIf { it.isNotBlank() } ?: job.errorMessage
                        StitchMessages.forError(
                            code = errorCode,
                            detail = detail,
                            canvasWidth = job.canvasWidth
                        )
                    } else {
                        null
                    }
                    val reportWarnings = if (job.state == JobState.DONE && report != null) {
                        StitchMessages.forReportWarnings(
                            warnings = report.warnings,
                            uncoveredFraction = report.uncoveredFraction
                        )
                    } else {
                        emptyList()
                    }
                    QueueJobItem(
                        job = job,
                        thumbPath = summary?.thumbPath,
                        createdAtEpochMs = summary?.createdAtEpochMs ?: job.enqueuedAtEpochMs,
                        stageLabel = stage.label,
                        currentItem = live?.current ?: 0,
                        totalItems = live?.total ?: 0,
                        eta = eta,
                        gpanoWarning = job.jobId in snapshot.gpanoWarningJobIds,
                        canLowerQualityRetry = job.state == JobState.FAILED && job.degradeLevel < MAX_DEGRADE_LEVEL,
                        errorStringRes = errorRes,
                        errorNotice = errorNotice,
                        report = report,
                        reportWarnings = reportWarnings
                    )
                }

                val running = items.firstOrNull { it.job.state == JobState.RUNNING }
                val queued = items
                    .filter { it.job.state == JobState.QUEUED }
                    .sortedBy { it.job.enqueuedAtEpochMs }
                val finished = items
                    .filter { it.job.state.isTerminal }
                    .sortedByDescending { it.job.finishedAtEpochMs ?: it.job.enqueuedAtEpochMs }

                QueueUiState(
                    isLoading = false,
                    runningJob = running,
                    queuedJobs = queued,
                    finishedJobs = finished,
                    gateReason = if (queued.isNotEmpty() || running != null) snapshot.gateReason else GatePauseReason.NONE,
                    errorMessage = null
                )
            }
                .flowOn(ioDispatcher)
                .catch { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = err.message ?: "Error"
                        )
                    }
                }
                .collect { state ->
                    _uiState.value = state
                }
        }
    }

    private fun readCachedReport(job: StitchJob): StitchReport? {
        if (job.state != JobState.DONE && job.state != JobState.FAILED) return null
        val store = sessionStore ?: return null
        val key = ReportCacheKey(job.jobId, job.state, job.finishedAtEpochMs)
        if (reportCache.containsKey(key)) {
            return reportCache[key]
        }
        val parsed = runCatching {
            StitchReportParser.readFromSessionDir(store.sessionDir(job.sessionId))
        }.getOrNull()
        reportCache[key] = parsed
        return parsed
    }

    @StringRes
    private fun errorResForCode(code: StitchErrorCode): Int = when (code) {
        StitchErrorCode.NO_SPACE -> R.string.queue_error_no_space
        StitchErrorCode.BUDGET_INFEASIBLE -> R.string.queue_error_budget
        StitchErrorCode.ALIGNMENT_FAILED -> R.string.queue_error_alignment
        StitchErrorCode.OUT_OF_MEMORY -> R.string.queue_error_oom
        StitchErrorCode.IO_ERROR -> R.string.queue_error_io
        StitchErrorCode.INVALID_REQUEST -> R.string.queue_error_invalid
        StitchErrorCode.CANCELLED -> R.string.queue_error_cancelled
        StitchErrorCode.OK,
        StitchErrorCode.INTERNAL_ERROR -> R.string.queue_error_internal
    }

    class Factory(
        private val stitchClient: StitchClient,
        private val sessionLibrary: SessionLibrary,
        private val ioDispatcher: CoroutineDispatcher,
        private val sessionStore: SessionStore? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return QueueViewModel(stitchClient, sessionLibrary, ioDispatcher, sessionStore) as T
        }
    }
}
