package app.spherecam.stitcher

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Maximum size per rolling log file (<= 1 MB x 2 files total = 2 MB ceiling per Prompt 23).
internal const val DEFAULT_LOG_MAX_BYTES = 1_000_000L
private const val ROTATED_LOG_SUFFIX = ".1"

// Log level constants aligned with CONTRACT `jni_api` (`0=DEBUG, 1=INFO, 2=WARN, 3=ERROR`).
private const val LEVEL_DEBUG = 0
private const val LEVEL_INFO = 1
private const val LEVEL_WARN = 2
private const val LEVEL_ERROR = 3

/**
 * Thread-safe rolling file logger writing `<filesDir>/logs/stitcher.log` with at most one
 * rotated archive (`stitcher.log.1`), bounded to `maxBytesPerFile` per file (1 MB x 2).
 */
class RollingStitchLogger(
    private val logFile: File,
    private val maxBytesPerFile: Long = DEFAULT_LOG_MAX_BYTES,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() }
) {

    private val timestampFormatter: DateTimeFormatter =
        DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

    @Synchronized
    fun log(level: Int, tag: String, message: String) {
        val cleanTag = tag.replace('\n', ' ').replace('\r', ' ').trim()
        val cleanMsg = message.replace('\n', ' ').replace('\r', ' ').trim()
        if (cleanMsg.isEmpty()) return

        val ts = timestampFormatter.format(Instant.ofEpochMilli(nowEpochMs()))
        val levelLabel = when (level) {
            LEVEL_DEBUG -> "DEBUG"
            LEVEL_INFO -> "INFO"
            LEVEL_WARN -> "WARN"
            LEVEL_ERROR -> "ERROR"
            else -> "INFO"
        }
        val line = "$ts [$levelLabel] $cleanTag: $cleanMsg\n"
        val lineBytes = line.toByteArray(StandardCharsets.UTF_8)

        runCatching {
            logFile.parentFile?.mkdirs()
            if (logFile.exists() && logFile.length() + lineBytes.size > maxBytesPerFile) {
                rotateLocked()
            }
            FileOutputStream(logFile, true).use { fos ->
                BufferedWriter(OutputStreamWriter(fos, StandardCharsets.UTF_8)).use { writer ->
                    writer.write(line)
                    writer.flush()
                }
            }
        }
    }

    @Synchronized
    fun logInfo(tag: String, message: String) = log(LEVEL_INFO, tag, message)

    @Synchronized
    fun logWarn(tag: String, message: String) = log(LEVEL_WARN, tag, message)

    @Synchronized
    fun logError(tag: String, message: String) = log(LEVEL_ERROR, tag, message)

    private fun rotateLocked() {
        val rotated = File(logFile.parentFile, "${logFile.name}$ROTATED_LOG_SUFFIX")
        if (rotated.exists()) {
            rotated.delete()
        }
        if (logFile.exists() && !logFile.renameTo(rotated)) {
            // Fallback copy/truncate if rename fails across filesystems.
            runCatching {
                logFile.copyTo(rotated, overwrite = true)
                FileOutputStream(logFile, false).close()
            }
        }
    }
}
