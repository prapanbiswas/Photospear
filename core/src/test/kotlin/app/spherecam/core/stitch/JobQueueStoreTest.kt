package app.spherecam.core.stitch

import app.spherecam.core.session.AtomicFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class JobQueueStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(): Pair<JobQueueStore, File> {
        val queueDir = tempFolder.newFolder("queue")
        val file = File(queueDir, "queue.json")
        return JobQueueStore(file) to file
    }

    private fun sampleJob(
        id: String,
        enqueuedMs: Long,
        state: JobState = JobState.QUEUED,
        finishedMs: Long? = null
    ) = StitchJob(
        jobId = id,
        sessionId = "s_$id",
        preset = "HIGH",
        canvasWidth = 8192,
        jpegQuality = 92,
        state = state,
        enqueuedAtEpochMs = enqueuedMs,
        finishedAtEpochMs = finishedMs
    )

    @Test
    fun fifoOrderAndSingleRunningInvariant() {
        val (store, _) = newStore()
        store.enqueue(sampleJob("j2", enqueuedMs = 200L))
        store.enqueue(sampleJob("j1", enqueuedMs = 100L))
        store.enqueue(sampleJob("j3", enqueuedMs = 300L))

        val first = store.nextRunnable()
        assertEquals("j1", first?.jobId)

        store.markRunning("j1", nowEpochMs = 400L)
        // While j1 is RUNNING, no other job may become runnable.
        assertNull(store.nextRunnable())

        store.markDone("j1", nowEpochMs = 500L)
        assertEquals("j2", store.nextRunnable()?.jobId)
    }

    @Test
    fun interruptionRequeueIncrementsAttemptAndDegradesAfterTwoKills() {
        val (store, _) = newStore()
        store.enqueue(sampleJob("j1", enqueuedMs = 100L))

        // Run #1 -> kill #1 -> attempt=1, degrade=0
        store.markRunning("j1", 200L)
        var after = store.requeueInterrupted().jobs.single()
        assertEquals(JobState.QUEUED, after.state)
        assertEquals(1, after.attempt)
        assertEquals(0, after.degradeLevel)

        // Run #2 -> kill #2 -> attempt=2 >= 2 -> degrade=1
        store.markRunning("j1", 300L)
        after = store.requeueInterrupted().jobs.single()
        assertEquals(JobState.QUEUED, after.state)
        assertEquals(2, after.attempt)
        assertEquals(1, after.degradeLevel)

        // Run #3 -> kill #3 -> attempt=3 -> degrade=2
        store.markRunning("j1", 400L)
        after = store.requeueInterrupted().jobs.single()
        assertEquals(3, after.attempt)
        assertEquals(2, after.degradeLevel)

        // Run #4 -> kill #4 -> attempt=4 -> degrade=3
        store.markRunning("j1", 500L)
        after = store.requeueInterrupted().jobs.single()
        assertEquals(4, after.attempt)
        assertEquals(3, after.degradeLevel)

        // Run #5 -> kill #5 -> capped at degrade=3
        store.markRunning("j1", 600L)
        after = store.requeueInterrupted().jobs.single()
        assertEquals(5, after.attempt)
        assertEquals(3, after.degradeLevel)
    }

    @Test
    fun trimsFinishedJobsToThirtyWhilePreservingActive() {
        val (store, _) = newStore()
        for (i in 1..35) {
            store.enqueue(sampleJob("done_$i", enqueuedMs = i * 10L))
            store.markRunning("done_$i", i * 10L + 1)
            store.markDone("done_$i", i * 10L + 2)
        }
        store.enqueue(sampleJob("queued_1", enqueuedMs = 10_000L))

        val jobs = store.read().jobs
        val terminal = jobs.filter { it.state.isTerminal }
        val queued = jobs.filter { it.state == JobState.QUEUED }
        assertEquals(30, terminal.size)
        assertEquals(1, queued.size)
        // Oldest 5 finished jobs (done_1..done_5) were trimmed.
        assertEquals(true, terminal.none { it.jobId == "done_1" || it.jobId == "done_5" })
        assertEquals(true, terminal.any { it.jobId == "done_6" && it.jobId.isNotEmpty() })
        assertEquals(true, terminal.any { it.jobId == "done_35" })
    }

    @Test
    fun removeSkipsRunningJobsAndRecoversCorruptMainFromPrev() {
        val (store, file) = newStore()
        store.enqueue(sampleJob("j1", enqueuedMs = 100L))
        store.markRunning("j1", nowEpochMs = 200L)

        // Running job cannot be removed.
        store.remove("j1")
        assertEquals(1, store.read().jobs.size)

        // Second write creates .prev backup of valid RUNNING j1, then simulate corrupt main file.
        store.enqueue(sampleJob("j2", enqueuedMs = 300L))
        file.writeText("{ corrupt json", StandardCharsets.UTF_8)
        AtomicFile.tmpFileFor(file).delete()

        val recovered = store.read()
        assertEquals(1, recovered.jobs.size)
        assertEquals("j1", recovered.jobs.single().jobId)
    }

    @Test
    fun unknownFieldsInQueueJsonAreTolerated() {
        val (_, file) = newStore()
        file.writeText(
            """
            {
              "schemaVersion": 1,
              "futureHeader": "ok",
              "jobs": [
                {
                  "jobId": "j_x",
                  "sessionId": "20261122T101530Z_ab12cd",
                  "preset": "HIGH",
                  "canvasWidth": 8192,
                  "jpegQuality": 92,
                  "state": "QUEUED",
                  "enqueuedAtEpochMs": 1795000100000,
                  "extraJobTag": 42
                }
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8
        )
        val store = JobQueueStore(file)
        val decoded = store.read()
        assertEquals(1, decoded.jobs.size)
        assertEquals("j_x", decoded.jobs.single().jobId)
    }

    @Test
    fun scheduleAutoRetryPersistsAttemptAndClampsDegradeLevel() {
        val (store, _) = newStore()
        store.enqueue(sampleJob("j_retry", enqueuedMs = 100L))
        store.markRunning("j_retry", nowEpochMs = 200L)

        val updated = store.scheduleAutoRetry("j_retry", nextAttempt = 2, nextDegradeLevel = 4)
        val job = updated.jobs.single()
        assertEquals(JobState.QUEUED, job.state)
        assertEquals(2, job.attempt)
        assertEquals(MAX_DEGRADE_LEVEL, job.degradeLevel)
        assertEquals(job, store.read().jobs.single())
    }
}
