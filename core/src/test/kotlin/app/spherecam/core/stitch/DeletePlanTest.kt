package app.spherecam.core.stitch

import app.spherecam.core.session.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeletePlanTest {

    @Test
    fun separatesRunningJobsToCancelQueuedToRemoveAndDoneExportedUris() {
        val targets = listOf(
            SessionDeleteTarget("s_running", SessionStatus.STITCHING, null),
            SessionDeleteTarget("s_queued", SessionStatus.QUEUED, null),
            SessionDeleteTarget("s_done_exported", SessionStatus.DONE, "content://media/external/images/media/42"),
            SessionDeleteTarget("s_done_local_only", SessionStatus.DONE, null),
            SessionDeleteTarget("s_raw", SessionStatus.CAPTURED, null)
        )
        val jobs = listOf(
            sampleJob("j_run", "s_running", JobState.RUNNING),
            sampleJob("j_q", "s_queued", JobState.QUEUED),
            sampleJob("j_done", "s_done_exported", JobState.DONE),
            sampleJob("j_other_active", "s_unrelated", JobState.QUEUED)
        )

        val plan = DeletePlan.build(targets, jobs)

        assertEquals(
            setOf("s_running", "s_queued", "s_done_exported", "s_done_local_only", "s_raw"),
            plan.sessionIdsToDelete
        )
        assertEquals(listOf("j_run"), plan.jobsToCancel)
        assertEquals(listOf("j_q", "j_done"), plan.jobsToRemove)
        assertEquals(listOf("content://media/external/images/media/42"), plan.exportedMediaUris)
        assertTrue(plan.hasActiveJobs)
        assertTrue(plan.hasExportedPhotos)
    }

    @Test
    fun rawOnlySessionsHaveNoJobsOrExportedUris() {
        val plan = DeletePlan.build(
            targets = listOf(SessionDeleteTarget("s_raw", SessionStatus.CAPTURED, null)),
            jobs = emptyList()
        )
        assertEquals(setOf("s_raw"), plan.sessionIdsToDelete)
        assertTrue(plan.jobsToCancel.isEmpty())
        assertTrue(plan.jobsToRemove.isEmpty())
        assertTrue(plan.exportedMediaUris.isEmpty())
        assertFalse(plan.hasActiveJobs)
        assertFalse(plan.hasExportedPhotos)
    }

    private fun sampleJob(jobId: String, sessionId: String, state: JobState): StitchJob = StitchJob(
        jobId = jobId,
        sessionId = sessionId,
        preset = QualityPreset.HIGH.name,
        canvasWidth = QualityPreset.HIGH.outputWidth,
        jpegQuality = QualityPreset.HIGH.defaultQuality,
        state = state,
        enqueuedAtEpochMs = 1_000L
    )
}
