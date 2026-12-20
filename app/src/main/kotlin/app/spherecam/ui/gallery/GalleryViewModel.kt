package app.spherecam.ui.gallery

import android.content.IntentSender
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.spherecam.FeatureFlags
import app.spherecam.R
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionSummary
import app.spherecam.core.settings.JPEG_QUALITY_USE_PRESET_DEFAULT
import app.spherecam.core.stitch.DeletePlan
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.core.stitch.SessionDeleteTarget
import app.spherecam.data.MediaStoreDeleteResult
import app.spherecam.data.MediaStoreExporter
import app.spherecam.data.SessionLibrary
import app.spherecam.data.SettingsRepository
import app.spherecam.stitch.EnqueueResult
import app.spherecam.stitch.QueueSnapshot
import app.spherecam.stitch.StitchClient
import app.spherecam.stitch.StitchEnqueuer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TENTHS_MAX = 1000

enum class GalleryFilter {
    ALL,
    DONE,
    RAW,
    WORKING,
    FAILED
}

data class GalleryUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val filter: GalleryFilter = GalleryFilter.ALL,
    val sessions: List<SessionSummary> = emptyList(),
    val selectedIds: Set<String> = emptySet(),
    val deletePlanPreview: DeletePlan? = null,
    val defaultPreset: QualityPreset = QualityPreset.HIGH,
    val defaultJpegQualitySetting: Int = JPEG_QUALITY_USE_PRESET_DEFAULT,
    val errorMessage: String? = null
) {
    val isSelectionMode: Boolean get() = selectedIds.isNotEmpty()
    val showDeleteConfirm: Boolean get() = deletePlanPreview != null
}

sealed interface GalleryEvent {
    data class ShowMessage(@StringRes val messageRes: Int, val arg: String? = null) : GalleryEvent
    data class LaunchMediaDelete(
        val intentSender: IntentSender,
        val remainingUris: List<String>
    ) : GalleryEvent
}

class GalleryViewModel(
    private val sessionLibrary: SessionLibrary,
    private val stitchClient: StitchClient?,
    private val stitchEnqueuer: StitchEnqueuer?,
    private val mediaStoreExporter: MediaStoreExporter?,
    private val settingsRepository: SettingsRepository?,
    private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val selectedFilter = MutableStateFlow(GalleryFilter.ALL)
    private val selectedIds = MutableStateFlow<Set<String>>(emptySet())
    private val refreshing = MutableStateFlow(false)
    private val deletePlanPreview = MutableStateFlow<DeletePlan?>(null)
    private val latestAllSessions = MutableStateFlow<List<SessionSummary>>(emptyList())

    private val _uiState = MutableStateFlow(GalleryUiState())
    val uiState: StateFlow<GalleryUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<GalleryEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<GalleryEvent> = _events.asSharedFlow()

    init {
        observeGallery()
        observeSettings()
    }

    private fun observeSettings() {
        val repo = settingsRepository ?: return
        viewModelScope.launch {
            repo.settings.collect { settings ->
                _uiState.update {
                    it.copy(
                        defaultPreset = settings.defaultPreset,
                        defaultJpegQualitySetting = settings.jpegQuality
                    )
                }
            }
        }
    }

    private fun observeGallery() {
        val queueFlow = stitchClient?.snapshot ?: MutableStateFlow(QueueSnapshot())
        viewModelScope.launch {
            combine(
                combine(sessionLibrary.sessions, queueFlow) { allSessions, queueSnapshot ->
                    val activeJobsBySession = queueSnapshot.jobs
                        .filter { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
                        .associateBy { it.sessionId }

                    allSessions.map { summary ->
                        val job = activeJobsBySession[summary.sessionId]
                        if (job != null && summary.status != SessionStatus.DONE) {
                            summary.copy(
                                status = if (job.state == JobState.RUNNING) {
                                    SessionStatus.STITCHING
                                } else {
                                    SessionStatus.QUEUED
                                },
                                progressTenths = job.tenthsOfPercent.coerceIn(0, TENTHS_MAX)
                            )
                        } else {
                            summary
                        }
                    }
                },
                selectedFilter,
                selectedIds,
                refreshing,
                deletePlanPreview
            ) { allSessions, filter, selection, isRefr, pendingDelete ->
                latestAllSessions.value = allSessions
                val sorted = allSessions.sortedByDescending { it.createdAtEpochMs }
                val filtered = sorted.filter { session ->
                    when (filter) {
                        GalleryFilter.ALL -> true
                        GalleryFilter.DONE -> session.status == SessionStatus.DONE
                        GalleryFilter.RAW -> session.status == SessionStatus.CAPTURED
                        GalleryFilter.WORKING -> session.status == SessionStatus.QUEUED ||
                            session.status == SessionStatus.STITCHING ||
                            session.status == SessionStatus.CAPTURING
                        GalleryFilter.FAILED -> session.status == SessionStatus.FAILED ||
                            session.status == SessionStatus.CANCELLED
                    }
                }
                val validIds = filtered.mapTo(HashSet()) { it.sessionId }
                GalleryUiState(
                    isLoading = false,
                    isRefreshing = isRefr,
                    filter = filter,
                    sessions = filtered,
                    selectedIds = selection.intersect(validIds),
                    deletePlanPreview = pendingDelete,
                    defaultPreset = _uiState.value.defaultPreset,
                    defaultJpegQualitySetting = _uiState.value.defaultJpegQualitySetting,
                    errorMessage = null
                )
            }
                .flowOn(ioDispatcher)
                .catch { throwable ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isRefreshing = false,
                            errorMessage = throwable.message ?: "Error"
                        )
                    }
                }
                .collect { state ->
                    _uiState.value = state
                }
        }
    }

    fun setFilter(filter: GalleryFilter) {
        selectedFilter.value = filter
    }

    fun refresh() {
        viewModelScope.launch {
            refreshing.value = true
            try {
                withContext(ioDispatcher) {
                    sessionLibrary.refresh()
                }
            } finally {
                refreshing.value = false
            }
        }
    }

    fun stitchSession(
        sessionId: String,
        preset: QualityPreset,
        jpegQuality: Int,
        keepBothOnExport: Boolean
    ) {
        if (!FeatureFlags.STITCHING) return
        val enqueuer = stitchEnqueuer ?: return
        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                enqueuer.enqueue(
                    sessionId = sessionId,
                    preset = preset,
                    jpegQuality = jpegQuality,
                    keepBothOnExport = keepBothOnExport
                )
            }
            when (result) {
                is EnqueueResult.Enqueued ->
                    _events.tryEmit(GalleryEvent.ShowMessage(R.string.gallery_stitch_queued_snackbar))
                is EnqueueResult.Rejected ->
                    _events.tryEmit(
                        GalleryEvent.ShowMessage(
                            R.string.gallery_stitch_rejected_snackbar,
                            result.reason
                        )
                    )
            }
        }
    }

    fun toggleSelection(sessionId: String) {
        selectedIds.update { current ->
            if (sessionId in current) current - sessionId else current + sessionId
        }
    }

    fun selectAll() {
        val visibleIds = _uiState.value.sessions.mapTo(HashSet()) { it.sessionId }
        selectedIds.value = visibleIds
    }

    fun clearSelection() {
        selectedIds.value = emptySet()
        deletePlanPreview.value = null
    }

    fun requestDeleteConfirmation() {
        val selection = selectedIds.value
        if (selection.isEmpty()) return
        val targets = latestAllSessions.value
            .filter { it.sessionId in selection }
            .map { SessionDeleteTarget(it.sessionId, it.status, it.mediaUri) }
        val jobs = stitchClient?.snapshot?.value?.jobs.orEmpty()
        deletePlanPreview.value = DeletePlan.build(targets, jobs)
    }

    fun dismissDeleteConfirmation() {
        deletePlanPreview.value = null
    }

    fun confirmDeleteSelected(alsoDeleteExportedPhotos: Boolean) {
        val plan = deletePlanPreview.value ?: return
        deletePlanPreview.value = null
        selectedIds.value = emptySet()

        viewModelScope.launch {
            // 1. Cancel running / remove queued jobs first per DeletePlan rules.
            plan.jobsToCancel.forEach { jobId ->
                stitchClient?.cancel(jobId)
            }
            plan.jobsToRemove.forEach { jobId ->
                stitchClient?.remove(jobId)
            }

            // 2. Delete private session directories.
            withContext(ioDispatcher) {
                sessionLibrary.delete(plan.sessionIdsToDelete)
            }

            // 3. Optionally request deletion of exported public photos via MediaStore.
            if (alsoDeleteExportedPhotos && plan.exportedMediaUris.isNotEmpty() && mediaStoreExporter != null) {
                processMediaStoreDelete(plan.exportedMediaUris)
            }
        }
    }

    fun continueMediaStoreDelete(remainingUris: List<String>, userGranted: Boolean) {
        if (!userGranted) {
            _events.tryEmit(GalleryEvent.ShowMessage(R.string.gallery_delete_media_partial))
            return
        }
        if (remainingUris.isEmpty()) return
        viewModelScope.launch {
            processMediaStoreDelete(remainingUris)
        }
    }

    private suspend fun processMediaStoreDelete(uris: List<String>) {
        val exporter = mediaStoreExporter ?: return
        when (val result = exporter.requestDeleteUris(uris)) {
            MediaStoreDeleteResult.Done -> Unit
            is MediaStoreDeleteResult.NeedsIntentSender -> {
                _events.emit(
                    GalleryEvent.LaunchMediaDelete(
                        intentSender = result.intentSender,
                        remainingUris = result.remainingUris
                    )
                )
            }
            is MediaStoreDeleteResult.Error -> {
                _events.emit(GalleryEvent.ShowMessage(R.string.gallery_delete_media_partial))
            }
        }
    }

    class Factory(
        private val sessionLibrary: SessionLibrary,
        private val stitchClient: StitchClient?,
        private val stitchEnqueuer: StitchEnqueuer?,
        private val mediaStoreExporter: MediaStoreExporter?,
        private val settingsRepository: SettingsRepository?,
        private val ioDispatcher: CoroutineDispatcher
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return GalleryViewModel(
                sessionLibrary = sessionLibrary,
                stitchClient = stitchClient,
                stitchEnqueuer = stitchEnqueuer,
                mediaStoreExporter = mediaStoreExporter,
                settingsRepository = settingsRepository,
                ioDispatcher = ioDispatcher
            ) as T
        }
    }
}
