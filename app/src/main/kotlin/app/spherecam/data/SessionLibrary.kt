package app.spherecam.data

import app.spherecam.core.session.SessionSummary
import kotlinx.coroutines.flow.StateFlow

// Seven days in milliseconds for pruning abandoned CAPTURING sessions (Prompt 12 requirement 2).
const val ORPHAN_CAPTURE_MAX_AGE_MS: Long = 7L * 24L * 60L * 60L * 1000L

// Minimum frame count to spare an old CAPTURING session from automatic orphan cleanup.
const val ORPHAN_CAPTURE_MIN_FRAMES: Int = 3

// Seven days in milliseconds for pruning old FAILED sessions' intermediate work/ directories (Prompt 23).
const val FAILED_WORK_MAX_AGE_MS: Long = 7L * 24L * 60L * 60L * 1000L

interface SessionLibrary {
    val sessions: StateFlow<List<SessionSummary>>
    val unfinishedSessions: StateFlow<List<SessionSummary>>
    fun setActiveCaptureSession(sessionId: String?)
    suspend fun refresh()
    suspend fun delete(ids: Set<String>)
    suspend fun cleanupOrphanSessions(
        maxAgeMs: Long = ORPHAN_CAPTURE_MAX_AGE_MS,
        minFrames: Int = ORPHAN_CAPTURE_MIN_FRAMES
    ): Int
    suspend fun cleanupExpiredFailedWork(
        maxAgeMs: Long = FAILED_WORK_MAX_AGE_MS
    ): Int = 0
}
