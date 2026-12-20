package app.spherecam.stitch

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import androidx.core.content.ContextCompat
import app.spherecam.core.session.AtomicFile
import app.spherecam.core.stitch.GatePauseReason
import app.spherecam.core.stitch.JobQueueStore
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.StitchJob
import app.spherecam.core.stitch.StitchJson
import app.spherecam.data.ExportOutcome
import app.spherecam.data.MediaStoreExporter
import app.spherecam.data.SessionLibrary
import app.spherecam.data.SettingsRepository
import app.spherecam.stitcher.GateStateRecord
import app.spherecam.stitcher.ServiceIpc
import app.spherecam.stitcher.StitchService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets

data class JobLiveProgress(
    val current: Int = 0,
    val total: Int = 0
)

data class QueueSnapshot(
    val jobs: List<StitchJob> = emptyList(),
    val interruptedNotice: Boolean = false,
    val liveProgress: Map<String, JobLiveProgress> = emptyMap(),
    val gpanoWarningJobIds: Set<String> = emptySet(),
    val gateReason: GatePauseReason = GatePauseReason.NONE
)

/**
 * Main-process IPC client managing Messenger binding, [IBinder.DeathRecipient] recovery,
 * live [QueueSnapshot] updates (including gate wait reasons), and automatic [MediaStoreExporter]
 * runs after a job reaches [JobState.DONE].
 */
class StitchClient(
    private val appContext: Context,
    private val queueFile: File,
    private val sessionLibrary: SessionLibrary,
    private val mediaStoreExporter: MediaStoreExporter,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val settingsRepository: SettingsRepository? = null
) {

    private val _snapshot = MutableStateFlow(QueueSnapshot())
    val snapshot: StateFlow<QueueSnapshot> = _snapshot.asStateFlow()

    private val readOnlyQueueStore = JobQueueStore(queueFile)
    private val gateStateFile = File(queueFile.parentFile, ServiceIpc.GATE_STATE_FILE_NAME)
    private val gateJson = Json { ignoreUnknownKeys = true }
    private val incomingMessenger = Messenger(ClientIncomingHandler(Looper.getMainLooper()))

    @Volatile
    private var serviceMessenger: Messenger? = null

    @Volatile
    private var boundBinder: IBinder? = null

    @Volatile
    private var isBoundRequested: Boolean = false

    @Volatile
    private var isAppVisible: Boolean = false

    @Volatile
    private var stitchOnlyCharging: Boolean = false

    @Volatile
    private var settingsObserverStarted: Boolean = false

    private val deathRecipient = IBinder.DeathRecipient {
        scope.launch {
            handleProcessDeath()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            boundBinder = service
            serviceMessenger = Messenger(service)
            runCatching { service.linkToDeath(deathRecipient, 0) }
            sendControlMessage(ServiceIpc.MSG_REGISTER_CLIENT)
            scope.launch(ioDispatcher) {
                sessionLibrary.refresh()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            unlinkDeathRecipient()
            serviceMessenger = null
            boundBinder = null
            isBoundRequested = false
            scope.launch {
                handleProcessDeath()
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            onServiceDisconnected(name)
        }
    }

    private fun startSettingsObserverIfNeeded() {
        val repo = settingsRepository ?: return
        if (settingsObserverStarted) return
        settingsObserverStarted = true
        scope.launch {
            repo.settings
                .map { it.stitchOnlyCharging }
                .distinctUntilChanged()
                .collect { chargingOnly ->
                    val changed = stitchOnlyCharging != chargingOnly
                    stitchOnlyCharging = chargingOnly
                    if (changed && hasPendingJobs(_snapshot.value.jobs)) {
                        sendPrefsUpdateIntent()
                    }
                }
        }
    }

    fun ensureBound() {
        startSettingsObserverIfNeeded()
        if (isBoundRequested && serviceMessenger != null) return
        isBoundRequested = true
        val intent = Intent(appContext, StitchService::class.java)
        runCatching {
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    fun setAppVisible(visible: Boolean) {
        isAppVisible = visible
        if (visible) {
            ensureBound()
            resumeQueueIfNeeded()
        }
    }

    fun refreshSnapshotFromDisk() {
        startSettingsObserverIfNeeded()
        scope.launch {
            val (jobs, diskGate) = withContext(ioDispatcher) {
                readOnlyQueueStore.read().jobs to readGateReasonFromDisk()
            }
            _snapshot.update { it.copy(jobs = jobs, gateReason = diskGate) }
            exportPendingDoneJobs(jobs)
        }
    }

    fun resumeQueueIfNeeded() {
        startSettingsObserverIfNeeded()
        scope.launch {
            val (jobs, diskGate) = withContext(ioDispatcher) {
                readOnlyQueueStore.read().jobs to readGateReasonFromDisk()
            }
            _snapshot.update { it.copy(jobs = jobs, gateReason = diskGate) }
            exportPendingDoneJobs(jobs)
            if (hasPendingJobs(jobs)) {
                resumeQueue(forceChargingOverride = false)
            }
        }
    }

    fun enqueue(
        job: StitchJob,
        keepBothOnExport: Boolean = job.keepBothOnExport
    ) {
        ensureBound()
        val intent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_ENQUEUE
            putExtra(ServiceIpc.EXTRA_JOB_ID, job.jobId)
            putExtra(ServiceIpc.EXTRA_SESSION_ID, job.sessionId)
            putExtra(ServiceIpc.EXTRA_PRESET, job.preset)
            putExtra(ServiceIpc.EXTRA_CANVAS_WIDTH, job.canvasWidth)
            putExtra(ServiceIpc.EXTRA_JPEG_QUALITY, job.jpegQuality)
            putExtra(ServiceIpc.EXTRA_KEEP_BOTH, keepBothOnExport)
            putExtra(ServiceIpc.EXTRA_STITCH_ONLY_CHARGING, stitchOnlyCharging)
        }
        startCommandIntent(intent)
    }

    fun cancel(jobId: String? = null) {
        val intent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_CANCEL
            if (jobId != null) {
                putExtra(ServiceIpc.EXTRA_JOB_ID, jobId)
            }
        }
        startCommandIntent(intent)
    }

    fun retry(jobId: String, lowerQuality: Boolean = false) {
        ensureBound()
        val intent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_RETRY
            putExtra(ServiceIpc.EXTRA_JOB_ID, jobId)
            putExtra(ServiceIpc.EXTRA_BUMP_DEGRADE, lowerQuality)
            putExtra(ServiceIpc.EXTRA_STITCH_ONLY_CHARGING, stitchOnlyCharging)
        }
        startCommandIntent(intent)
    }

    fun remove(jobId: String) {
        val intent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_REMOVE
            putExtra(ServiceIpc.EXTRA_JOB_ID, jobId)
        }
        startCommandIntent(intent)
    }

    fun resumeQueue(forceChargingOverride: Boolean = false) {
        ensureBound()
        val intent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_RESUME_QUEUE
            putExtra(ServiceIpc.EXTRA_FORCE_CHARGING_OVERRIDE, forceChargingOverride)
            putExtra(ServiceIpc.EXTRA_STITCH_ONLY_CHARGING, stitchOnlyCharging)
        }
        startCommandIntent(intent)
    }

    fun updateStitchOnlyCharging(enabled: Boolean) {
        stitchOnlyCharging = enabled
        sendPrefsUpdateIntent()
    }

    fun dismissInterruptedNotice() {
        _snapshot.update { it.copy(interruptedNotice = false) }
    }

    private fun sendPrefsUpdateIntent() {
        val intent = Intent(appContext, StitchService::class.java).apply {
            action = ServiceIpc.ACTION_SET_PREFS
            putExtra(ServiceIpc.EXTRA_STITCH_ONLY_CHARGING, stitchOnlyCharging)
        }
        if (isAppVisible) {
            runCatching { appContext.startService(intent) }
        }
    }

    private fun startCommandIntent(intent: Intent) {
        if (isAppVisible) {
            val startedDirect = runCatching {
                appContext.startService(intent)
            }.isSuccess
            if (startedDirect) return
        }
        intent.putExtra(ServiceIpc.EXTRA_STARTED_AS_FGS, true)
        runCatching {
            ContextCompat.startForegroundService(appContext, intent)
        }
    }

    private fun hasPendingJobs(jobs: List<StitchJob>): Boolean =
        jobs.any { it.state == JobState.QUEUED || it.state == JobState.RUNNING }

    private fun readGateReasonFromDisk(): GatePauseReason {
        val record = AtomicFile.readParsedWithRecovery(gateStateFile) { bytes ->
            gateJson.decodeFromString(GateStateRecord.serializer(), String(bytes, StandardCharsets.UTF_8))
        } ?: return GatePauseReason.NONE
        return record.reason
    }

    private suspend fun handleProcessDeath() {
        val (diskJobs, diskGate) = withContext(ioDispatcher) {
            readOnlyQueueStore.read().jobs to readGateReasonFromDisk()
        }
        val hadActiveJob = hasPendingJobs(diskJobs)
        _snapshot.update { current ->
            current.copy(
                jobs = diskJobs,
                gateReason = diskGate,
                interruptedNotice = hadActiveJob
            )
        }
        sessionLibrary.refresh()
        exportPendingDoneJobs(diskJobs)
        if (isAppVisible) {
            ensureBound()
            if (hadActiveJob) {
                resumeQueue(forceChargingOverride = false)
            }
        }
    }

    private fun exportPendingDoneJobs(jobs: List<StitchJob>) {
        val doneJobs = jobs.filter { it.state == JobState.DONE }
        if (doneJobs.isEmpty()) return
        scope.launch(ioDispatcher) {
            for (job in doneJobs) {
                val outcome = mediaStoreExporter.exportIfNeeded(
                    sessionId = job.sessionId,
                    forceReplaceExisting = false
                )
                handleExportOutcome(job.jobId, outcome)
            }
        }
    }

    private fun triggerExportForCompletedJob(
        jobId: String,
        forceReplaceExisting: Boolean
    ) {
        val sessionId = _snapshot.value.jobs.firstOrNull { it.jobId == jobId }?.sessionId ?: return
        scope.launch(ioDispatcher) {
            val outcome = mediaStoreExporter.exportIfNeeded(
                sessionId = sessionId,
                forceReplaceExisting = forceReplaceExisting
            )
            handleExportOutcome(jobId, outcome)
            sessionLibrary.refresh()
        }
    }

    private fun handleExportOutcome(jobId: String, outcome: ExportOutcome) {
        if (outcome is ExportOutcome.Exported && !outcome.gpanoValid) {
            _snapshot.update { current ->
                current.copy(gpanoWarningJobIds = current.gpanoWarningJobIds + jobId)
            }
        }
    }

    private fun sendControlMessage(what: Int) {
        val target = serviceMessenger ?: return
        val msg = Message.obtain(null, what).apply {
            replyTo = incomingMessenger
        }
        try {
            target.send(msg)
        } catch (_: RemoteException) {
            serviceMessenger = null
        }
    }

    private fun unlinkDeathRecipient() {
        val binder = boundBinder ?: return
        runCatching { binder.unlinkToDeath(deathRecipient, 0) }
    }

    private inner class ClientIncomingHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            val bundle = msg.data
            when (msg.what) {
                ServiceIpc.MSG_QUEUE_SNAPSHOT -> {
                    val json = bundle.getString(ServiceIpc.KEY_JSON) ?: return
                    val decoded = runCatching {
                        StitchJson.decodeQueue(json.toByteArray()).jobs
                    }.getOrNull() ?: return
                    val hasRunning = decoded.any { it.state == JobState.RUNNING }
                    val activeIds = decoded.asSequence()
                        .filter { it.state == JobState.RUNNING }
                        .map { it.jobId }
                        .toHashSet()

                    _snapshot.update { current ->
                        current.copy(
                            jobs = decoded,
                            interruptedNotice = if (hasRunning || decoded.none { it.state == JobState.QUEUED }) {
                                false
                            } else {
                                current.interruptedNotice
                            },
                            gateReason = if (hasPendingJobs(decoded)) current.gateReason else GatePauseReason.NONE,
                            liveProgress = current.liveProgress.filterKeys { it in activeIds }
                        )
                    }
                    exportPendingDoneJobs(decoded)
                    scope.launch(ioDispatcher) {
                        sessionLibrary.refresh()
                    }
                }

                ServiceIpc.MSG_PROGRESS -> {
                    val jobId = bundle.getString(ServiceIpc.KEY_JOB_ID) ?: return
                    val stageId = bundle.getInt(ServiceIpc.KEY_STAGE_ID, 0)
                    val tenths = bundle.getInt(ServiceIpc.KEY_TENTHS_OF_PERCENT, 0)
                    val currentCount = bundle.getInt(ServiceIpc.KEY_CURRENT, 0)
                    val totalCount = bundle.getInt(ServiceIpc.KEY_TOTAL, 0)
                    _snapshot.update { current ->
                        val updatedJobs = current.jobs.map { job ->
                            if (job.jobId == jobId) {
                                job.copy(
                                    state = JobState.RUNNING,
                                    lastStageId = stageId,
                                    tenthsOfPercent = tenths
                                )
                            } else {
                                job
                            }
                        }
                        val updatedLive = if (totalCount > 0) {
                            current.liveProgress + (jobId to JobLiveProgress(currentCount, totalCount))
                        } else {
                            current.liveProgress - jobId
                        }
                        current.copy(
                            jobs = updatedJobs,
                            interruptedNotice = false,
                            gateReason = GatePauseReason.NONE,
                            liveProgress = updatedLive
                        )
                    }
                }

                ServiceIpc.MSG_JOB_STATE -> {
                    val jobId = bundle.getString(ServiceIpc.KEY_JOB_ID) ?: return
                    val stateName = bundle.getString(ServiceIpc.KEY_STATE) ?: return
                    val jobState = runCatching { JobState.valueOf(stateName) }.getOrNull() ?: return
                    val errorCode = bundle.getInt(ServiceIpc.KEY_ERROR_CODE, 0)
                    val errorMsg = bundle.getString(ServiceIpc.KEY_ERROR_MESSAGE)
                    val existingMediaUri = bundle.getString(ServiceIpc.KEY_MEDIA_URI)

                    _snapshot.update { current ->
                        val updatedJobs = current.jobs.map { job ->
                            if (job.jobId == jobId) {
                                job.copy(
                                    state = jobState,
                                    errorCode = errorCode,
                                    errorMessage = errorMsg,
                                    tenthsOfPercent = if (jobState == JobState.DONE) 1000 else job.tenthsOfPercent
                                )
                            } else {
                                job
                            }
                        }
                        current.copy(
                            jobs = updatedJobs,
                            interruptedNotice = if (jobState == JobState.RUNNING) false else current.interruptedNotice,
                            gateReason = if (jobState == JobState.RUNNING) GatePauseReason.NONE else current.gateReason,
                            liveProgress = if (jobState.isTerminal) {
                                current.liveProgress - jobId
                            } else {
                                current.liveProgress
                            }
                        )
                    }
                    if (jobState == JobState.DONE) {
                        triggerExportForCompletedJob(
                            jobId = jobId,
                            forceReplaceExisting = !existingMediaUri.isNullOrBlank()
                        )
                    } else if (jobState == JobState.RUNNING || jobState.isTerminal) {
                        scope.launch(ioDispatcher) {
                            sessionLibrary.refresh()
                        }
                    }
                }

                ServiceIpc.MSG_GATE_STATE -> {
                    val raw = bundle.getString(ServiceIpc.KEY_GATE_REASON) ?: return
                    val reason = runCatching { GatePauseReason.valueOf(raw) }
                        .getOrDefault(GatePauseReason.NONE)
                    _snapshot.update { it.copy(gateReason = reason) }
                }

                else -> super.handleMessage(msg)
            }
        }
    }
}
