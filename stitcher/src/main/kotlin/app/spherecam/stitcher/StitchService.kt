package app.spherecam.stitcher

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.RemoteException
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.settings.AppSettings
import app.spherecam.core.stitch.GateDecision
import app.spherecam.core.stitch.GatePauseReason
import app.spherecam.core.stitch.JobQueueStore
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchGate
import app.spherecam.core.stitch.StitchJob
import app.spherecam.core.stitch.StitchJson
import app.spherecam.core.stitch.ThermalTransition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

// Default JPEG quality when an intent lacks EXTRA_JPEG_QUALITY.
private const val FALLBACK_JPEG_QUALITY = 92
private const val TIMEOUT_STOP_FLAG = true
private const val COOLDOWN_POLL_INTERVAL_MS = 2_000L

/**
 * Isolated `:stitcher` process foreground service owning `queue/queue.json`, thermal/battery/charging
 * gates, and single-writer `session.json` transitions per CONTRACT `service_ipc`.
 */
class StitchService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var queueStore: JobQueueStore
    private lateinit var sessionsRoot: File
    private lateinit var sessionStore: FileSessionStore
    private lateinit var notifications: NotificationHelper
    private lateinit var jobRunner: JobRunner
    private lateinit var powerManager: PowerManager
    private lateinit var batteryManager: BatteryManager
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var incomingMessenger: Messenger
    private lateinit var stitchLogger: RollingStitchLogger
    private lateinit var prefsStore: StitchPrefsStore
    private lateinit var thermalMonitor: ThermalMonitor

    private val clients = CopyOnWriteArrayList<Messenger>()

    @Volatile
    private var stitchPrefs = StitchPrefsConfig()

    @Volatile
    private var currentGateReason = GatePauseReason.NONE

    @Volatile
    private var forceChargingOverride = false

    @Volatile
    private var lastChargingState: Boolean = false

    @Volatile
    private var lastBatteryPercent: Int = 100

    private var startupRecoveryDone = false
    private var workerLoopJob: Job? = null
    private var cooldownLoopJob: Job? = null
    private var isInForeground = false
    private var isBound = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            updateBatterySnapshotFromIntent(intent)
            onPowerOrBatteryChanged()
        }
    }

    override fun onCreate() {
        super.onCreate()
        sessionsRoot = File(filesDir, ServiceIpc.SESSIONS_DIR_NAME)
        val queueDir = File(filesDir, ServiceIpc.QUEUE_DIR_NAME)
        val queueFile = File(queueDir, ServiceIpc.QUEUE_FILE_NAME)
        queueStore = JobQueueStore(queueFile)
        sessionStore = FileSessionStore(sessionsRoot)

        val logFile = File(File(filesDir, ServiceIpc.LOGS_DIR_NAME), ServiceIpc.LOG_FILE_NAME)
        stitchLogger = RollingStitchLogger(logFile)
        prefsStore = StitchPrefsStore(
            prefsFile = File(queueDir, ServiceIpc.STITCH_PREFS_FILE_NAME),
            gateStateFile = File(queueDir, ServiceIpc.GATE_STATE_FILE_NAME)
        )

        notifications = NotificationHelper(this)
        notifications.ensureChannels()

        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, ServiceIpc.WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }

        val initialBatteryIntent = registerBatteryReceiverSafely()
        if (initialBatteryIntent != null) {
            updateBatterySnapshotFromIntent(initialBatteryIntent)
        } else {
            refreshBatteryFallback()
        }

        thermalMonitor = ThermalMonitor(this) { status, transition ->
            serviceScope.launch {
                onThermalTransition(status, transition)
            }
        }
        thermalMonitor.start()

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")

        jobRunner = JobRunner(
            sessionsRoot = sessionsRoot,
            queueStore = queueStore,
            memoryProbe = MemoryProbe(this),
            softwareLabel = "SphereCam $versionName",
            engineFactory = { StitchEngineFactory.create() },
            ioDispatcher = Dispatchers.IO,
            thermalThrottledProvider = ::isThermalThrottled,
            stitchLogger = stitchLogger
        )

        incomingMessenger = Messenger(IncomingHandler(Looper.getMainLooper()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedAsFgs = intent?.getBooleanExtra(ServiceIpc.EXTRA_STARTED_AS_FGS, false) == true
        if (startedAsFgs && !enterForegroundSafely(startId)) {
            return START_NOT_STICKY
        }
        notifications.cancelPausedNotification()

        serviceScope.launch {
            ensureStartupRecovery()
            handleCommandIntent(intent)
            evaluateGateAndMaybeRun(startId)
        }
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder {
        isBound = true
        return incomingMessenger.binder
    }

    override fun onRebind(intent: Intent?) {
        isBound = true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isBound = false
        clients.clear()
        if (workerLoopJob?.isActive != true && cooldownLoopJob?.isActive != true) {
            stopSelfIfIdle()
        }
        return true
    }

    override fun onTimeout(startId: Int) {
        handleOsTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleOsTimeout()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(batteryReceiver) }
        thermalMonitor.stop()
        cooldownLoopJob?.cancel()
        workerLoopJob?.cancel()
        releaseWakeLockSafely()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun registerBatteryReceiverSafely(): Intent? = runCatching {
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }.getOrNull()

    private fun updateBatterySnapshotFromIntent(intent: Intent) {
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        lastChargingState = plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        if (level >= 0 && scale > 0) {
            lastBatteryPercent = ((level * 100f) / scale).toInt().coerceIn(0, 100)
        }
    }

    private fun refreshBatteryFallback() {
        lastChargingState = runCatching { batteryManager.isCharging }.getOrDefault(false)
        val capacity = runCatching {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrDefault(100)
        if (capacity in 0..100) {
            lastBatteryPercent = capacity
        }
    }

    private fun enterForegroundSafely(startId: Int): Boolean {
        if (isInForeground) return true
        val initialNotif = notifications.buildInitialForegroundNotification()
        val fgsType = foregroundServiceTypeForApi()
        return try {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.NOTIF_PROGRESS_ID,
                initialNotif,
                fgsType
            )
            isInForeground = true
            true
        } catch (err: Throwable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                err is ForegroundServiceStartNotAllowedException
            ) {
                notifications.postPausedNotification()
                stopSelf(startId)
                false
            } else {
                throw err
            }
        }
    }

    private fun foregroundServiceTypeForApi(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        else -> 0
    }

    private suspend fun ensureStartupRecovery() {
        if (startupRecoveryDone) return
        val (recovered, loadedPrefs) = withContext(Dispatchers.IO) {
            queueStore.requeueInterrupted() to prefsStore.readPrefs()
        }
        stitchPrefs = loadedPrefs
        startupRecoveryDone = true
        broadcastSnapshot(String(StitchJson.encodeQueue(recovered)))
    }

    private suspend fun handleCommandIntent(intent: Intent?) {
        val action = intent?.action ?: return
        applyPrefsFromIntent(intent)
        when (action) {
            ServiceIpc.ACTION_ENQUEUE -> handleEnqueue(intent)
            ServiceIpc.ACTION_CANCEL -> handleCancel(intent)
            ServiceIpc.ACTION_RETRY -> handleRetry(intent)
            ServiceIpc.ACTION_REMOVE -> handleRemove(intent)
            ServiceIpc.ACTION_RESUME_QUEUE -> {
                if (intent.getBooleanExtra(ServiceIpc.EXTRA_FORCE_CHARGING_OVERRIDE, false)) {
                    forceChargingOverride = true
                }
            }
            ServiceIpc.ACTION_SET_PREFS -> Unit
        }
    }

    private suspend fun applyPrefsFromIntent(intent: Intent) {
        if (!intent.hasExtra(ServiceIpc.EXTRA_STITCH_ONLY_CHARGING)) return

        val next = stitchPrefs.copy(
            stitchOnlyCharging = intent.getBooleanExtra(
                ServiceIpc.EXTRA_STITCH_ONLY_CHARGING,
                stitchPrefs.stitchOnlyCharging
            )
        )
        stitchPrefs = next
        if (next.stitchOnlyCharging && !lastChargingState) {
            // Re-arm waiting unless explicitly overridden in this same intent.
            if (!intent.getBooleanExtra(ServiceIpc.EXTRA_FORCE_CHARGING_OVERRIDE, false)) {
                forceChargingOverride = false
            }
        }
        withContext(Dispatchers.IO) {
            prefsStore.writePrefs(next)
        }
    }

    private fun isThermalThrottled(): Boolean = thermalMonitor.isModerateOrAbove()

    private fun evaluateCurrentGate(): GateDecision = StitchGate.evaluate(
        settings = AppSettings(stitchOnlyCharging = stitchPrefs.stitchOnlyCharging),
        charging = lastChargingState,
        thermalStatus = thermalMonitor.currentStatus(),
        batteryPercent = lastBatteryPercent,
        forceChargingOverride = forceChargingOverride
    )

    private suspend fun evaluateGateAndMaybeRun(startId: Int = 0) {
        val hasPendingWork = withContext(Dispatchers.IO) {
            queueStore.read().jobs.any { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
        }
        if (!hasPendingWork) {
            forceChargingOverride = false
            stopCooldownLoop()
            notifications.cancelWaitingNotification()
            updateGateState(GatePauseReason.NONE)
            stopSelfIfIdle()
            return
        }

        when (val decision = evaluateCurrentGate()) {
            GateDecision.Run -> {
                stopCooldownLoop()
                notifications.cancelWaitingNotification()
                updateGateState(GatePauseReason.NONE)
                if (!enterForegroundSafely(startId)) {
                    return
                }
                ensureWorkerRunning()
            }

            is GateDecision.Pause -> {
                if (workerLoopJob?.isActive == true) {
                    jobRunner.requestGatePause(decision.reason)
                }
                handleGateBlocked(decision.reason)
            }
        }
    }

    private suspend fun handleGateBlocked(reason: GatePauseReason) {
        updateGateState(reason)
        notifications.postWaitingNotification(reason)
        stopForegroundOnly()
        if (reason == GatePauseReason.THERMAL) {
            startCooldownLoop()
        } else {
            stopCooldownLoop()
            stopSelfIfIdle()
        }
    }

    private suspend fun updateGateState(reason: GatePauseReason) {
        if (currentGateReason == reason) return
        currentGateReason = reason
        withContext(Dispatchers.IO) {
            prefsStore.writeGateState(reason)
        }
        broadcastGateState(reason)
    }

    private suspend fun onThermalTransition(status: Int, transition: ThermalTransition) {
        when (transition) {
            ThermalTransition.PAUSE_FOR_THERMAL -> {
                stitchLogger.logWarn("StitchService", "Thermal status=$status >= SEVERE; pausing queue")
                jobRunner.requestGatePause(GatePauseReason.THERMAL)
                evaluateGateAndMaybeRun()
            }

            ThermalTransition.READY_TO_RESUME -> {
                stitchLogger.logInfo("StitchService", "Thermal cooldown sustained <= LIGHT; re-evaluating queue")
                stopCooldownLoop()
                evaluateGateAndMaybeRun()
            }

            ThermalTransition.UNCHANGED -> Unit
        }
    }

    private fun onPowerOrBatteryChanged() {
        serviceScope.launch {
            if (!startupRecoveryDone) return@launch
            val decision = evaluateCurrentGate()
            if (decision is GateDecision.Pause && workerLoopJob?.isActive == true) {
                jobRunner.requestGatePause(decision.reason)
                handleGateBlocked(decision.reason)
            } else if (decision is GateDecision.Run && currentGateReason != GatePauseReason.NONE) {
                evaluateGateAndMaybeRun()
            } else if (currentGateReason != GatePauseReason.NONE && decision is GateDecision.Pause && decision.reason != currentGateReason) {
                handleGateBlocked(decision.reason)
            }
        }
    }

    private fun startCooldownLoop() {
        if (cooldownLoopJob?.isActive == true) return
        cooldownLoopJob = serviceScope.launch {
            while (isActive) {
                delay(COOLDOWN_POLL_INTERVAL_MS)
                val ready = thermalMonitor.pollCooldown()
                if (ready) break
            }
        }
    }

    private fun stopCooldownLoop() {
        cooldownLoopJob?.cancel()
        cooldownLoopJob = null
    }

    private suspend fun handleEnqueue(intent: Intent) {
        val sessionId = intent.getStringExtra(ServiceIpc.EXTRA_SESSION_ID) ?: return
        val jobId = intent.getStringExtra(ServiceIpc.EXTRA_JOB_ID) ?: return
        val presetName = intent.getStringExtra(ServiceIpc.EXTRA_PRESET) ?: QualityPreset.HIGH.name
        val canvasWidth = intent.getIntExtra(
            ServiceIpc.EXTRA_CANVAS_WIDTH,
            QualityPreset.HIGH.outputWidth
        )
        val jpegQuality = intent.getIntExtra(
            ServiceIpc.EXTRA_JPEG_QUALITY,
            FALLBACK_JPEG_QUALITY
        )
        val keepBothOnExport = intent.getBooleanExtra(ServiceIpc.EXTRA_KEEP_BOTH, false)

        val queue = withContext(Dispatchers.IO) {
            val existing = queueStore.read()
            val alreadyActive = existing.jobs.any {
                it.sessionId == sessionId && (it.state == JobState.QUEUED || it.state == JobState.RUNNING)
            }
            if (alreadyActive) {
                return@withContext existing
            }
            val session = sessionStore.read(sessionId)
            if (session != null && session.status != SessionStatus.STITCHING) {
                sessionStore.write(session.copy(status = SessionStatus.QUEUED))
            }
            queueStore.enqueue(
                StitchJob(
                    jobId = jobId,
                    sessionId = sessionId,
                    preset = presetName,
                    canvasWidth = canvasWidth,
                    jpegQuality = jpegQuality,
                    enqueuedAtEpochMs = System.currentTimeMillis(),
                    keepBothOnExport = keepBothOnExport
                )
            )
        }
        broadcastJobState(jobId, JobState.QUEUED, StitchErrorCode.OK.code, null, null)
        broadcastSnapshot(String(StitchJson.encodeQueue(queue)))
    }

    private suspend fun handleCancel(intent: Intent) {
        val targetJobId = intent.getStringExtra(ServiceIpc.EXTRA_JOB_ID)
        val runningId = jobRunner.activeJobId

        if (targetJobId == null || targetJobId == runningId) {
            if (jobRunner.requestCancel(runningId)) {
                return
            }
        }

        val cancelled = withContext(Dispatchers.IO) {
            val queue = queueStore.read()
            val target = if (targetJobId != null) {
                queue.jobs.firstOrNull { it.jobId == targetJobId }
            } else {
                null
            } ?: return@withContext null

            if (target.state == JobState.QUEUED) {
                val session = sessionStore.read(target.sessionId)
                if (session != null && (session.status == SessionStatus.QUEUED || session.status == SessionStatus.STITCHING)) {
                    sessionStore.write(session.copy(status = SessionStatus.CAPTURED))
                }
                target.jobId to queueStore.markCancelled(target.jobId, System.currentTimeMillis())
            } else {
                null
            }
        }

        if (cancelled != null) {
            val (id, updatedQueue) = cancelled
            broadcastJobState(id, JobState.CANCELLED, StitchErrorCode.CANCELLED.code, null, null)
            broadcastSnapshot(String(StitchJson.encodeQueue(updatedQueue)))
        }
    }

    private suspend fun handleRetry(intent: Intent) {
        val jobId = intent.getStringExtra(ServiceIpc.EXTRA_JOB_ID) ?: return
        val bumpDegrade = intent.getBooleanExtra(ServiceIpc.EXTRA_BUMP_DEGRADE, false)
        val updated = withContext(Dispatchers.IO) {
            val retried = queueStore.retry(
                jobId = jobId,
                nowEpochMs = System.currentTimeMillis(),
                bumpDegradeLevel = bumpDegrade
            )
            val job = retried.jobs.firstOrNull { it.jobId == jobId }
            if (job != null && job.state == JobState.QUEUED) {
                val session = sessionStore.read(job.sessionId)
                if (session != null && session.status != SessionStatus.DONE) {
                    sessionStore.write(session.copy(status = SessionStatus.QUEUED))
                }
            }
            retried
        }
        broadcastJobState(jobId, JobState.QUEUED, StitchErrorCode.OK.code, null, null)
        broadcastSnapshot(String(StitchJson.encodeQueue(updated)))
    }

    private suspend fun handleRemove(intent: Intent) {
        val jobId = intent.getStringExtra(ServiceIpc.EXTRA_JOB_ID) ?: return
        val updated = withContext(Dispatchers.IO) {
            queueStore.remove(jobId)
        }
        broadcastSnapshot(String(StitchJson.encodeQueue(updated)))
    }

    private fun ensureWorkerRunning() {
        if (workerLoopJob?.isActive == true) return
        workerLoopJob = serviceScope.launch {
            var blockedReason: GatePauseReason? = null
            try {
                while (true) {
                    val gate = evaluateCurrentGate()
                    if (gate is GateDecision.Pause) {
                        blockedReason = gate.reason
                        break
                    }
                    val nextJob = withContext(Dispatchers.IO) {
                        queueStore.nextRunnable()
                    } ?: break

                    acquireWakeLockForJob()
                    try {
                        jobRunner.runJob(
                            job = nextJob,
                            callbacks = serviceCallbacks
                        )
                    } finally {
                        releaseWakeLockSafely()
                    }
                }
            } finally {
                workerLoopJob = null
                val pendingReason = blockedReason ?: (evaluateCurrentGate() as? GateDecision.Pause)?.reason
                val stillHasQueued = withContext(Dispatchers.IO) {
                    queueStore.read().jobs.any { it.state == JobState.QUEUED }
                }
                if (stillHasQueued && pendingReason != null && pendingReason != GatePauseReason.NONE) {
                    handleGateBlocked(pendingReason)
                } else {
                    forceChargingOverride = false
                    notifications.cancelWaitingNotification()
                    updateGateState(GatePauseReason.NONE)
                    stopSelfIfIdle()
                }
            }
        }
    }

    private fun stopForegroundOnly() {
        if (isInForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isInForeground = false
        }
    }

    private fun stopSelfIfIdle() {
        stopForegroundOnly()
        if (!isBound && clients.isEmpty() && cooldownLoopJob?.isActive != true) {
            stopSelf()
        }
    }

    private fun handleOsTimeout() {
        // Must checkpoint quickly and stopSelf within ~2 s per API 35 FGS timeout rules.
        jobRunner.requestTimeoutPause()
        workerLoopJob?.cancel()
        runBlocking {
            withContext(Dispatchers.IO) {
                val updated = queueStore.requeueForPause(jobRunner.activeJobId)
                updated.jobs.filter { it.state == JobState.QUEUED }.forEach { job ->
                    val s = sessionStore.read(job.sessionId)
                    if (s != null && s.status == SessionStatus.STITCHING) {
                        sessionStore.write(s.copy(status = SessionStatus.QUEUED))
                    }
                }
                broadcastSnapshot(String(StitchJson.encodeQueue(updated)))
            }
        }
        releaseWakeLockSafely()
        notifications.postPausedNotification()
        stopForegroundOnly()
        if (TIMEOUT_STOP_FLAG) {
            stopSelf()
        }
    }

    private fun acquireWakeLockForJob() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(ServiceIpc.WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLockSafely() {
        if (wakeLock.isHeld) {
            runCatching { wakeLock.release() }
        }
    }

    private val serviceCallbacks = object : JobCallbacks {
        override fun onQueueSnapshot(queueJson: String) {
            broadcastSnapshot(queueJson)
        }

        override fun onJobProgress(
            jobId: String,
            stageId: Int,
            tenthsOfPercent: Int,
            current: Int,
            total: Int
        ) {
            notifications.maybeUpdateProgress(
                jobId = jobId,
                stageId = stageId,
                tenthsOfPercent = tenthsOfPercent,
                current = current,
                total = total
            )
            broadcastProgress(jobId, stageId, tenthsOfPercent, current, total)
        }

        override fun onJobStateChanged(
            jobId: String,
            state: JobState,
            errorCode: Int,
            errorMessage: String?,
            mediaUri: String?
        ) {
            broadcastJobState(jobId, state, errorCode, errorMessage, mediaUri)
        }

        override fun onJobSucceeded(job: StitchJob) {
            notifications.postCompletionNotification(job.jobId, job.sessionId)
        }

        override fun onJobFailed(job: StitchJob, errorLabel: String) {
            notifications.postFailureNotification(job.jobId, errorLabel)
        }
    }

    private fun broadcastProgress(
        jobId: String,
        stageId: Int,
        tenthsOfPercent: Int,
        current: Int,
        total: Int
    ) {
        val bundle = Bundle().apply {
            putString(ServiceIpc.KEY_JOB_ID, jobId)
            putInt(ServiceIpc.KEY_STAGE_ID, stageId)
            putInt(ServiceIpc.KEY_TENTHS_OF_PERCENT, tenthsOfPercent)
            putInt(ServiceIpc.KEY_CURRENT, current)
            putInt(ServiceIpc.KEY_TOTAL, total)
        }
        sendToAllClients(ServiceIpc.MSG_PROGRESS, bundle)
    }

    private fun broadcastJobState(
        jobId: String,
        state: JobState,
        errorCode: Int,
        errorMessage: String?,
        mediaUri: String?
    ) {
        val bundle = Bundle().apply {
            putString(ServiceIpc.KEY_JOB_ID, jobId)
            putString(ServiceIpc.KEY_STATE, state.name)
            putInt(ServiceIpc.KEY_ERROR_CODE, errorCode)
            putString(ServiceIpc.KEY_ERROR_MESSAGE, errorMessage)
            putString(ServiceIpc.KEY_MEDIA_URI, mediaUri)
        }
        sendToAllClients(ServiceIpc.MSG_JOB_STATE, bundle)
    }

    private fun broadcastSnapshot(json: String) {
        val bundle = Bundle().apply {
            putString(ServiceIpc.KEY_JSON, json)
        }
        sendToAllClients(ServiceIpc.MSG_QUEUE_SNAPSHOT, bundle)
    }

    private fun broadcastGateState(reason: GatePauseReason) {
        val bundle = Bundle().apply {
            putString(ServiceIpc.KEY_GATE_REASON, reason.name)
        }
        sendToAllClients(ServiceIpc.MSG_GATE_STATE, bundle)
    }

    private fun sendToAllClients(what: Int, bundle: Bundle) {
        for (client in clients) {
            val msg = Message.obtain(null, what).apply {
                data = Bundle(bundle)
            }
            try {
                client.send(msg)
            } catch (_: RemoteException) {
                clients.remove(client)
            }
        }
    }

    private fun sendSnapshotToClient(client: Messenger) {
        serviceScope.launch {
            val json = withContext(Dispatchers.IO) {
                String(StitchJson.encodeQueue(queueStore.read()))
            }
            val snapshotMsg = Message.obtain(null, ServiceIpc.MSG_QUEUE_SNAPSHOT).apply {
                data = Bundle().apply {
                    putString(ServiceIpc.KEY_JSON, json)
                }
            }
            val gateMsg = Message.obtain(null, ServiceIpc.MSG_GATE_STATE).apply {
                data = Bundle().apply {
                    putString(ServiceIpc.KEY_GATE_REASON, currentGateReason.name)
                }
            }
            try {
                client.send(snapshotMsg)
                client.send(gateMsg)
            } catch (_: RemoteException) {
                clients.remove(client)
            }
        }
    }

    private inner class IncomingHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                ServiceIpc.MSG_REGISTER_CLIENT -> {
                    val replyTo = msg.replyTo ?: return
                    if (!clients.contains(replyTo)) {
                        clients.add(replyTo)
                    }
                    sendSnapshotToClient(replyTo)
                }
                ServiceIpc.MSG_UNREGISTER_CLIENT -> {
                    val replyTo = msg.replyTo ?: return
                    clients.remove(replyTo)
                }
                ServiceIpc.MSG_REQUEST_SNAPSHOT -> {
                    val replyTo = msg.replyTo ?: return
                    sendSnapshotToClient(replyTo)
                }
                else -> super.handleMessage(msg)
            }
        }
    }
}
