package app.spherecam.data

import android.annotation.SuppressLint
import android.app.RecoverableSecurityException
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import app.spherecam.core.session.SessionStatus
import app.spherecam.core.session.SessionStore
import app.spherecam.core.xmp.GpanoXmp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG_EXPORTER = "MediaStoreExporter"
private const val OUTPUT_PANO_REL = "out/pano.jpg"
private const val OUTPUT_PROXY_REL = "out/pano_view.jpg"
private const val FRAMES_DIR_NAME = "frames"
private const val WORK_DIR_NAME = "work"
private const val STREAM_BUFFER_BYTES = 256 * 1024 // 256 KB streaming buffer per CONTRACT/Prompt 14.
private const val XMP_VERIFY_PREFIX_BYTES = 64 * 1024 // First 64 KB check per Requirement 2.
private const val MIME_IMAGE_JPEG = "image/jpeg"
private const val SPHERECAM_RELATIVE_DIR = "SphereCam"

sealed interface ExportOutcome {
    data class Exported(val mediaUri: String, val gpanoValid: Boolean) : ExportOutcome
    data class AlreadyExported(val mediaUri: String) : ExportOutcome
    data object SkippedBelowApi29 : ExportOutcome
    data object NotReady : ExportOutcome
    data class Failed(val reason: String) : ExportOutcome
}

sealed interface MediaStoreDeleteResult {
    data object Done : MediaStoreDeleteResult
    data class NeedsIntentSender(
        val intentSender: IntentSender,
        val remainingUris: List<String> = emptyList()
    ) : MediaStoreDeleteResult
    data class Error(val message: String) : MediaStoreDeleteResult
}

/**
 * Streams finished equirectangular JPEGs (`out/pano.jpg`) into public `Pictures/SphereCam`
 * via Scoped Storage (`IS_PENDING=1 -> 0`) on API 29+, verifies GPano XMP in the first 64 KB,
 * cleans up raw frames when `keepRawFrames == false`, and handles user-consented MediaStore deletes.
 */
class MediaStoreExporter(
    private val appContext: Context,
    private val sessionStore: SessionStore,
    private val sessionLibrary: SessionLibrary,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val apiLevel: Int = Build.VERSION.SDK_INT
) {

    private val exportMutex = Mutex()

    suspend fun exportIfNeeded(
        sessionId: String,
        forceReplaceExisting: Boolean = false
    ): ExportOutcome = withContext(ioDispatcher) {
        exportMutex.withLock {
            exportLocked(sessionId = sessionId, forceReplaceExisting = forceReplaceExisting)
        }
    }

    suspend fun exportToDocumentUri(
        sessionId: String,
        targetUri: Uri
    ): Result<Boolean> = withContext(ioDispatcher) {
        runCatching {
            val session = sessionStore.read(sessionId)
                ?: throw IOException("Session $sessionId not found")
            val sessionDir = sessionStore.sessionDir(sessionId)
            val sourceFile = File(sessionDir, OUTPUT_PANO_REL).takeIf { it.isFile && it.length() > 0L }
                ?: File(sessionDir, OUTPUT_PROXY_REL).takeIf { it.isFile && it.length() > 0L }
                ?: throw IOException("No stitched JPEG available for $sessionId")

            val resolver = appContext.contentResolver
            resolver.openOutputStream(targetUri, "w")?.use { output ->
                FileInputStream(sourceFile).use { input ->
                    copyWithBuffer(input, output)
                }
                output.flush()
            } ?: throw IOException("Could not open destination stream")

            val gpanoValid = verifyExportedGpanoXmp(targetUri)
            if (!gpanoValid) {
                Log.w(TAG_EXPORTER, "GPano XMP verification failed on document export: $targetUri")
            }

            if (session.status == SessionStatus.DONE) {
                val latest = sessionStore.read(sessionId)
                if (latest != null && latest.status == SessionStatus.DONE) {
                    val updated = latest.copy(
                        output = latest.output?.copy(mediaUri = targetUri.toString())
                    )
                    sessionStore.write(updated)
                    if (updated.capture?.keepRawFrames == false) {
                        deleteRawCaptureArtifacts(sessionDir)
                    }
                    sessionLibrary.refresh()
                }
            }
            gpanoValid
        }
    }

    @SuppressLint("NewApi")
    suspend fun requestDeleteUris(uris: List<String>): MediaStoreDeleteResult = withContext(ioDispatcher) {
        val resolver = appContext.contentResolver
        val existingUris = uris.mapNotNull { raw ->
            runCatching { Uri.parse(raw) }.getOrNull()
        }.filter { uri ->
            uri.scheme == "content" && uriResolvable(uri)
        }

        if (existingUris.isEmpty()) {
            return@withContext MediaStoreDeleteResult.Done
        }

        if (apiLevel >= Build.VERSION_CODES.R) {
            val pendingIntent = runCatching {
                MediaStore.createDeleteRequest(resolver, existingUris)
            }.getOrElse { err ->
                return@withContext MediaStoreDeleteResult.Error(
                    err.message ?: "Failed to create MediaStore delete request"
                )
            }
            return@withContext MediaStoreDeleteResult.NeedsIntentSender(
                intentSender = pendingIntent.intentSender
            )
        }

        for ((index, uri) in existingUris.withIndex()) {
            try {
                resolver.delete(uri, null, null)
            } catch (sec: SecurityException) {
                if (apiLevel >= Build.VERSION_CODES.Q && sec is RecoverableSecurityException) {
                    return@withContext MediaStoreDeleteResult.NeedsIntentSender(
                        intentSender = sec.userAction.actionIntent.intentSender,
                        remainingUris = existingUris.drop(index).map { it.toString() }
                    )
                }
                return@withContext MediaStoreDeleteResult.Error(
                    sec.message ?: "Permission denied deleting MediaStore entry"
                )
            } catch (err: Throwable) {
                return@withContext MediaStoreDeleteResult.Error(
                    err.message ?: "Failed deleting MediaStore entry"
                )
            }
        }
        MediaStoreDeleteResult.Done
    }

    private suspend fun exportLocked(
        sessionId: String,
        forceReplaceExisting: Boolean
    ): ExportOutcome {
        val session = sessionStore.read(sessionId) ?: return ExportOutcome.NotReady
        // Pitfall guard: never touch session.json until the job is DONE.
        if (session.status != SessionStatus.DONE) {
            return ExportOutcome.NotReady
        }

        val sessionDir = sessionStore.sessionDir(sessionId)
        val panoFile = File(sessionDir, OUTPUT_PANO_REL)
        if (!panoFile.isFile || panoFile.length() <= 0L) {
            return ExportOutcome.Failed("Missing $OUTPUT_PANO_REL")
        }

        val existingUriStr = session.output?.mediaUri
        if (!forceReplaceExisting && !existingUriStr.isNullOrBlank()) {
            val parsed = runCatching { Uri.parse(existingUriStr) }.getOrNull()
            if (parsed != null && uriResolvable(parsed)) {
                if (session.capture?.keepRawFrames == false) {
                    deleteRawCaptureArtifacts(sessionDir)
                    sessionLibrary.refresh()
                }
                return ExportOutcome.AlreadyExported(existingUriStr)
            }
        }

        if (apiLevel < Build.VERSION_CODES.Q) {
            // API 26-28: Scoped storage unavailable and WRITE_EXTERNAL_STORAGE is never requested.
            // User can save via ACTION_CREATE_DOCUMENT or Share in the viewer.
            return ExportOutcome.SkippedBelowApi29
        }

        val timestampMs = session.output?.stitchedAtEpochMs ?: System.currentTimeMillis()
        val displayName = buildDisplayName(timestampMs)

        val exportedUri: Uri = try {
            val replaced = if (forceReplaceExisting && !existingUriStr.isNullOrBlank()) {
                val existingUri = runCatching { Uri.parse(existingUriStr) }.getOrNull()
                if (existingUri != null && uriResolvable(existingUri)) {
                    tryReplaceExistingEntry(existingUri, panoFile, displayName, timestampMs)
                } else {
                    false
                }
            } else {
                false
            }
            if (replaced) {
                Uri.parse(existingUriStr)
            } else {
                insertAndStreamNewEntry(
                    panoFile = panoFile,
                    displayName = displayName,
                    dateTakenMs = session.createdAtEpochMs
                )
            }
        } catch (err: Throwable) {
            Log.e(TAG_EXPORTER, "Failed exporting $sessionId to MediaStore", err)
            return ExportOutcome.Failed(err.message ?: "MediaStore export failed")
        }

        val latest = sessionStore.read(sessionId)
        if (latest != null && latest.status == SessionStatus.DONE) {
            val updated = latest.copy(
                output = latest.output?.copy(mediaUri = exportedUri.toString())
            )
            sessionStore.write(updated)
            if (updated.capture?.keepRawFrames == false) {
                deleteRawCaptureArtifacts(sessionDir)
            }
        }

        val gpanoValid = verifyExportedGpanoXmp(exportedUri)
        if (!gpanoValid) {
            Log.w(TAG_EXPORTER, "Exported JPEG missing GPano equirectangular XMP: $exportedUri")
        }
        sessionLibrary.refresh()
        return ExportOutcome.Exported(
            mediaUri = exportedUri.toString(),
            gpanoValid = gpanoValid
        )
    }

    private fun tryReplaceExistingEntry(
        existingUri: Uri,
        panoFile: File,
        displayName: String,
        timestampMs: Long
    ): Boolean {
        val resolver = appContext.contentResolver
        return runCatching {
            val pendingValues = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.DATE_MODIFIED, timestampMs / 1000L)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            resolver.update(existingUri, pendingValues, null, null)
            try {
                resolver.openOutputStream(existingUri, "wt")?.use { out ->
                    FileInputStream(panoFile).use { input ->
                        copyWithBuffer(input, out)
                    }
                    out.flush()
                } ?: throw IOException("openOutputStream returned null for $existingUri")
            } finally {
                val clearPending = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                runCatching { resolver.update(existingUri, clearPending, null, null) }
            }
            true
        }.getOrElse { err ->
            Log.w(TAG_EXPORTER, "Could not overwrite existing MediaStore item; inserting fresh copy: ${err.message}")
            false
        }
    }

    private fun insertAndStreamNewEntry(
        panoFile: File,
        displayName: String,
        dateTakenMs: Long
    ): Uri {
        val resolver = appContext.contentResolver
        val relativePath = "${Environment.DIRECTORY_PICTURES}/$SPHERECAM_RELATIVE_DIR"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_IMAGE_JPEG)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.DATE_TAKEN, dateTakenMs)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore.insert returned null")

        try {
            resolver.openOutputStream(uri, "w")?.use { out ->
                FileInputStream(panoFile).use { input ->
                    copyWithBuffer(input, out)
                }
                out.flush()
            } ?: throw IOException("MediaStore.openOutputStream returned null")

            val completeValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, completeValues, null, null)
            return uri
        } catch (err: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw err
        }
    }

    private fun verifyExportedGpanoXmp(uri: Uri): Boolean = runCatching {
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            val prefix = readUpTo(input, XMP_VERIFY_PREFIX_BYTES)
            GpanoXmp.verifyEquirectangularXmp(prefix)
        } ?: false
    }.getOrDefault(false)

    private fun uriResolvable(uri: Uri): Boolean = runCatching {
        appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    private fun deleteRawCaptureArtifacts(sessionDir: File) {
        runCatching {
            val framesDir = File(sessionDir, FRAMES_DIR_NAME)
            if (framesDir.exists()) {
                framesDir.deleteRecursively()
            }
            val workDir = File(sessionDir, WORK_DIR_NAME)
            if (workDir.exists()) {
                workDir.deleteRecursively()
            }
        }.onFailure { err ->
            Log.w(TAG_EXPORTER, "Failed deleting raw artifacts in ${sessionDir.name}: ${err.message}")
        }
    }

    private fun copyWithBuffer(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
    }

    private fun readUpTo(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val chunk = ByteArray(8 * 1024)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = input.read(chunk, 0, minOf(remaining, chunk.size))
            if (read < 0) break
            out.write(chunk, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun buildDisplayName(epochMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(epochMs))
        return "SphereCam_$stamp.jpg"
    }
}
