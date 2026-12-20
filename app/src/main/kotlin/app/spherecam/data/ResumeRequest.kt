package app.spherecam.data

import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe one-shot holder passing an interrupted `sessionId` into
 * [app.spherecam.ui.capture.CaptureViewModel] across the parameterless `capture` navigation route.
 *
 * Callers (such as Home's "Unfinished capture" banner) invoke [set] immediately before navigating
 * to `Routes.CAPTURE`, or [clear] before starting a brand-new capture. [CaptureViewModel] calls
 * [consume] once during initialization so "Capture again" and subsequent launches never re-consume
 * a stale session id.
 */
class ResumeRequest {

    private val pendingSessionId = AtomicReference<String?>(null)

    fun set(sessionId: String) {
        pendingSessionId.set(sessionId)
    }

    fun consume(): String? = pendingSessionId.getAndSet(null)

    fun clear() {
        pendingSessionId.set(null)
    }
}
