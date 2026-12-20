package app.spherecam.data

import app.spherecam.core.session.AtomicFile
import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionStore
import app.spherecam.core.session.SessionSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private const val SESSION_JSON_FILE = "session.json"
private const val THUMB_CAPTURE_FILE = "thumb_capture.jpg"
private const val OUTPUT_THUMB_FILE = "out/pano_thumb.jpg"
private const val OUTPUT_PROXY_FILE = "out/pano_view.jpg"
private const val WORK_DIR_NAME = "work"

/**
 * Disk-backed [SessionLibrary] scanning `<sessionsRoot>/<sessionId>/session.json` with a
 * per-session `lastModified` cache so unchanged folders are not re-parsed on every refresh.
 */
class FileSessionLibrary(
    private val store: SessionStore,
    scope: CoroutineScope,
    private val sessionsRoot: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val logger: (String) -> Unit = {},
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() }
) : SessionLibrary {

    private data class CacheStamp(
        val jsonModified: Long,
        val tmpModified: Long,
        val prevModified: Long,
        val captureThumbModified: Long,
        val outThumbModified: Long,
        val outProxyModified: Long
    )

    private data class CachedEntry(
        val stamp: CacheStamp,
        val summary: SessionSummary
    )

    private val mutex = Mutex()
    private val cache = HashMap<String, CachedEntry>()

    @Volatile
    private var activeCaptureSessionId: String? = null

    private val _sessions = MutableStateFlow<List<SessionSummary>>(emptyList())
    override val sessions: StateFlow<List<SessionSummary>> = _sessions.asStateFlow()

    private val _unfinishedSessions = MutableStateFlow<List<SessionSummary>>(emptyList())
    override val unfinishedSessions: StateFlow<List<SessionSummary>> = _unfinishedSessions.asStateFlow()

    init {
        scope.launch(ioDispatcher) {
            refresh()
        }
    }

    override fun setActiveCaptureSession(sessionId: String?) {
        activeCaptureSessionId = sessionId
        publishDerived(_sessions.value)
    }

    override suspend fun refresh() = withContext(ioDispatcher) {
        mutex.withLock {
            refreshLocked()
        }
    }

    override suspend fun delete(ids: Set<String>) {
        if (ids.isEmpty()) return
        withContext(ioDispatcher) {
            mutex.withLock {
                for (id in ids) {
                    store.delete(id)
                    cache.remove(id)
                }
                val sorted = cache.values
                    .map { it.summary }
                    .sortedByDescending { it.createdAtEpochMs }
                _sessions.value = sorted
                publishDerived(sorted)
            }
        }
    }

    override suspend fun cleanupOrphanSessions(maxAgeMs: Long, minFrames: Int): Int =
        withContext(ioDispatcher) {
            mutex.withLock {
                refreshLocked()
                val now = nowEpochMs()
                val activeId = activeCaptureSessionId
                val orphans = _sessions.value.filter { summary ->
                    summary.status == SessionStatus.CAPTURING &&
                        summary.sessionId != activeId &&
                        summary.frameCount < minFrames &&
                        (now - summary.createdAtEpochMs) > maxAgeMs
                }
                if (orphans.isEmpty()) {
                    return@withContext 0
                }
                for (orphan in orphans) {
                    store.delete(orphan.sessionId)
                    cache.remove(orphan.sessionId)
                }
                val sorted = cache.values
                    .map { it.summary }
                    .sortedByDescending { it.createdAtEpochMs }
                _sessions.value = sorted
                publishDerived(sorted)
                orphans.size
            }
        }

    override suspend fun cleanupExpiredFailedWork(maxAgeMs: Long): Int =
        withContext(ioDispatcher) {
            mutex.withLock {
                if (!sessionsRoot.exists() || !sessionsRoot.isDirectory) {
                    return@withContext 0
                }
                val now = nowEpochMs()
                var cleanedCount = 0
                val subdirs = sessionsRoot.listFiles().orEmpty().filter { it.isDirectory }
                for (dir in subdirs) {
                    val workDir = File(dir, WORK_DIR_NAME)
                    if (!workDir.exists() || !workDir.isDirectory) continue
                    val session = runCatching { store.read(dir.name) }.getOrNull() ?: continue
                    if (session.status != SessionStatus.FAILED) continue
                    val jsonMod = File(dir, SESSION_JSON_FILE).lastModified()
                    val latestMod = maxOf(dir.lastModified(), jsonMod, workDir.lastModified())
                    if (latestMod > 0L && (now - latestMod) > maxAgeMs) {
                        if (workDir.deleteRecursively()) {
                            cleanedCount++
                        }
                    }
                }
                cleanedCount
            }
        }

    private fun refreshLocked() {
        if (!sessionsRoot.exists() || !sessionsRoot.isDirectory) {
            cache.clear()
            _sessions.value = emptyList()
            _unfinishedSessions.value = emptyList()
            return
        }

        val subdirs = sessionsRoot.listFiles().orEmpty().filter { it.isDirectory }
        val seenIds = HashSet<String>(subdirs.size)
        val updatedList = ArrayList<SessionSummary>(subdirs.size)

        for (dir in subdirs) {
            val id = dir.name
            val stamp = stampFor(dir)
            val cached = cache[id]
            if (cached != null && cached.stamp == stamp) {
                seenIds.add(id)
                updatedList.add(cached.summary)
                continue
            }

            val summary = readSummary(dir, id)
            if (summary != null) {
                cache[id] = CachedEntry(stamp = stamp, summary = summary)
                seenIds.add(id)
                updatedList.add(summary)
            }
        }

        cache.keys.retainAll(seenIds)
        val sorted = updatedList.sortedByDescending { it.createdAtEpochMs }
        _sessions.value = sorted
        publishDerived(sorted)
    }

    private fun publishDerived(allSessions: List<SessionSummary>) {
        val activeId = activeCaptureSessionId
        _unfinishedSessions.value = allSessions.filter { summary ->
            summary.status == SessionStatus.CAPTURING && summary.sessionId != activeId
        }
    }

    private fun readSummary(dir: File, id: String): SessionSummary? {
        val jsonFile = File(dir, SESSION_JSON_FILE)
        val hasCandidate = jsonFile.exists() ||
            AtomicFile.tmpFileFor(jsonFile).exists() ||
            AtomicFile.prevFileFor(jsonFile).exists()
        if (!hasCandidate) return null

        val fileStore = store as? FileSessionStore
        val session = try {
            store.read(id)
        } catch (t: Throwable) {
            logger("Failed reading session '$id': ${t.message}")
            null
        }
        if (session == null) {
            logger("Skipping unreadable session '$id'")
            return null
        }

        return if (fileStore != null) {
            fileStore.toSummary(session, dir)
        } else {
            // Generic SessionStore fallback when a custom test double is injected.
            FileSessionStore(sessionsRoot, logger).toSummary(session, dir)
        }
    }

    private fun stampFor(dir: File): CacheStamp {
        val jsonFile = File(dir, SESSION_JSON_FILE)
        return CacheStamp(
            jsonModified = jsonFile.lastModified(),
            tmpModified = AtomicFile.tmpFileFor(jsonFile).lastModified(),
            prevModified = AtomicFile.prevFileFor(jsonFile).lastModified(),
            captureThumbModified = File(dir, THUMB_CAPTURE_FILE).lastModified(),
            outThumbModified = File(dir, OUTPUT_THUMB_FILE).lastModified(),
            outProxyModified = File(dir, OUTPUT_PROXY_FILE).lastModified()
        )
    }
}
