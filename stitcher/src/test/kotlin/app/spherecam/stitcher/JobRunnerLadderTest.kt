package app.spherecam.stitcher

import app.spherecam.core.session.CaptureSection
import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.stitch.JobQueueStore
import app.spherecam.core.stitch.JobState
import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchJob
import app.spherecam.core.stitch.StitchRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class JobRunnerLadderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class RecordingCallbacks : JobCallbacks {
        var succeededJob: StitchJob? = null
        var failedJob: StitchJob? = null
        var failedLabel: String? = null
        override fun onQueueSnapshot(queueJson: String) = Unit
        override fun onJobProgress(jobId: String, stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) = Unit
        override fun onJobStateChanged(jobId: String, state: JobState, errorCode: Int, errorMessage: String?, mediaUri: String?) = Unit
        override fun onJobSucceeded(job: StitchJob) { succeededJob = job }
        override fun onJobFailed(job: StitchJob, errorLabel: String) {
            failedJob = job
            failedLabel = errorLabel
        }
    }

    @Test
    fun oomAutoDegradesAndCleansWorkDirOnDoneWhilePreservingOutAndReport() = runTest {
        val sessionsRoot = tempFolder.newFolder("sessions")
        val queueFile = File(tempFolder.newFolder("queue"), "queue.json")
        val logFile = File(tempFolder.newFolder("logs"), "stitcher.log")
        val store = FileSessionStore(sessionsRoot)
        val queueStore = JobQueueStore(queueFile)

        val sessionId = "20261122T101530Z_lad1"
        store.create(
            SessionFile(
                sessionId = sessionId,
                createdAtEpochMs = 1_795_000_000_000L,
                status = SessionStatus.CAPTURED,
                capture = CaptureSection(plannedFrameCount = 2)
            )
        )
        val sessionDir = store.sessionDir(sessionId)
        val workDir = File(sessionDir, "work").apply { mkdirs() }
        File(workDir, "temp_tile.raw").writeText("scratch")

        val job = StitchJob(
            jobId = "job_lad1",
            sessionId = sessionId,
            preset = "HIGH",
            canvasWidth = 8192,
            jpegQuality = 92,
            enqueuedAtEpochMs = 1_795_000_001_000L
        )
        queueStore.enqueue(job)

        val seenDegrades = mutableListOf<Int>()
        val engine = object : StitchEngine {
            override suspend fun run(
                request: StitchRequest,
                listener: ProgressListener,
                cancel: CancelSignal
            ): StitchErrorCode {
                seenDegrades.add(request.degradeLevel)
                return if (request.degradeLevel < 2) {
                    StitchErrorCode.OUT_OF_MEMORY
                } else {
                    File(request.outputJpegPath).apply { parentFile?.mkdirs(); writeText("pano") }
                    File(request.viewerProxyPath).apply { parentFile?.mkdirs(); writeText("proxy") }
                    File(request.thumbPath).apply { parentFile?.mkdirs(); writeText("thumb") }
                    File(request.reportPath).writeText(
                        """{"sessionId":"$sessionId","status":"DONE","errorCode":0,"totalElapsedMs":2500.0,"peakRssMb":210.0,"degradeLevel":2}"""
                    )
                    listener.onProgress(8, 1000, 0, 0)
                    StitchErrorCode.OK
                }
            }
        }

        val runner = JobRunner(
            sessionsRoot = sessionsRoot,
            queueStore = queueStore,
            memoryProbe = MemoryBudgetProvider { 500 },
            softwareLabel = "SphereCam test",
            engineFactory = { engine },
            ioDispatcher = Dispatchers.Unconfined,
            stitchLogger = RollingStitchLogger(logFile)
        )

        val cb = RecordingCallbacks()
        runner.runJob(job, callbacks = cb)

        assertEquals(listOf(0, 1, 2), seenDegrades)
        assertEquals(JobState.DONE, cb.succeededJob?.state)
        assertEquals(2, cb.succeededJob?.degradeLevel)
        assertEquals(2, cb.succeededJob?.attempt)
        assertFalse(workDir.exists())
        assertTrue(File(sessionDir, "stitch_report.json").exists())
        assertTrue(File(sessionDir, "out/pano.jpg").exists())
        assertTrue(logFile.exists() && logFile.length() > 0L)
    }

    @Test
    fun alignmentFailureNeverAutoRetriesAndKeepsWorkDirOnFailed() = runTest {
        val sessionsRoot = tempFolder.newFolder("sessions_fail")
        val queueFile = File(tempFolder.newFolder("queue_fail"), "queue.json")
        val store = FileSessionStore(sessionsRoot)
        val queueStore = JobQueueStore(queueFile)

        val sessionId = "20261122T101530Z_fail1"
        store.create(
            SessionFile(
                sessionId = sessionId,
                createdAtEpochMs = 1_795_000_000_000L,
                status = SessionStatus.CAPTURED
            )
        )
        val sessionDir = store.sessionDir(sessionId)
        val workDir = File(sessionDir, "work").apply { mkdirs() }
        File(workDir, "features.bin").writeText("keepme")

        val job = StitchJob(
            jobId = "job_fail1",
            sessionId = sessionId,
            preset = "HIGH",
            canvasWidth = 8192,
            jpegQuality = 92,
            enqueuedAtEpochMs = 1_795_000_001_000L
        )
        queueStore.enqueue(job)

        var runCount = 0
        val engine = object : StitchEngine {
            override suspend fun run(
                request: StitchRequest,
                listener: ProgressListener,
                cancel: CancelSignal
            ): StitchErrorCode {
                runCount++
                return StitchErrorCode.ALIGNMENT_FAILED
            }
        }

        val runner = JobRunner(
            sessionsRoot = sessionsRoot,
            queueStore = queueStore,
            memoryProbe = MemoryBudgetProvider { 500 },
            softwareLabel = "SphereCam test",
            engineFactory = { engine },
            ioDispatcher = Dispatchers.Unconfined
        )

        val cb = RecordingCallbacks()
        runner.runJob(job, callbacks = cb)

        assertEquals(1, runCount)
        assertEquals(JobState.FAILED, cb.failedJob?.state)
        assertTrue(cb.failedLabel!!.contains("overlap", ignoreCase = true))
        assertTrue(workDir.exists())
        assertEquals(SessionStatus.FAILED, store.read(sessionId)?.status)
    }
}
