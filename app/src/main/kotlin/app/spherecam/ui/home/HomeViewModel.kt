package app.spherecam.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionSummary
import app.spherecam.core.stitch.JobState
import app.spherecam.data.SessionLibrary
import app.spherecam.stitch.QueueSnapshot
import app.spherecam.stitch.StitchClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Maximum number of recent spheres rendered on the Home horizontal strip (6 cards).
private const val MAX_RECENT_SPHERES = 6
private const val TENTHS_SCALE = 1000

data class HomeUiState(
    val isLoading: Boolean = true,
    val unfinishedCapture: SessionSummary? = null,
    val recentSpheres: List<SessionSummary> = emptyList(),
    val stitchingCount: Int = 0,
    val aggregateProgressTenths: Int = 0,
    val stitchInterruptedNotice: Boolean = false,
    val errorMessage: String? = null
)

class HomeViewModel(
    private val sessionLibrary: SessionLibrary,
    private val stitchClient: StitchClient?,
    private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    init {
        observeSessions()
    }

    private fun observeSessions() {
        val queueFlow = stitchClient?.snapshot ?: MutableStateFlow(QueueSnapshot())
        viewModelScope.launch {
            combine(
                sessionLibrary.sessions,
                sessionLibrary.unfinishedSessions,
                queueFlow
            ) { all, unfinished, queueSnapshot ->
                val activeJobsBySession = queueSnapshot.jobs
                    .filter { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
                    .associateBy { it.sessionId }

                val enriched = all.map { summary ->
                    val job = activeJobsBySession[summary.sessionId]
                    if (job != null && summary.status != SessionStatus.DONE) {
                        summary.copy(
                            status = if (job.state == JobState.RUNNING) SessionStatus.STITCHING else SessionStatus.QUEUED,
                            progressTenths = job.tenthsOfPercent.coerceIn(0, TENTHS_SCALE)
                        )
                    } else {
                        summary
                    }
                }

                val recent = enriched
                    .sortedByDescending { it.createdAtEpochMs }
                    .take(MAX_RECENT_SPHERES)

                val activeJobs = queueSnapshot.jobs.filter {
                    it.state == JobState.QUEUED || it.state == JobState.RUNNING
                }
                val stitchingCount = if (activeJobs.isNotEmpty()) {
                    activeJobs.size
                } else {
                    enriched.count { it.status == SessionStatus.QUEUED || it.status == SessionStatus.STITCHING }
                }
                val aggTenths = when {
                    activeJobs.isNotEmpty() ->
                        activeJobs.sumOf { it.tenthsOfPercent.coerceIn(0, TENTHS_SCALE) } / activeJobs.size
                    stitchingCount > 0 -> {
                        val activeSessions = enriched.filter {
                            it.status == SessionStatus.QUEUED || it.status == SessionStatus.STITCHING
                        }
                        activeSessions.sumOf { it.progressTenths.coerceIn(0, TENTHS_SCALE) } / activeSessions.size
                    }
                    else -> 0
                }

                HomeUiState(
                    isLoading = false,
                    unfinishedCapture = unfinished.firstOrNull(),
                    recentSpheres = recent,
                    stitchingCount = stitchingCount,
                    aggregateProgressTenths = aggTenths,
                    stitchInterruptedNotice = queueSnapshot.interruptedNotice,
                    errorMessage = null
                )
            }
                .flowOn(ioDispatcher)
                .catch { throwable ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = throwable.message ?: "Error"
                        )
                    }
                }
                .collect { state ->
                    _uiState.value = state
                }
        }
    }

    fun dismissInterruptedNotice() {
        stitchClient?.dismissInterruptedNotice()
    }

    fun refresh() {
        viewModelScope.launch {
            withContext(ioDispatcher) {
                sessionLibrary.refresh()
            }
        }
    }

    fun discardUnfinished(sessionId: String) {
        viewModelScope.launch {
            withContext(ioDispatcher) {
                sessionLibrary.delete(setOf(sessionId))
            }
        }
    }

    class Factory(
        private val sessionLibrary: SessionLibrary,
        private val stitchClient: StitchClient?,
        private val ioDispatcher: CoroutineDispatcher
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return HomeViewModel(sessionLibrary, stitchClient, ioDispatcher) as T
        }
    }
}
