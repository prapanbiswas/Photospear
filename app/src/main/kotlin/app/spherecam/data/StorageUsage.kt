package app.spherecam.data

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class StorageStats(
    val totalSessionBytes: Long = 0L,
    val stitchedRawBytes: Long = 0L,
    val stitchedSessionsWithRawCount: Int = 0
)

class StorageUsage(
    private val sessionsDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        sessionsDir = File(context.applicationContext.filesDir, SESSIONS_DIR_NAME),
        ioDispatcher = ioDispatcher
    )

    suspend fun measure(): StorageStats = withContext(ioDispatcher) {
        if (!sessionsDir.exists() || !sessionsDir.isDirectory) {
            return@withContext StorageStats()
        }
        val total = directorySize(sessionsDir)
        var stitchedRaw = 0L
        var sessionCount = 0

        val children = sessionsDir.listFiles().orEmpty()
        for (sessionDir in children) {
            if (!sessionDir.isDirectory) continue
            if (!isStitchedSession(sessionDir)) continue
            val framesDir = File(sessionDir, FRAMES_DIR_NAME)
            if (framesDir.exists() && framesDir.isDirectory) {
                val framesBytes = directorySize(framesDir)
                if (framesBytes > 0L) {
                    stitchedRaw += framesBytes
                    sessionCount++
                }
            }
        }
        StorageStats(
            totalSessionBytes = total,
            stitchedRawBytes = stitchedRaw,
            stitchedSessionsWithRawCount = sessionCount
        )
    }

    /**
     * Deletes raw capture frames inside sessions that already produced a final panorama.
     * Leaves unstitched sessions untouched and works safely when [sessionsDir] is missing or empty.
     */
    suspend fun deleteRawFramesOfStitchedSpheres(): StorageStats = withContext(ioDispatcher) {
        if (sessionsDir.exists() && sessionsDir.isDirectory) {
            val children = sessionsDir.listFiles().orEmpty()
            for (sessionDir in children) {
                if (!sessionDir.isDirectory) continue
                if (!isStitchedSession(sessionDir)) continue
                val framesDir = File(sessionDir, FRAMES_DIR_NAME)
                if (framesDir.exists()) {
                    framesDir.deleteRecursively()
                }
            }
        }
        measure()
    }

    private fun isStitchedSession(sessionDir: File): Boolean {
        val outputPano = File(sessionDir, OUTPUT_PANO_RELATIVE_PATH)
        return outputPano.isFile && outputPano.length() > 0L
    }

    private fun directorySize(root: File): Long {
        if (!root.exists()) return 0L
        if (root.isFile) return root.length()
        var sum = 0L
        root.walkTopDown()
            .filter { it.isFile }
            .forEach { file ->
                sum += file.length()
            }
        return sum
    }

    companion object {
        private const val SESSIONS_DIR_NAME = "sessions"
        private const val FRAMES_DIR_NAME = "frames"
        private const val OUTPUT_PANO_RELATIVE_PATH = "out/pano.jpg"
    }
}
