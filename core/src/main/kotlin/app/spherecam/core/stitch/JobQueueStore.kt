package app.spherecam.core.stitch

import app.spherecam.core.session.AtomicFile
import java.io.File

// Maximum retained terminal jobs in queue.json per CONTRACT `service_ipc`.
const val MAX_FINISHED_JOBS_RETAINED = 30

// Number of failed/killed attempts before degradeLevel starts incrementing (CONTRACT `service_ipc`).
private const val ATTEMPTS_BEFORE_DEGRADE = 2

// Highest degradation tier defined in CONTRACT `presets` (levels 0..3).
const val MAX_DEGRADE_LEVEL = 3

// Full progress scale in tenths of percent.
private const val COMPLETE_TENTHS = 1000

/**
 * Atomic, crash-resilient persistence and state transitions for `queue/queue.json`.
 * Written strictly by the `:stitcher` process (read-only fallback on death recovery in `:app`).
 */
class JobQueueStore(
    private val queueFile: File
) {

    @Synchronized
    fun read(): QueueFile {
        val decoded = AtomicFile.readParsedWithRecovery(queueFile) { bytes ->
            StitchJson.decodeQueue(bytes)
        }
        return decoded ?: QueueFile()
    }

    @Synchronized
    fun enqueue(job: StitchJob): QueueFile {
        val current = read()
        if (current.jobs.any { it.jobId == job.jobId }) {
            return current
        }
        val queuedJob = job.copy(
            state = JobState.QUEUED,
            startedAtEpochMs = null,
            finishedAtEpochMs = null,
            errorCode = null,
            errorMessage = null
        )
        return writeNormalized(current.copy(jobs = current.jobs + queuedJob))
    }

    @Synchronized
    fun nextRunnable(): StitchJob? {
        val jobs = read().jobs
        if (jobs.any { it.state == JobState.RUNNING }) {
            return null
        }
        return jobs
            .asSequence()
            .filter { it.state == JobState.QUEUED }
            .minByOrNull { it.enqueuedAtEpochMs }
    }

    @Synchronized
    fun markRunning(jobId: String, nowEpochMs: Long): QueueFile {
        val current = read()
        check(current.jobs.none { it.state == JobState.RUNNING && it.jobId != jobId }) {
            "Cannot mark $jobId RUNNING while another job is still RUNNING"
        }
        val updated = current.jobs.map { job ->
            if (job.jobId == jobId) {
                job.copy(
                    state = JobState.RUNNING,
                    startedAtEpochMs = nowEpochMs,
                    finishedAtEpochMs = null,
                    lastStageId = job.lastStageId ?: StitchStage.PREFLIGHT.id,
                    errorCode = null,
                    errorMessage = null
                )
            } else {
                job
            }
        }
        return writeNormalized(current.copy(jobs = updated))
    }

    @Synchronized
    fun updateProgress(jobId: String, stageId: Int, tenthsOfPercent: Int): QueueFile {
        val current = read()
        val updated = current.jobs.map { job ->
            if (job.jobId == jobId && job.state == JobState.RUNNING) {
                job.copy(
                    lastStageId = stageId,
                    tenthsOfPercent = tenthsOfPercent.coerceIn(0, COMPLETE_TENTHS)
                )
            } else {
                job
            }
        }
        return writeNormalized(current.copy(jobs = updated))
    }

    @Synchronized
    fun markDone(jobId: String, nowEpochMs: Long): QueueFile {
        val current = read()
        val updated = current.jobs.map { job ->
            if (job.jobId == jobId) {
                job.copy(
                    state = JobState.DONE,
                    finishedAtEpochMs = nowEpochMs,
                    lastStageId = StitchStage.FINALIZE.id,
                    tenthsOfPercent = COMPLETE_TENTHS,
                    errorCode = StitchErrorCode.OK.code,
                    errorMessage = null
                )
            } else {
                job
            }
        }
        return writeNormalized(current.copy(jobs = updated))
    }

    @Synchronized
    fun markFailed(
        jobId: String,
        errorCode: Int,
        errorMessage: String?,
        nowEpochMs: Long
    ): QueueFile {
        val current = read()
        val updated = current.jobs.map { job ->
            if (job.jobId == jobId) {
                job.copy(
                    state = JobState.FAILED,
                    finishedAtEpochMs = nowEpochMs,
                    errorCode = errorCode,
                    errorMessage = errorMessage
                )
            } else {
                job
            }
        }
        return writeNormalized(current.copy(jobs = updated))
    }

    @Synchronized
    fun markCancelled(jobId: String, nowEpochMs: Long): QueueFile {
        val current = read()
        val updated = current.jobs.map { job ->
            if (job.jobId == jobId) {
                job.copy(
                    state = JobState.CANCELLED,
                    finishedAtEpochMs = nowEpochMs,
                    errorCode = StitchErrorCode.CANCELLED.code,
                    errorMessage = null
                )
            } else {
                job
            }
        }
        return writeNormalized(current.copy(jobs = updated))
    }

    /**
     * Recover interrupted `RUNNING` jobs on `:stitcher` process startup:
     * marks back to `QUEUED`, increments `attempt`, and if `attempt >= 2`, raises `degradeLevel` by 1 (max 3).
     */
    @Synchronized
    fun requeueInterrupted(): QueueFile {
        val current = read()
        var changed = false
        val updated = current.jobs.map { job ->
            if (job.state == JobState.RUNNING) {
                changed = true
                val nextAttempt = job.attempt + 1
                val nextDegrade = if (nextAttempt >= ATTEMPTS_BEFORE_DEGRADE) {
                    (job.degradeLevel + 1).coerceAtMost(MAX_DEGRADE_LEVEL)
                } else {
                    job.degradeLevel
                }
                job.copy(
                    state = JobState.QUEUED,
                    attempt = nextAttempt,
                    degradeLevel = nextDegrade,
                    startedAtEpochMs = null,
                    finishedAtEpochMs = null,
                    errorCode = null,
                    errorMessage = null
                )
            } else {
                job
            }
        }
        return if (changed) {
            writeNormalized(current.copy(jobs = updated))
        } else {
            current
        }
    }

    /**
     * Pauses a `RUNNING` job back to `QUEUED` during an OS foreground-service timeout without
     * treating the planned pause as a crash attempt.
     */
    @Synchronized
    fun requeueForTimeout(jobId: String? = null): QueueFile = requeueForPause(jobId)

    /**
     * Cleanly checkpoints a `RUNNING` job back to `QUEUED` (thermal pause, low battery, or FGS
     * timeout) without incrementing [StitchJob.attempt] or [StitchJob.degradeLevel].
     */
    @Synchronized
    fun requeueForPause(jobId: String? = null): QueueFile {
        val current = read()
        var changed = false
        val updated = current.jobs.map { job ->
            val targetMatch = jobId == null || job.jobId == jobId
            if (job.state == JobState.RUNNING && targetMatch) {
                changed = true
                job.copy(
                    state = JobState.QUEUED,
                    startedAtEpochMs = null,
                    finishedAtEpochMs = null,
                    errorCode = null,
                    errorMessage = null
                )
            } else {
                job
            }
        }
        return if (changed) {
            writeNormalized(current.copy(jobs = updated))
        } else {
            current
        }
    }

    /**
     * Persists an automatic degradation-ladder or transient-error retry transition immediately
     * before re-executing the job.
     */
    @Synchronized
    fun scheduleAutoRetry(
        jobId: String,
        nextAttempt: Int,
        nextDegradeLevel: Int
    ): QueueFile {
        val current = read()
        var changed = false
        val clampedLevel = nextDegradeLevel.coerceIn(0, MAX_DEGRADE_LEVEL)
        val safeAttempt = nextAttempt.coerceAtLeast(0)
        val updated = current.jobs.map { job ->
            if (job.jobId == jobId && !job.state.isTerminal) {
                changed = true
                job.copy(
                    state = JobState.QUEUED,
                    attempt = safeAttempt,
                    degradeLevel = clampedLevel,
                    startedAtEpochMs = null,
                    finishedAtEpochMs = null,
                    errorCode = null,
                    errorMessage = null
                )
            } else {
                job
            }
        }
        return if (changed) {
            writeNormalized(current.copy(jobs = updated))
        } else {
            current
        }
    }

    @Synchronized
    fun retry(jobId: String, nowEpochMs: Long, bumpDegradeLevel: Boolean = false): QueueFile {
        val current = read()
        var changed = false
        val updated = current.jobs.map { job ->
            if (job.jobId == jobId && job.state != JobState.RUNNING && job.state != JobState.QUEUED) {
                changed = true
                val nextDegrade = if (bumpDegradeLevel) {
                    (job.degradeLevel + 1).coerceAtMost(MAX_DEGRADE_LEVEL)
                } else {
                    job.degradeLevel
                }
                job.copy(
                    state = JobState.QUEUED,
                    degradeLevel = nextDegrade,
                    enqueuedAtEpochMs = nowEpochMs,
                    startedAtEpochMs = null,
                    finishedAtEpochMs = null,
                    lastStageId = null,
                    tenthsOfPercent = 0,
                    errorCode = null,
                    errorMessage = null
                )
            } else {
                job
            }
        }
        return if (changed) {
            writeNormalized(current.copy(jobs = updated))
        } else {
            current
        }
    }

    @Synchronized
    fun remove(jobId: String): QueueFile {
        val current = read()
        val target = current.jobs.firstOrNull { it.jobId == jobId } ?: return current
        if (target.state == JobState.RUNNING) {
            return current
        }
        val filtered = current.jobs.filterNot { it.jobId == jobId }
        return writeNormalized(current.copy(jobs = filtered))
    }

    private fun writeNormalized(queue: QueueFile): QueueFile {
        val trimmed = trimFinished(queue.jobs)
        val normalized = queue.copy(jobs = trimmed)
        val bytes = StitchJson.encodeQueue(normalized)
        AtomicFile.writeAtomically(queueFile, bytes)
        return normalized
    }

    private fun trimFinished(jobs: List<StitchJob>): List<StitchJob> {
        val terminalJobs = jobs.filter { it.state.isTerminal }
        if (terminalJobs.size <= MAX_FINISHED_JOBS_RETAINED) {
            return jobs
        }
        val keptIds = terminalJobs
            .sortedWith(
                compareByDescending<StitchJob> { it.finishedAtEpochMs ?: it.enqueuedAtEpochMs }
                    .thenByDescending { it.enqueuedAtEpochMs }
            )
            .take(MAX_FINISHED_JOBS_RETAINED)
            .mapTo(HashSet()) { it.jobId }
        return jobs.filter { !it.state.isTerminal || it.jobId in keptIds }
    }
}
