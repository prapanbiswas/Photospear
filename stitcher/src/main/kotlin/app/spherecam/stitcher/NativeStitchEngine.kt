package app.spherecam.stitcher

import app.spherecam.core.stitch.StitchErrorCode
import app.spherecam.core.stitch.StitchJson
import app.spherecam.core.stitch.StitchRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// Polling cadence to forward CancelSignal to NativeStitcher.nativeCancel() well within 100 ms (CONTRACT jni_api).
private const val CANCEL_POLL_INTERVAL_MS = 50L

// Threshold (ms) after cancel at which NativeStitchEngine logs a slow-cancel warning (Prompt 23).
private const val CANCEL_WARN_THRESHOLD_MS = 3_000L

// Log severity levels matching CONTRACT `jni_api` (`1=INFO`, `2=WARN`).
private const val LOG_INFO = 1
private const val LOG_WARN = 2

// Max characters of nativeSelfTest() output recorded in the rolling stitcher log.
private const val SELF_TEST_LOG_MAX_CHARS = 512

interface NativeStitchBridge {
    fun stitch(requestJson: String, listener: NativeProgressListener): Int
    fun cancel()
    fun selfTest(): String = ""
}

object JniNativeStitchBridge : NativeStitchBridge {
    override fun stitch(requestJson: String, listener: NativeProgressListener): Int =
        NativeStitcher.nativeStitch(requestJson, listener)

    override fun cancel() {
        NativeStitcher.nativeCancel()
    }

    override fun selfTest(): String = NativeStitcher.nativeSelfTest()
}

/**
 * [StitchEngine] backed by `libspherecam_stitcher.so`. Executes native stitching on a
 * dedicated single-thread dispatcher so the service main thread never blocks, bridges
 * rate-limited progress and logs, runs a once-per-process release-safe self-test, and
 * monitors cancel latency.
 */
class NativeStitchEngine(
    private val bridge: NativeStitchBridge = JniNativeStitchBridge,
    private val computeDispatcher: CoroutineDispatcher = defaultSingleThreadDispatcher,
    private val monitorDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val selfTestOnceFlag: AtomicBoolean = processSelfTestDone
) : StitchEngine {

    override suspend fun run(
        request: StitchRequest,
        listener: ProgressListener,
        cancel: CancelSignal
    ): StitchErrorCode {
        if (cancel.isCancelled()) {
            return StitchErrorCode.CANCELLED
        }

        val requestJson = StitchJson.encodeRequest(request)
        val nativeListener = object : NativeProgressListener {
            override fun onProgress(stageId: Int, tenthsOfPercent: Int, current: Int, total: Int) {
                listener.onProgress(stageId, tenthsOfPercent, current, total)
            }

            override fun onLog(level: Int, message: String) {
                listener.onLog(level, message)
            }
        }

        return coroutineScope {
            val monitorJob = launch(monitorDispatcher) {
                var cancelSentAtMs = -1L
                var slowWarnLogged = false
                while (isActive) {
                    if (cancel.isCancelled()) {
                        if (cancelSentAtMs < 0L) {
                            cancelSentAtMs = nowMs()
                            runCatching { bridge.cancel() }
                        } else if (!slowWarnLogged && (nowMs() - cancelSentAtMs) > CANCEL_WARN_THRESHOLD_MS) {
                            slowWarnLogged = true
                            listener.onLog(
                                LOG_WARN,
                                "Native cancel exceeded ${CANCEL_WARN_THRESHOLD_MS} ms wait window"
                            )
                        }
                    }
                    delay(CANCEL_POLL_INTERVAL_MS)
                }
            }

            try {
                val rawCode = withContext(computeDispatcher) {
                    runSelfTestOnce(listener)
                    try {
                        bridge.stitch(requestJson, nativeListener)
                    } catch (err: UnsatisfiedLinkError) {
                        listener.onLog(
                            LOG_WARN,
                            "Native stitcher library unavailable (${err.message ?: "UnsatisfiedLinkError"}). " +
                                "Build it with scripts/fetch_third_party.sh and scripts/build_opencv_android.sh."
                        )
                        StitchErrorCode.INTERNAL_ERROR.code
                    }
                }
                if (cancel.isCancelled() && rawCode == StitchErrorCode.OK.code) {
                    StitchErrorCode.CANCELLED
                } else {
                    StitchErrorCode.fromCode(rawCode)
                }
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    runCatching { bridge.cancel() }
                }
                throw ce
            } finally {
                monitorJob.cancel()
            }
        }
    }

    private fun runSelfTestOnce(listener: ProgressListener) {
        if (!selfTestOnceFlag.compareAndSet(false, true)) {
            return
        }
        try {
            val result = bridge.selfTest().trim()
            if (result.isNotEmpty()) {
                val truncated = if (result.length > SELF_TEST_LOG_MAX_CHARS) {
                    result.take(SELF_TEST_LOG_MAX_CHARS) + "..."
                } else {
                    result
                }
                listener.onLog(LOG_INFO, "Native self-test OK: $truncated")
            }
        } catch (err: UnsatisfiedLinkError) {
            listener.onLog(
                LOG_WARN,
                "Native self-test failed (UnsatisfiedLinkError): ${err.message ?: "unavailable"}"
            )
        } catch (err: Throwable) {
            listener.onLog(
                LOG_WARN,
                "Native self-test failed (${err.javaClass.simpleName}): ${err.message ?: "unknown error"}"
            )
        }
    }

    private companion object {
        // Guards the release-safe nativeSelfTest() check so it executes once per :stitcher process.
        val processSelfTestDone = AtomicBoolean(false)

        // Dedicated single-thread daemon executor keeping all native OpenCV/JNI stitch calls off service main/IO threads.
        val defaultSingleThreadDispatcher: CoroutineDispatcher by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "spherecam-native-stitch").apply {
                    isDaemon = true
                }
            }.asCoroutineDispatcher()
        }
    }
}
