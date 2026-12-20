package app.spherecam.data

import android.os.StatFs
import app.spherecam.core.storage.StoragePlan
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Result of a preflight free-space check against [StoragePlan.requiredForCapture].
 */
data class StorageCheckResult(
    val freeBytes: Long,
    val requiredBytes: Long,
    val sufficient: Boolean
)

/**
 * Off-main-thread `StatFs` storage guard checking app-private `filesDir` free bytes before
 * starting a capture and before each individual still shot.
 */
class StorageGuard(
    private val filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val freeBytesProvider: () -> Long = {
        if (!filesDir.exists()) {
            filesDir.mkdirs()
        }
        StatFs(filesDir.absolutePath).availableBytes
    }
) {

    suspend fun availableBytes(): Long = withContext(ioDispatcher) {
        runCatching { freeBytesProvider() }.getOrDefault(0L)
    }

    suspend fun checkStart(
        plannedFrames: Int,
        imageWidth: Int,
        imageHeight: Int,
        hdr: Boolean = false
    ): StorageCheckResult = withContext(ioDispatcher) {
        val free = runCatching { freeBytesProvider() }.getOrDefault(0L)
        val needed = StoragePlan.requiredForCapture(plannedFrames, imageWidth, imageHeight, hdr)
        StorageCheckResult(
            freeBytes = free,
            requiredBytes = needed,
            sufficient = StoragePlan.hasEnoughToStart(free, plannedFrames, imageWidth, imageHeight, hdr)
        )
    }

    suspend fun hasEnoughForNextShot(hdr: Boolean = false): Boolean = withContext(ioDispatcher) {
        val free = runCatching { freeBytesProvider() }.getOrDefault(0L)
        StoragePlan.hasEnoughForNextShot(free, hdr)
    }
}
