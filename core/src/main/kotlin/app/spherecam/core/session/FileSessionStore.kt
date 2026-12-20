package app.spherecam.core.session

import java.io.File
import java.util.Locale

private const val SESSION_JSON_FILE = "session.json"
private const val FRAMES_DIR_NAME = "frames"
private const val THUMB_CAPTURE_FILE = "thumb_capture.jpg"

// Progress tenths scale matching SessionSummary (1000 == 100.0%).
private const val PROGRESS_TENTHS_COMPLETE = 1000
private const val PROGRESS_TENTHS_ZERO = 0

/**
 * Directory-backed [SessionStore] storing each session under `<root>/<sessionId>/session.json`
 * with atomic writes and `.tmp` / `.prev` crash recovery.
 */
class FileSessionStore(
    private val root: File,
    private val logger: (String) -> Unit = {}
) : SessionStore {

    override fun create(initial: SessionFile): SessionFile {
        val dir = sessionDir(initial.sessionId)
        val framesDir = File(dir, FRAMES_DIR_NAME)
        if (!framesDir.exists() && !framesDir.mkdirs()) {
            throw IllegalStateException("Failed to create frames directory: ${framesDir.absolutePath}")
        }
        write(initial)
        return initial
    }

    override fun read(id: String): SessionFile? {
        val jsonFile = sessionJsonFile(id)
        return AtomicFile.readParsedWithRecovery(jsonFile) { bytes ->
            SessionJson.decode(bytes)
        }
    }

    override fun write(session: SessionFile) {
        val jsonFile = sessionJsonFile(session.sessionId)
        val bytes = SessionJson.encode(session)
        AtomicFile.writeAtomically(jsonFile, bytes)
    }

    override fun list(): List<SessionSummary> {
        if (!root.exists() || !root.isDirectory) return emptyList()
        val directories = root.listFiles().orEmpty().filter { it.isDirectory }
        val summaries = ArrayList<SessionSummary>(directories.size)
        for (dir in directories) {
            val jsonFile = File(dir, SESSION_JSON_FILE)
            val hasCandidate = jsonFile.exists() ||
                AtomicFile.tmpFileFor(jsonFile).exists() ||
                AtomicFile.prevFileFor(jsonFile).exists()
            if (!hasCandidate) continue

            val session = try {
                readOrThrow(jsonFile)
            } catch (t: Throwable) {
                logger("Skipping unreadable session '${dir.name}': ${t.message ?: t::class.simpleName}")
                continue
            }
            summaries.add(toSummary(session, dir))
        }
        return summaries.sortedByDescending { it.createdAtEpochMs }
    }

    override fun delete(id: String): Boolean {
        val dir = sessionDir(id)
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }

    override fun sessionDir(id: String): File {
        validateSessionId(id)
        return File(root, id)
    }

    override fun frameFile(id: String, frameId: Int): File {
        require(frameId >= 0) { "frameId must be >= 0, was $frameId" }
        val fileName = String.format(Locale.US, "f%03d.jpg", frameId)
        return File(File(sessionDir(id), FRAMES_DIR_NAME), fileName)
    }

    fun sessionJsonFile(id: String): File = File(sessionDir(id), SESSION_JSON_FILE)

    fun toSummary(session: SessionFile, dir: File = sessionDir(session.sessionId)): SessionSummary {
        val thumbPath = resolveExistingRelative(dir, session.output?.thumb)
            ?: resolveExistingRelative(dir, THUMB_CAPTURE_FILE)
        val viewerProxyPath = resolveExistingRelative(dir, session.output?.viewerProxy)
        val progress = if (session.status == SessionStatus.DONE) {
            PROGRESS_TENTHS_COMPLETE
        } else {
            PROGRESS_TENTHS_ZERO
        }
        return SessionSummary(
            sessionId = session.sessionId,
            createdAtEpochMs = session.createdAtEpochMs,
            status = session.status,
            frameCount = session.frames.size,
            plannedFrameCount = session.capture?.plannedFrameCount,
            outputWidth = session.output?.width,
            outputHeight = session.output?.height,
            thumbPath = thumbPath,
            viewerProxyPath = viewerProxyPath,
            progressTenths = progress,
            mediaUri = session.output?.mediaUri,
            preset = session.output?.preset
        )
    }

    private fun readOrThrow(jsonFile: File): SessionFile {
        val candidates = listOf(
            jsonFile,
            AtomicFile.tmpFileFor(jsonFile),
            AtomicFile.prevFileFor(jsonFile)
        )
        var lastError: Throwable? = null
        for (candidate in candidates) {
            if (!candidate.exists() || !candidate.isFile) continue
            try {
                return SessionJson.decode(candidate.readBytes())
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("No readable session file at ${jsonFile.absolutePath}")
    }

    private fun resolveExistingRelative(sessionDir: File, relativePath: String?): String? {
        if (relativePath.isNullOrBlank()) return null
        val target = File(sessionDir, relativePath)
        val rootCanonical = runCatching { sessionDir.canonicalPath }.getOrNull() ?: return null
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!targetCanonical.startsWith("$rootCanonical${File.separator}")) return null
        return if (target.isFile && target.length() > 0L) targetCanonical else null
    }

    private fun validateSessionId(id: String) {
        require(id.isNotBlank()) { "sessionId must not be blank" }
        require(!id.contains('/') && !id.contains('\\') && id != "." && id != ".." && !id.contains("..")) {
            "Unsafe sessionId: $id"
        }
    }
}
