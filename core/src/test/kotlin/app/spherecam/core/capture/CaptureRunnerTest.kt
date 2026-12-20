package app.spherecam.core.capture

import app.spherecam.core.grid.GridPlan
import app.spherecam.core.grid.GridPlanner
import app.spherecam.core.math.Quat
import app.spherecam.core.math.Vec3
import app.spherecam.core.session.AtomicFile
import app.spherecam.core.session.CaptureSection
import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.FrameRecord
import app.spherecam.core.session.QuatDto
import app.spherecam.core.session.SessionFile
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionStore
import app.spherecam.core.session.SessionSummary
import app.spherecam.core.testutil.ScriptedSweep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class CaptureRunnerTest {

    private val ms = 1_000_000L
    private val degToRad = PI / 180.0

    private class FakeShutterPort(
        var delayMs: Long = 120L,
        var failNextWithReason: String? = null
    ) : ShutterPort {
        val requests = ArrayList<StillRequest>()

        override suspend fun takeStill(request: StillRequest): StillResult {
            requests.add(request)
            delay(delayMs)
            val failReason = failNextWithReason
            if (failReason != null) {
                failNextWithReason = null
                throw CaptureFailedException(failReason)
            }
            val payload = "FAKE_JPEG_${request.frameId}".toByteArray()
            AtomicFile.writeAtomically(request.destination, payload)
            return StillResult(
                relativeFile = request.relativeFile,
                exposureTimeNs = 10_000_000L,
                iso = 100,
                focusDistanceDiopters = 0.0,
                sensorTimestampNs = null,
                timestampsComparable = false
            )
        }
    }

    private fun testPlan(): GridPlan = GridPlanner.plan(51.9, 66.0, 0.30)

    private fun newInitialSession(
        plan: GridPlan,
        id: String = "20261122T101530Z_run001",
        frames: List<FrameRecord> = emptyList()
    ): SessionFile = SessionFile(
        sessionId = id,
        createdAtEpochMs = 1_795_000_000_000L,
        status = SessionStatus.CAPTURING,
        capture = CaptureSection(
            portraitHFovDeg = plan.portraitHFovDeg,
            portraitVFovDeg = plan.portraitVFovDeg,
            startHeadingDeg = 0.0,
            plannedFrameCount = plan.nodes.size
        ),
        frames = frames
    )

    private fun TestScope.testDispatcher(): CoroutineDispatcher =
        StandardTestDispatcher(testScheduler)

    private fun TestScope.childRunnerScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

    private fun TestScope.advanceUntilDone(
        maxWaitMs: Long = 5_000L,
        predicate: () -> Boolean
    ) {
        var elapsed = 0L
        runCurrent()
        while (!predicate() && elapsed < maxWaitMs) {
            advanceTimeBy(10L)
            runCurrent()
            elapsed += 10L
        }
        assertTrue("Timed out after ${maxWaitMs}ms waiting for condition", predicate())
    }

    @Test
    fun test1_full28NodeSweepWrites28JpegsAndUpdatesSessionJsonAfterEveryShot() = runTest {
        val tempRoot = createTempDirectory("runner_t1").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))
            val shutter = FakeShutterPort(delayMs = 120L)
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = shutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher()
            )

            val savedCountsPerShot = ArrayList<Int>()
            var allDoneEvents = 0
            val eventJob = childScope.launch {
                runner.events.collect { event ->
                    when (event) {
                        is CaptureEvent.ShotSaved -> {
                            val persistedCount = store.read(initial.sessionId)?.frames?.size ?: -1
                            savedCountsPerShot.add(persistedCount)
                        }
                        CaptureEvent.AllNodesCaptured -> allDoneEvents++
                        else -> Unit
                    }
                }
            }

            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            var tMs = 100L
            fun emitPose(q: Quat) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q))
                advanceTimeBy(10L)
                runCurrent()
                tMs += 10L
            }

            // Initial settle on first target
            var currentQ = ScriptedSweep.nodeOrientation(plan.nodes[plan.order.first()], 0.0)
            repeat(5) { emitPose(currentQ) }

            for (targetId in plan.order) {
                val targetQ = ScriptedSweep.nodeOrientation(plan.nodes[targetId], 0.0)
                val startQ = currentQ
                for (step in 1..30) {
                    emitPose(startQ.slerp(targetQ, step / 30.0))
                }
                currentQ = targetQ

                var holdStep = 0
                while (runner.snapshot.value.ui.nodes[targetId].state != NodeState.CAPTURED && holdStep < 150) {
                    val jitter = 0.35 * sin(2.0 * PI * 0.5 * (holdStep * 0.01))
                    emitPose(Quat.fromAxisAngle(Vec3.UNIT_X, jitter * degToRad) * targetQ)
                    holdStep++
                }
            }
            // Wait cooldown and 100 ms margin
            advanceTimeBy(200L)
            runCurrent()

            assertEquals((1..28).toList(), savedCountsPerShot)
            assertEquals(1, allDoneEvents)
            val diskSession = store.read(initial.sessionId)!!
            assertEquals(SessionStatus.CAPTURING, diskSession.status)
            assertEquals(28, diskSession.frames.size)
            assertEquals(28, runner.snapshot.value.footprints.size)
            for (fp in runner.snapshot.value.footprints) {
                assertEquals(4, fp.corners.size)
                assertEquals(1.0, fp.corners[0].norm(), 1e-6)
            }
            for (i in 0 until 28) {
                assertTrue(store.frameFile(initial.sessionId, i).isFile)
            }

            eventJob.cancel()
            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test2_cancellingScopeAfterShot5LeavesExactly5FramesOnDisk() = runTest {
        val tempRoot = createTempDirectory("runner_t2").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))
            val shutter = FakeShutterPort(delayMs = 80L)
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = shutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher()
            )

            var shotsSaved = 0
            childScope.launch {
                runner.events.collect { event ->
                    if (event is CaptureEvent.ShotSaved) {
                        shotsSaved++
                    }
                }
            }

            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            var tMs = 100L
            for (idx in 0 until 5) {
                val targetId = plan.order[idx]
                val targetQ = ScriptedSweep.nodeOrientation(plan.nodes[targetId], 0.0)
                while (shotsSaved <= idx) {
                    poseFeed.tryEmit(OrientationInput(tMs * ms, targetQ))
                    advanceTimeBy(20L)
                    runCurrent()
                    tMs += 20L
                }
            }
            assertEquals(5, shotsSaved)

            // Kill scope immediately after 5th shot completes
            childScope.cancel()
            advanceUntilIdle()

            val persisted = store.read(initial.sessionId)!!
            assertEquals(5, persisted.frames.size)
            assertEquals(SessionStatus.CAPTURING, persisted.status)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test3_shutterFailureEmitsShotFailedLeavesNodePendingAndReusesFrameId() = runTest {
        val tempRoot = createTempDirectory("runner_t3").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))
            val shutter = FakeShutterPort(delayMs = 50L, failNextWithReason = "CAMERA_BUSY")
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = shutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher()
            )

            val events = ArrayList<CaptureEvent>()
            val eventJob = childScope.launch { runner.events.collect { events.add(it) } }
            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            val targetId = plan.order.first()
            val q0 = ScriptedSweep.nodeOrientation(plan.nodes[targetId], 0.0)

            var tMs = 100L
            var guard = 0
            while (events.none { it is CaptureEvent.ShotFailed } && guard++ < 200) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }
            assertTrue(events.contains(CaptureEvent.ShotFailed("CAMERA_BUSY")))
            assertEquals(0, store.read(initial.sessionId)!!.frames.size)
            assertFalse(store.frameFile(initial.sessionId, 0).exists())
            assertTrue(runner.snapshot.value.ui.nodes[targetId].state != NodeState.CAPTURED)

            // Wait past 1000 ms failure cooldown + 350 ms hold + 50 ms shutter
            guard = 0
            while (events.none { it is CaptureEvent.ShotSaved } && guard++ < 200) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }

            val saved = store.read(initial.sessionId)!!.frames
            assertEquals(1, saved.size)
            assertEquals(0, saved[0].id)
            assertEquals("frames/f000.jpg", saved[0].file)
            assertTrue(store.frameFile(initial.sessionId, 0).isFile)

            eventJob.cancel()
            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test4_undoDeletesJpegReusesFrameIdAndRefusesWhileCapturing() = runTest {
        val tempRoot = createTempDirectory("runner_t4").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))
            val shutter = FakeShutterPort(delayMs = 60L)
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = shutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher()
            )

            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            val targetId = plan.order.first()
            val q0 = ScriptedSweep.nodeOrientation(plan.nodes[targetId], 0.0)
            var tMs = 100L

            // Capture first shot -> frameId 0.
            var guard = 0
            while (runner.snapshot.value.ui.capturedCount < 1 && guard++ < 200) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }
            assertTrue(store.frameFile(initial.sessionId, 0).exists())
            assertEquals(1, runner.snapshot.value.footprints.size)

            // Undo -> returns true, deletes f000.jpg, removes record & footprint.
            val undoDeferred = CompletableDeferred<Boolean>()
            childScope.launch { undoDeferred.complete(runner.undo()) }
            advanceUntilDone { undoDeferred.isCompleted }
            assertTrue(undoDeferred.await())
            assertFalse(store.frameFile(initial.sessionId, 0).exists())
            assertEquals(0, store.read(initial.sessionId)!!.frames.size)
            assertEquals(0, runner.snapshot.value.footprints.size)

            // Make next shutter slow so we can call undo() while CAPTURING.
            shutter.delayMs = 500L
            guard = 0
            while (runner.snapshot.value.ui.phase != CapturePhase.CAPTURING && guard++ < 200) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }
            assertEquals(CapturePhase.CAPTURING, runner.snapshot.value.ui.phase)
            val busyUndo = CompletableDeferred<Boolean>()
            childScope.launch { busyUndo.complete(runner.undo()) }
            runCurrent()
            assertFalse("undo() must return false while CAPTURING", busyUndo.await())

            // Let slow shot finish -> reuses frameId 0 ("frames/f000.jpg").
            advanceTimeBy(600L)
            runCurrent()
            val frames = store.read(initial.sessionId)!!.frames
            assertEquals(1, frames.size)
            assertEquals(0, frames[0].id)
            assertTrue(store.frameFile(initial.sessionId, 0).exists())

            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test5_sensorStallWatchdogFiresAfter600MsAndClearsOnResume() = runTest {
        val tempRoot = createTempDirectory("runner_t5").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))
            val shutter = FakeShutterPort()
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = shutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher()
            )

            val stallEvents = ArrayList<Boolean>()
            val eventJob = childScope.launch {
                runner.events.collect { event ->
                    if (event is CaptureEvent.SensorStalled) stallEvents.add(event.stalled)
                }
            }
            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            val qAway = ScriptedSweep.worldFromDevice(yawDeg = 30.0, pitchDeg = 0.0)
            poseFeed.tryEmit(OrientationInput(100 * ms, qAway))
            runCurrent()

            // Silence for 600 ms -> watchdog checks at 100..600 ms, exceeding SENSOR_STALL_MS (500 ms).
            advanceTimeBy(600L)
            runCurrent()

            assertEquals(listOf(true), stallEvents)
            assertEquals(CapturePhase.PAUSED_SENSOR, runner.snapshot.value.ui.phase)
            assertEquals(CaptureHint.SENSOR_LOST, runner.snapshot.value.ui.hint)

            // Resume sample arrives -> clears stall cleanly.
            poseFeed.tryEmit(OrientationInput(800 * ms, qAway))
            runCurrent()

            assertEquals(listOf(true, false), stallEvents)
            assertEquals(CapturePhase.READY, runner.snapshot.value.ui.phase)

            eventJob.cancel()
            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test6_finishReturnsTooFewFramesNeedsReviewWithZenithHoleAndFinalizedWithNeighbors() = runTest {
        val tempRoot = createTempDirectory("runner_t6").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)

            // Part A: 3 frames -> TooFewFrames(3)
            val threeFrames = plan.nodes.take(3).mapIndexed { idx, node ->
                FrameRecord(
                    id = idx,
                    nodeId = node.nodeId,
                    ring = node.ring,
                    index = node.index,
                    plannedYawDeg = node.yawDeg,
                    plannedPitchDeg = node.pitchDeg,
                    file = "frames/f00$idx.jpg",
                    quat = QuatDto(1.0, 0.0, 0.0, 0.0)
                )
            }
            val s3 = store.create(newInitialSession(plan, id = "20261122T101530Z_three", frames = threeFrames))
            val childA = childRunnerScope()
            val runner3 = CaptureRunner(
                scope = childA, plan = plan, startHeadingDeg = 0.0, initialSession = s3,
                store = store, shutter = FakeShutterPort(), exposureNs = { 10_000_000L },
                fxPx = 3080.0, nowMs = { testScheduler.currentTime }, ioDispatcher = testDispatcher()
            )
            runner3.start(MutableSharedFlow())
            runCurrent()
            val f3 = CompletableDeferred<FinishOutcome>()
            childA.launch { f3.complete(runner3.finish(force = false)) }
            runCurrent()
            assertEquals(FinishOutcome.TooFewFrames(3), f3.await())
            runner3.stop()
            childA.cancel()

            // Part B: 27 frames (zenith missing) -> NeedsReview with pitch >= 75°, then finish(true) -> CAPTURED + neighbors
            val zenithId = plan.nodes.first { it.pitchDeg > 89.0 }.id
            val twentySeven = plan.nodes.filter { it.id != zenithId }.mapIndexed { idx, node ->
                val q = ScriptedSweep.nodeOrientation(node, 0.0)
                FrameRecord(
                    id = idx,
                    nodeId = node.nodeId,
                    ring = node.ring,
                    index = node.index,
                    plannedYawDeg = node.yawDeg,
                    plannedPitchDeg = node.pitchDeg,
                    file = "frames/f${idx.toString().padStart(3, '0')}.jpg",
                    quat = QuatDto(q.w, q.x, q.y, q.z)
                )
            }
            val s27 = store.create(newInitialSession(plan, id = "20261122T101530Z_twenty7", frames = twentySeven))
            val childB = childRunnerScope()
            val runner27 = CaptureRunner(
                scope = childB, plan = plan, startHeadingDeg = 0.0, initialSession = s27,
                store = store, shutter = FakeShutterPort(), exposureNs = { 10_000_000L },
                fxPx = 3080.0, nowMs = { testScheduler.currentTime }, ioDispatcher = testDispatcher()
            )
            runner27.start(MutableSharedFlow())
            runCurrent()

            val reviewDeferred = CompletableDeferred<FinishOutcome>()
            childB.launch { reviewDeferred.complete(runner27.finish(force = false)) }
            runCurrent()
            val review = reviewDeferred.await() as FinishOutcome.NeedsReview
            assertFalse(review.report.complete)
            assertTrue(
                "Expected hole with pitchDeg >= 75, got ${review.report.holes}",
                review.report.holes.any { it.pitchDeg >= 75.0 }
            )

            val forcedDeferred = CompletableDeferred<FinishOutcome>()
            childB.launch { forcedDeferred.complete(runner27.finish(force = true)) }
            advanceUntilDone { forcedDeferred.isCompleted }
            val finished = forcedDeferred.await() as FinishOutcome.Finished
            assertEquals(SessionStatus.CAPTURED, finished.session.status)
            assertTrue(finished.session.frames.all { it.neighbors.isNotEmpty() })
            assertEquals(SessionStatus.CAPTURED, store.read(s27.sessionId)!!.status)
            childB.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test7_pauseCancelsSensorCollectionAndResumeRestartsIt() = runTest {
        val tempRoot = createTempDirectory("runner_t7").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope, plan = plan, startHeadingDeg = 0.0, initialSession = initial,
                store = store, shutter = FakeShutterPort(), exposureNs = { 10_000_000L },
                fxPx = 3080.0, nowMs = { testScheduler.currentTime }, ioDispatcher = testDispatcher()
            )

            var activeCollectors = 0
            var totalStarts = 0
            val trackedFlow = flow {
                activeCollectors++
                totalStarts++
                try {
                    val q = ScriptedSweep.worldFromDevice(20.0, 0.0)
                    var t = 100L
                    while (true) {
                        emit(OrientationInput(t * ms, q))
                        delay(20L)
                        t += 20L
                    }
                } finally {
                    activeCollectors--
                }
            }

            runner.start(trackedFlow)
            runCurrent()
            assertEquals(1, activeCollectors)
            assertEquals(1, totalStarts)

            runner.pause()
            runCurrent()
            assertEquals(0, activeCollectors)

            runner.resume()
            runCurrent()
            assertEquals(1, activeCollectors)
            assertEquals(2, totalStarts)

            runner.stop()
            runCurrent()
            assertEquals(0, activeCollectors)
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test8_storeWriteFailureEmitsStorageFailureDeletesJpegAndLeavesNoOrphanRecord() = runTest {
        val tempRoot = createTempDirectory("runner_t8").toFile()
        try {
            val plan = testPlan()
            val delegate = FileSessionStore(tempRoot)
            var failWrite = false
            val failingStore = object : SessionStore {
                override fun create(initial: SessionFile): SessionFile = delegate.create(initial)
                override fun read(id: String): SessionFile? = delegate.read(id)
                override fun write(session: SessionFile) {
                    if (failWrite) throw IOException("Simulated disk full")
                    delegate.write(session)
                }
                override fun list(): List<SessionSummary> = delegate.list()
                override fun delete(id: String): Boolean = delegate.delete(id)
                override fun sessionDir(id: String): File = delegate.sessionDir(id)
                override fun frameFile(id: String, frameId: Int): File = delegate.frameFile(id, frameId)
            }

            val initial = failingStore.create(newInitialSession(plan))
            val shutter = FakeShutterPort(delayMs = 40L)
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope, plan = plan, startHeadingDeg = 0.0, initialSession = initial,
                store = failingStore, shutter = shutter, exposureNs = { 10_000_000L },
                fxPx = 3080.0, nowMs = { testScheduler.currentTime }, ioDispatcher = testDispatcher()
            )

            val events = ArrayList<CaptureEvent>()
            val eventJob = childScope.launch { runner.events.collect { events.add(it) } }
            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            failWrite = true
            val q0 = ScriptedSweep.nodeOrientation(plan.nodes[plan.order.first()], 0.0)
            var tMs = 100L
            var guard = 0
            while (events.none { it is CaptureEvent.ShotFailed } && guard++ < 200) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }

            assertTrue(events.contains(CaptureEvent.ShotFailed("STORAGE")))
            assertFalse(
                "Orphan JPEG must be deleted on persist failure",
                failingStore.frameFile(initial.sessionId, 0).exists()
            )
            assertEquals(0, failingStore.read(initial.sessionId)!!.frames.size)
            assertEquals(0, runner.snapshot.value.ui.capturedCount)

            eventJob.cancel()
            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test9_resumeFrom10FrameSessionContinuesAtId10AndFinishesAll28() = runTest {
        val tempRoot = createTempDirectory("runner_t9_resume").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val originalStartHeading = 40.0
            val headingOffset = 25.0
            val effectiveHeading = originalStartHeading + headingOffset

            val first10Frames = (0 until 10).map { idx ->
                val nodeId = plan.order[idx]
                val node = plan.nodes[nodeId]
                val q = ScriptedSweep.nodeOrientation(node, originalStartHeading)
                FrameRecord(
                    id = idx,
                    nodeId = node.nodeId,
                    ring = node.ring,
                    index = node.index,
                    plannedYawDeg = node.yawDeg,
                    plannedPitchDeg = node.pitchDeg,
                    file = "frames/f${idx.toString().padStart(3, '0')}.jpg",
                    quat = QuatDto(q.w, q.x, q.y, q.z)
                )
            }
            val initialSession = store.create(
                SessionFile(
                    sessionId = "20261122T101530Z_res001",
                    createdAtEpochMs = 1_795_000_000_000L,
                    status = SessionStatus.CAPTURING,
                    capture = CaptureSection(
                        portraitHFovDeg = plan.portraitHFovDeg,
                        portraitVFovDeg = plan.portraitVFovDeg,
                        startHeadingDeg = originalStartHeading,
                        headingOffsetDeg = headingOffset,
                        plannedFrameCount = plan.nodes.size
                    ),
                    frames = first10Frames
                )
            )
            for (i in 0 until 10) {
                AtomicFile.writeAtomically(store.frameFile(initialSession.sessionId, i), "ORIG_$i".toByteArray())
            }

            val shutter = FakeShutterPort(delayMs = 50L)
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = originalStartHeading,
                initialSession = initialSession,
                store = store,
                shutter = shutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher(),
                headingOffsetDeg = headingOffset
            )

            assertEquals(10, runner.snapshot.value.ui.capturedCount)
            assertEquals(plan.order[10], runner.snapshot.value.ui.guidedTargetId)

            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            var tMs = 100L
            for (idx in 10 until plan.order.size) {
                val targetId = plan.order[idx]
                val targetQ = ScriptedSweep.nodeOrientation(plan.nodes[targetId], effectiveHeading)
                while (runner.snapshot.value.ui.nodes[targetId].state != NodeState.CAPTURED) {
                    poseFeed.tryEmit(OrientationInput(tMs * ms, targetQ))
                    advanceTimeBy(20L)
                    runCurrent()
                    tMs += 20L
                }
            }

            assertEquals(18, shutter.requests.size)
            assertEquals((10 until 28).toList(), shutter.requests.map { it.frameId })

            val finishDeferred = CompletableDeferred<FinishOutcome>()
            childScope.launch { finishDeferred.complete(runner.finish(force = false)) }
            advanceUntilDone { finishDeferred.isCompleted }
            val finished = finishDeferred.await() as FinishOutcome.Finished
            assertEquals(SessionStatus.CAPTURED, finished.session.status)
            assertEquals(28, finished.session.frames.size)
            assertEquals((0 until 28).toList(), finished.session.frames.map { it.id })
            assertEquals(originalStartHeading, finished.session.capture?.startHeadingDeg ?: Double.NaN, 1e-6)
            assertEquals(headingOffset, finished.session.capture?.headingOffsetDeg ?: Double.NaN, 1e-6)
            // Original pre-existing frames 0..9 were never overwritten.
            assertEquals("ORIG_0", store.frameFile(initialSession.sessionId, 0).readText())
            assertTrue(store.frameFile(initialSession.sessionId, 27).isFile)

            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test10_lowStorageBeforeShotEmitsLowStorageAndDoesNotFireShutter() = runTest {
        val tempRoot = createTempDirectory("runner_t10_space").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))
            val shutter = FakeShutterPort(delayMs = 40L)
            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = shutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher(),
                hasSpaceForNextShot = { false }
            )

            val events = ArrayList<CaptureEvent>()
            val eventJob = childScope.launch { runner.events.collect { events.add(it) } }
            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            val q0 = ScriptedSweep.nodeOrientation(plan.nodes[plan.order.first()], 0.0)
            var tMs = 100L
            var guard = 0
            while (events.none { it is CaptureEvent.LowStorage } && guard++ < 150) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }

            assertTrue(events.contains(CaptureEvent.LowStorage))
            assertTrue("Shutter must NOT be called when space is below threshold", shutter.requests.isEmpty())
            assertEquals(CaptureHint.STORAGE_LOW, runner.snapshot.value.ui.hint)

            eventJob.cancel()
            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test11_hdrBracketCaptureUsesHoldStillHdrExtraCooldownAndUndoDeletesAllThreeFiles() = runTest {
        val tempRoot = createTempDirectory("runner_t11_hdr_undo").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))

            val bracketShutter = object : ShutterPort {
                override suspend fun takeStill(request: StillRequest): StillResult {
                    assertTrue(request.captureHdr)
                    val dir = request.destination.parentFile
                    val stem = request.destination.nameWithoutExtension
                    val m2File = java.io.File(dir, "${stem}_m2.jpg")
                    val p2File = java.io.File(dir, "${stem}_p2.jpg")
                    AtomicFile.writeAtomically(m2File, "M2".toByteArray())
                    AtomicFile.writeAtomically(request.destination, "Z0".toByteArray())
                    AtomicFile.writeAtomically(p2File, "P2".toByteArray())
                    delay(40L)
                    return StillResult(
                        relativeFile = request.relativeFile,
                        exposureTimeNs = 10_000_000L,
                        iso = 100,
                        focusDistanceDiopters = 0.0,
                        sensorTimestampNs = 400L * ms,
                        timestampsComparable = true,
                        exposureFiles = listOf("frames/${m2File.name}", "frames/${p2File.name}"),
                        burstStartNs = 390L * ms,
                        burstEndNs = 450L * ms
                    )
                }
            }

            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = bracketShutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher(),
                captureHdr = true
            )

            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            val n0 = plan.order[0]
            val q0 = ScriptedSweep.nodeOrientation(plan.nodes[n0], 0.0)
            var tMs = 100L
            // Advance through HOLD_MS (350 ms) until shutter fires and check HOLD_STILL_HDR hint.
            while (runner.snapshot.value.ui.phase != CapturePhase.CAPTURING && tMs < 2_000L) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }
            assertEquals(CapturePhase.CAPTURING, runner.snapshot.value.ui.phase)
            assertEquals(CaptureHint.HOLD_STILL_HDR, runner.snapshot.value.ui.hint)

            // Wait until shot finishes and enters COOLDOWN (with HDR_EXTRA_COOLDOWN_MS = 300).
            while (runner.snapshot.value.ui.capturedCount < 1) {
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }
            assertEquals(CapturePhase.COOLDOWN, runner.snapshot.value.ui.phase)

            // Verify all three bracket files and capture.hdr = true exist on disk.
            val dir = store.sessionDir(initial.sessionId)
            val m2File = java.io.File(dir, "frames/f000_m2.jpg")
            val z0File = java.io.File(dir, "frames/f000.jpg")
            val p2File = java.io.File(dir, "frames/f000_p2.jpg")
            assertTrue(m2File.isFile)
            assertTrue(z0File.isFile)
            assertTrue(p2File.isFile)
            val saved = store.read(initial.sessionId)!!
            assertTrue(saved.capture?.hdr == true)
            assertEquals(listOf("frames/f000_m2.jpg", "frames/f000_p2.jpg"), saved.frames[0].exposureFiles)

            // Verify extra cooldown holds longer than COOLDOWN_MS (600 ms) and leaves COOLDOWN after 900 ms.
            val shotDoneTs = tMs
            poseFeed.tryEmit(OrientationInput((shotDoneTs + CaptureTuning.COOLDOWN_MS + 100L) * ms, q0))
            runCurrent()
            assertEquals(CapturePhase.COOLDOWN, runner.snapshot.value.ui.phase)

            poseFeed.tryEmit(
                OrientationInput(
                    (shotDoneTs + CaptureTuning.COOLDOWN_MS + CaptureTuning.HDR_EXTRA_COOLDOWN_MS + 20L) * ms,
                    q0
                )
            )
            runCurrent()
            assertTrue(runner.snapshot.value.ui.phase != CapturePhase.COOLDOWN)

            // Undo removes all three bracket files and sets capture.hdr back to false.
            val undoDeferred = CompletableDeferred<Boolean>()
            childScope.launch { undoDeferred.complete(runner.undo()) }
            advanceUntilDone { undoDeferred.isCompleted }
            assertTrue(undoDeferred.await())
            assertFalse(m2File.exists())
            assertFalse(z0File.exists())
            assertFalse(p2File.exists())
            val afterUndo = store.read(initial.sessionId)!!
            assertTrue(afterUndo.frames.isEmpty())
            assertFalse(afterUndo.capture?.hdr == true)

            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun test12_hdrBurstFailureDeletesPartialFilesAndReturnsToReadyWithCaptureFailed() = runTest {
        val tempRoot = createTempDirectory("runner_t12_hdr_fail").toFile()
        try {
            val plan = testPlan()
            val store = FileSessionStore(tempRoot)
            val initial = store.create(newInitialSession(plan))

            val failingBurstShutter = object : ShutterPort {
                override suspend fun takeStill(request: StillRequest): StillResult {
                    val dir = request.destination.parentFile
                    val stem = request.destination.nameWithoutExtension
                    val m2File = java.io.File(dir, "${stem}_m2.jpg")
                    val p2File = java.io.File(dir, "${stem}_p2.jpg")
                    AtomicFile.writeAtomically(m2File, "M2".toByteArray())
                    AtomicFile.writeAtomically(request.destination, "Z0".toByteArray())
                    // Simulate rollback on burst failure (as Camera2Gateway deletes all 3 files before throwing).
                    m2File.delete()
                    request.destination.delete()
                    p2File.delete()
                    throw CaptureFailedException("HDR_BURST_FAILED_0")
                }
            }

            val childScope = childRunnerScope()
            val runner = CaptureRunner(
                scope = childScope,
                plan = plan,
                startHeadingDeg = 0.0,
                initialSession = initial,
                store = store,
                shutter = failingBurstShutter,
                exposureNs = { 10_000_000L },
                fxPx = 3080.0,
                nowMs = { testScheduler.currentTime },
                ioDispatcher = testDispatcher(),
                captureHdr = true
            )

            val events = ArrayList<CaptureEvent>()
            val eventJob = childScope.launch { runner.events.collect { events.add(it) } }
            val poseFeed = MutableSharedFlow<OrientationInput>(extraBufferCapacity = 64)
            runner.start(poseFeed)
            runCurrent()

            val q0 = ScriptedSweep.nodeOrientation(plan.nodes[plan.order[0]], 0.0)
            var tMs = 100L
            while (events.none { it is CaptureEvent.ShotFailed } && tMs < 2_000L) {
                poseFeed.tryEmit(OrientationInput(tMs * ms, q0))
                advanceTimeBy(20L)
                runCurrent()
                tMs += 20L
            }

            assertTrue(events.any { it is CaptureEvent.ShotFailed })
            assertEquals(CapturePhase.READY, runner.snapshot.value.ui.phase)
            assertEquals(CaptureHint.CAPTURE_FAILED, runner.snapshot.value.ui.hint)
            val framesDir = java.io.File(store.sessionDir(initial.sessionId), "frames")
            assertEquals(0, framesDir.listFiles()?.size ?: 0)
            assertFalse(store.read(initial.sessionId)!!.capture?.hdr == true)

            eventJob.cancel()
            runner.stop()
            childScope.cancel()
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
