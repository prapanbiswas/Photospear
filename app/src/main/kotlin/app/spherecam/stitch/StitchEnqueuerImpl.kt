package app.spherecam.stitch

import app.spherecam.core.session.SessionIds
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionStore
import app.spherecam.core.settings.JpegQualityRule
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.QualityPreset
import app.spherecam.core.stitch.StitchJob
import app.spherecam.data.SettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

private const val FRAMES_DIR_NAME = "frames"

/**
 * Concrete [StitchEnqueuer] reading user preset/quality defaults (or explicit sheet overrides)
 * and submitting jobs to `:stitcher`'s [app.spherecam.stitcher.StitchService].
 */
class StitchEnqueuerImpl(
    private val settingsRepository: SettingsRepository,
    private val sessionStore: SessionStore,
    private val stitchClient: StitchClient,
    private val ioDispatcher: CoroutineDispatcher
) : StitchEnqueuer {

    override suspend fun enqueue(
        sessionId: String,
        preset: QualityPreset?,
        jpegQuality: Int?,
        keepBothOnExport: Boolean
    ): EnqueueResult = withContext(ioDispatcher) {
        val activeExists = stitchClient.snapshot.value.jobs.any { job ->
            job.sessionId == sessionId &&
                (job.state == JobState.QUEUED || job.state == JobState.RUNNING)
        }
        if (activeExists) {
            return@withContext EnqueueResult.Rejected("Session is already in the stitch queue")
        }

        val session = sessionStore.read(sessionId)
            ?: return@withContext EnqueueResult.Rejected("Session not found")

        if (!session.status.isStitchable) {
            return@withContext EnqueueResult.Rejected("Session status ${session.status} cannot be stitched")
        }

        val sessionDir = sessionStore.sessionDir(sessionId)
        val framesDir = File(sessionDir, FRAMES_DIR_NAME)
        if (session.status == SessionStatus.DONE &&
            session.capture?.keepRawFrames == false &&
            !framesDir.exists()
        ) {
            return@withContext EnqueueResult.Rejected("Raw frames were already cleaned up after export")
        }

        val settings = settingsRepository.settings.first()
        val chosenPreset = preset ?: settings.defaultPreset
        val chosenQuality = if (jpegQuality != null) {
            jpegQuality.coerceIn(chosenPreset.minQuality, chosenPreset.maxQuality)
        } else {
            JpegQualityRule.effectiveQuality(chosenPreset, settings.jpegQuality)
        }
        val nowMs = System.currentTimeMillis()
        val jobId = "j_${SessionIds.newId(nowEpochMs = nowMs)}"

        val job = StitchJob(
            jobId = jobId,
            sessionId = sessionId,
            preset = chosenPreset.name,
            canvasWidth = chosenPreset.outputWidth,
            jpegQuality = chosenQuality,
            state = JobState.QUEUED,
            enqueuedAtEpochMs = nowMs,
            keepBothOnExport = keepBothOnExport
        )
        stitchClient.enqueue(job = job, keepBothOnExport = keepBothOnExport)
        EnqueueResult.Enqueued(jobId)
    }
}
