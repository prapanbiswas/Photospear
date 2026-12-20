package app.spherecam.stitcher

import app.spherecam.core.session.CaptureSection
import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.stitch.GatePauseReason
import app.spherecam.core.stitch.JobQueueStore
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchJob
import app.spherecam.core.stitch.StitchRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class JobRunnerPauseAndThermalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `thermal pause returns active job to QUEUED without incrementing attempt or degradeLevel`() = runTest {
        val sessionsRoot = tempFolder.newFolder("sessions_pause")
        val queueFile = File(tempFolder.newFolder("queue_pause"), "queue.json")
        val store = FileSessionStore(sessionsRoot)
        val queueStore = JobQueueStore(queueFile)

        val sessionId = "20261217T101530Z_pause1"
        store.create(
            SessionFile(
                sessionId = sessionId,
                createdAtEpochMs = 1_795_000_000_000L,
                status = SessionStatus.CAPTURED,
                capture = CaptureSection(plannedFrameCount = 10)
            )
        )
        val sessionDir = store.sessionDir(sessionId)
        val workDir = File(sessionDir, "work").apply { mkdirs() }
        val checkpointFile = File(workDir, "features.bin").apply { writeText("checkpoint") }

        val job = StitchJob(
            jobId = "job_pause1",
            sessionId = sessionId,
            preset = "HIGH",
            canvasWidth = 8192,
            jpegQuality = 92,
            enqueuedAtEpochMs = 1_795_000_001_000L
        )
        queueStore.enqueue(job)

        lateinit var runner: JobRunner
        val engine = object : StitchEngine {
            override suspend fun run(
                request: StitchRequest,
                listener: ProgressListener,
                cancel: CancelSignal
            ): StitchErrorCode {
                listener.onProgress(2, 350, 3, 10)
                runner.requestGatePause(GatePauseReason.THERMAL)
                while (!cancel.isCancelled()) {
                    delay(5)
                }
                return StitchErrorCode.CANCELLED
            }
        }

        runner = JobRunner(
            sessionsRoot = sessionsRoot,
            queueStore = queueStore,
            memoryProbe = MemoryBudgetProvider { 500 },
            softwareLabel = "SphereCam test",
            engineFactory = { engine },
            ioDispatcher = Dispatchers.Unconfined
        )

        var lastState: JobState? = null
        val callbacks = object : JobCallbacks {
            override fun onQueueSnapshot(queueJson: String) = Unit
            override fun onJobProgress(jobId: String, stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) = Unit
            override fun onJobStateChanged(
                jobId: String,
                state: JobState,
                errorCode: Int,
                errorMessage: String?,
                mediaUri: String?
            ) {
                lastState = state
            }
            override fun onJobSucceeded(job: StitchJob) = Unit
            override fun onJobFailed(job: StitchJob, errorLabel: String) = Unit
        }

        val runnerJob = launch {
            runner.runJob(job, callbacks = callbacks)
        }
        runnerJob.join()

        val savedJob = queueStore.read().jobs.single { it.jobId == job.jobId }
        assertEquals(JobState.QUEUED, lastState)
        assertEquals(JobState.QUEUED, savedJob.state)
        assertEquals(0, savedJob.attempt)
        assertEquals(0, savedJob.degradeLevel)
        assertNull(savedJob.errorMessage)
        assertEquals(SessionStatus.QUEUED, store.read(sessionId)?.status)
        assertTrue(checkpointFile.exists())
    }
}
