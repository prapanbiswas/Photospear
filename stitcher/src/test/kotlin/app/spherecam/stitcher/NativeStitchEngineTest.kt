package app.spherecam.stitcher

import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchExif
import app.spherecam.core.stitch.StitchRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class NativeStitchEngineTest {

    private fun sampleRequest(): StitchRequest = StitchRequest(
        schemaVersion = 1,
        sessionDir = "/data/user/0/app.spherecam/files/sessions/s1",
        outputJpegPath = "/data/user/0/app.spherecam/files/sessions/s1/out/pano.jpg",
        viewerProxyPath = "/data/user/0/app.spherecam/files/sessions/s1/out/pano_view.jpg",
        thumbPath = "/data/user/0/app.spherecam/files/sessions/s1/out/pano_thumb.jpg",
        reportPath = "/data/user/0/app.spherecam/files/sessions/s1/stitch_report.json",
        canvasWidth = 4096,
        jpegQuality = 95,
        featureType = "SIFT",
        memoryBudgetMb = 600,
        maxThreads = 4,
        degradeLevel = 0,
        hdrFusion = false,
        software = "SphereCam 1.0.0",
        exif = StitchExif(),
        poseHeadingDeg = null
    )

    @Test
    fun mapsNativeErrorCodesAndForwardsProgressAndLogs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capturedLogs = mutableListOf<Pair<Int, String>>()
        val capturedProgress = mutableListOf<Int>()

        val fakeBridge = object : NativeStitchBridge {
            override fun stitch(requestJson: String, listener: NativeProgressListener): Int {
                listener.onProgress(0, 50, 1, 2)
                listener.onLog(1, "pipeline not built yet")
                return StitchErrorCode.INTERNAL_ERROR.code
            }

            override fun cancel() = Unit
        }

        val engine = NativeStitchEngine(bridge = fakeBridge, computeDispatcher = dispatcher)
        val code = engine.run(
            request = sampleRequest(),
            listener = object : ProgressListener {
                override fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) {
                    capturedProgress += tenthsOfPercent
                }

                override fun onLog(level: Int, message: String) {
                    capturedLogs += level to message
                }
            },
            cancel = CancelSignal { false }
        )

        assertEquals(StitchErrorCode.INTERNAL_ERROR, code)
        assertEquals(listOf(50), capturedProgress)
        assertEquals(listOf(1 to "pipeline not built yet"), capturedLogs)
    }

    @Test
    fun forwardsCancelSignalWhenAlreadyCancelledBeforeRun() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val stitchCalled = AtomicBoolean(false)
        val fakeBridge = object : NativeStitchBridge {
            override fun stitch(requestJson: String, listener: NativeProgressListener): Int {
                stitchCalled.set(true)
                return StitchErrorCode.OK.code
            }

            override fun cancel() = Unit
        }

        val engine = NativeStitchEngine(bridge = fakeBridge, computeDispatcher = dispatcher)
        val code = engine.run(
            request = sampleRequest(),
            listener = object : ProgressListener {
                override fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) = Unit
                override fun onLog(level: Int, message: String) = Unit
            },
            cancel = CancelSignal { true }
        )

        assertEquals(StitchErrorCode.CANCELLED, code)
        assertTrue(!stitchCalled.get())
    }

    @Test
    fun runsNativeSelfTestOncePerFlagAndLogsResult() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val selfTestCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val onceFlag = AtomicBoolean(false)
        val logs = mutableListOf<Pair<Int, String>>()

        val fakeBridge = object : NativeStitchBridge {
            override fun stitch(requestJson: String, listener: NativeProgressListener): Int =
                StitchErrorCode.OK.code

            override fun cancel() = Unit

            override fun selfTest(): String {
                selfTestCalls.incrementAndGet()
                return "{\"ok\":true,\"pageSize\":16384}"
            }
        }

        val engine = NativeStitchEngine(
            bridge = fakeBridge,
            computeDispatcher = dispatcher,
            selfTestOnceFlag = onceFlag
        )
        val listener = object : ProgressListener {
            override fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) = Unit
            override fun onLog(level: Int, message: String) {
                logs += level to message
            }
        }

        assertEquals(StitchErrorCode.OK, engine.run(sampleRequest(), listener, CancelSignal { false }))
        assertEquals(StitchErrorCode.OK, engine.run(sampleRequest(), listener, CancelSignal { false }))

        assertEquals(1, selfTestCalls.get())
        assertTrue(logs.any { it.first == 1 && it.second.contains("pageSize") })
    }

    @Test
    fun handlesUnsatisfiedLinkErrorDuringSelfTestAndStitchGracefully() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val onceFlag = AtomicBoolean(false)
        val logs = mutableListOf<Pair<Int, String>>()

        val missingLibBridge = object : NativeStitchBridge {
            override fun stitch(requestJson: String, listener: NativeProgressListener): Int {
                throw UnsatisfiedLinkError("lib not loaded")
            }

            override fun cancel() = Unit

            override fun selfTest(): String {
                throw UnsatisfiedLinkError("selfTest missing")
            }
        }

        val engine = NativeStitchEngine(
            bridge = missingLibBridge,
            computeDispatcher = dispatcher,
            selfTestOnceFlag = onceFlag
        )
        val code = engine.run(
            request = sampleRequest(),
            listener = object : ProgressListener {
                override fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) = Unit
                override fun onLog(level: Int, message: String) {
                    logs += level to message
                }
            },
            cancel = CancelSignal { false }
        )

        assertEquals(StitchErrorCode.INTERNAL_ERROR, code)
        assertTrue(logs.any { it.first == 2 && it.second.contains("self-test failed") })
        assertTrue(logs.any { it.first == 2 && it.second.contains("unavailable") })
    }
}
