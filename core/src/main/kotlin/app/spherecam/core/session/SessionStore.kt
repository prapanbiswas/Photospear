package app.spherecam.core.session

import java.io.File

/**
 * Persistent storage boundary for photo sphere capture sessions and their frame files.
 */
interface SessionStore {
    fun create(initial: SessionFile): SessionFile
    fun read(id: String): SessionFile?
    fun write(session: SessionFile)
    fun list(): List<SessionSummary>
    fun delete(id: String): Boolean
    fun sessionDir(id: String): File
    fun frameFile(id: String, frameId: Int): File
}
