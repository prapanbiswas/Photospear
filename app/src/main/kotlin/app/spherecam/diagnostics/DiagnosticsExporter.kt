package app.spherecam.diagnostics

import android.app.ActivityManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import app.spherecam.BuildConfig
import app.spherecam.core.diagnostics.DiagnosticsSanitizer
import app.spherecam.core.session.SessionStore
import app.spherecam.data.SettingsRepository
import app.spherecam.stitcher.ServiceIpc
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val MAX_INCLUDED_SESSIONS = 3
private const val SHARE_CACHE_DIR = "share"
private const val DIAGNOSTICS_ZIP_PREFIX = "spherecam_diagnostics_"
private const val MIME_ZIP = "application/zip"
private const val DEVICE_INFO_ENTRY = "device.txt"

data class DiagnosticsPreview(
    val logFileNames: List<String>,
    val reportSessionIds: List<String>,
    val sessionJsonIds: List<String>,
    val includesDeviceInfo: Boolean = true
)

/**
 * Collects rolling stitcher logs, the latest 3 `stitch_report.json` files, the latest 3 sanitized
 * `session.json` files, and `device.txt` into `cache/share/` for `FileProvider` sharing.
 */
class DiagnosticsExporter(
    private val appContext: Context,
    private val sessionStore: SessionStore,
    private val settingsRepository: SettingsRepository,
    private val ioDispatcher: CoroutineDispatcher
) {

    suspend fun previewContents(): DiagnosticsPreview = withContext(ioDispatcher) {
        val logs = collectLogFiles().map { it.name }
        val sessions = collectRecentSessions()
        val reportIds = sessions.filter { it.reportFile.isFile }.take(MAX_INCLUDED_SESSIONS).map { it.sessionId }
        val sessionIds = sessions.filter { it.sessionFile.isFile }.take(MAX_INCLUDED_SESSIONS).map { it.sessionId }
        DiagnosticsPreview(
            logFileNames = logs,
            reportSessionIds = reportIds,
            sessionJsonIds = sessionIds,
            includesDeviceInfo = true
        )
    }

    suspend fun createShareIntent(chooserTitle: String): Intent = withContext(ioDispatcher) {
        val shareDir = File(appContext.cacheDir, SHARE_CACHE_DIR).apply {
            if (!exists()) mkdirs()
        }
        // Clean older diagnostics zips so cache/share stays small.
        shareDir.listFiles { _, name ->
            name.startsWith(DIAGNOSTICS_ZIP_PREFIX) && name.endsWith(".zip")
        }?.forEach { old ->
            runCatching { old.delete() }
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val finalZip = File(shareDir, "$DIAGNOSTICS_ZIP_PREFIX$timestamp.zip")
        val tempZip = File(shareDir, "$DIAGNOSTICS_ZIP_PREFIX$timestamp.zip.tmp")

        val logs = collectLogFiles()
        val recentSessions = collectRecentSessions()
        val reportEntries = recentSessions.filter { it.reportFile.isFile }.take(MAX_INCLUDED_SESSIONS)
        val sessionEntries = recentSessions.filter { it.sessionFile.isFile }.take(MAX_INCLUDED_SESSIONS)
        val stitchOnlyCharging = runCatching {
            settingsRepository.settings.first().stitchOnlyCharging
        }.getOrDefault(false)
        val deviceText = buildDeviceInfoText(stitchOnlyCharging)

        ZipOutputStream(BufferedOutputStream(FileOutputStream(tempZip))).use { zip ->
            writeEntry(zip, DEVICE_INFO_ENTRY, deviceText.toByteArray(StandardCharsets.UTF_8))

            logs.forEach { logFile ->
                runCatching { logFile.readBytes() }.getOrNull()?.let { bytes ->
                    writeEntry(zip, "logs/${logFile.name}", bytes)
                }
            }

            reportEntries.forEach { entry ->
                runCatching { entry.reportFile.readBytes() }.getOrNull()?.let { bytes ->
                    writeEntry(zip, "sessions/${entry.sessionId}/stitch_report.json", bytes)
                }
            }

            sessionEntries.forEach { entry ->
                runCatching { entry.sessionFile.readText(StandardCharsets.UTF_8) }.getOrNull()?.let { raw ->
                    val sanitized = DiagnosticsSanitizer.sanitizeSessionJson(raw)
                    writeEntry(
                        zip,
                        "sessions/${entry.sessionId}/session.json",
                        sanitized.toByteArray(StandardCharsets.UTF_8)
                    )
                }
            }
        }

        if (finalZip.exists()) {
            finalZip.delete()
        }
        if (!tempZip.renameTo(finalZip)) {
            throw IOException("Failed to create diagnostics zip at ${finalZip.absolutePath}")
        }

        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            finalZip
        )
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = MIME_ZIP
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "SphereCam Diagnostics ($timestamp)")
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Intent.createChooser(sendIntent, chooserTitle)
    }

    private fun collectLogFiles(): List<File> {
        val logsDir = File(appContext.filesDir, ServiceIpc.LOGS_DIR_NAME)
        if (!logsDir.isDirectory) return emptyList()
        return logsDir.listFiles { file ->
            file.isFile && file.name.startsWith(ServiceIpc.LOG_FILE_NAME)
        }?.sortedBy { it.name }.orEmpty()
    }

    private data class SessionCandidate(
        val sessionId: String,
        val sortTimestamp: Long,
        val sessionFile: File,
        val reportFile: File
    )

    private fun collectRecentSessions(): List<SessionCandidate> {
        val sessionsDir = File(appContext.filesDir, ServiceIpc.SESSIONS_DIR_NAME)
        if (!sessionsDir.isDirectory) return emptyList()
        val summariesById = runCatching {
            sessionStore.list().associateBy { it.sessionId }
        }.getOrDefault(emptyMap())

        val dirs = sessionsDir.listFiles { f -> f.isDirectory }.orEmpty()
        return dirs.mapNotNull { dir ->
            val sessionJson = File(dir, "session.json")
            val reportJson = File(dir, "stitch_report.json")
            if (!sessionJson.isFile && !reportJson.isFile) return@mapNotNull null
            val sortTs = summariesById[dir.name]?.createdAtEpochMs
                ?: maxOf(sessionJson.lastModified(), reportJson.lastModified())
            SessionCandidate(
                sessionId = dir.name,
                sortTimestamp = sortTs,
                sessionFile = sessionJson,
                reportFile = reportJson
            )
        }.sortedByDescending { it.sortTimestamp }
    }

    private fun buildDeviceInfoText(stitchOnlyCharging: Boolean): String {
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memInfo)

        val pageSizeBytes = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(-1L)
        val freeBytes = runCatching { StatFs(appContext.filesDir.absolutePath).availableBytes }.getOrDefault(-1L)
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            runCatching { pm?.currentThermalStatus?.toString() ?: "unknown" }.getOrDefault("unknown")
        } else {
            "unsupported (<API 29)"
        }

        return buildString {
            appendLine("SphereCam Diagnostics")
            appendLine("appVersion=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("buildType=${BuildConfig.BUILD_TYPE}")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android=${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("abis=${Build.SUPPORTED_ABIS.joinToString(",")}")
            appendLine("totalRamBytes=${memInfo.totalMem}")
            appendLine("availRamBytes=${memInfo.availMem}")
            appendLine("pageSizeBytes=$pageSizeBytes")
            appendLine("freeInternalBytes=$freeBytes")
            appendLine("thermalStatus=$thermalStatus")
            appendLine("stitchOnlyCharging=$stitchOnlyCharging")
        }
    }

    private fun writeEntry(zip: ZipOutputStream, entryName: String, data: ByteArray) {
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(data)
        zip.closeEntry()
    }
}
