package app.spherecam.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import app.spherecam.viewer.gl.PanoSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val SESSIONS_DIR_NAME = "sessions"
private const val SHARE_CACHE_DIR_NAME = "share"
private const val MIME_IMAGE_JPEG = "image/jpeg"

class ShareHelper(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher
) {

    suspend fun createShareIntent(
        source: PanoSource?,
        mediaUri: String?,
        chooserTitle: String
    ): Intent = withContext(ioDispatcher) {
        val shareUri: Uri = resolveMediaOrFileUri(
            mediaUri = mediaUri,
            fallbackFilePath = null,
            fallbackSource = source
        )

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = MIME_IMAGE_JPEG
            putExtra(Intent.EXTRA_STREAM, shareUri)
            clipData = ClipData.newRawUri("", shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Intent.createChooser(sendIntent, chooserTitle)
    }

    suspend fun createViewIntent(
        filePath: String?,
        mediaUri: String?
    ): Intent = withContext(ioDispatcher) {
        val viewUri = resolveMediaOrFileUri(
            mediaUri = mediaUri,
            fallbackFilePath = filePath,
            fallbackSource = if (filePath.isNullOrBlank()) null else PanoSource.FileSource(filePath)
        )
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(viewUri, MIME_IMAGE_JPEG)
            clipData = ClipData.newRawUri("", viewUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun resolveMediaOrFileUri(
        mediaUri: String?,
        fallbackFilePath: String?,
        fallbackSource: PanoSource?
    ): Uri {
        val parsedMedia = mediaUri?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { Uri.parse(raw) }.getOrNull()
        }
        if (parsedMedia != null && uriResolvable(parsedMedia)) {
            return parsedMedia
        }

        val appCtx = context.applicationContext
        val srcFile = when {
            !fallbackFilePath.isNullOrBlank() -> {
                val f = File(fallbackFilePath)
                if (!f.exists() || !f.isFile || !f.canRead()) {
                    throw IOException("Panorama file is missing: $fallbackFilePath")
                }
                f
            }
            fallbackSource is PanoSource.FileSource -> {
                val f = File(fallbackSource.path)
                if (!f.exists() || !f.isFile || !f.canRead()) {
                    throw IOException("Panorama file is missing: ${fallbackSource.path}")
                }
                f
            }
            else -> throw IOException("No panorama available")
        }

        val shareableFile = ensureInsideProviderRoot(appCtx, srcFile)
        return FileProvider.getUriForFile(
            appCtx,
            "${appCtx.packageName}.fileprovider",
            shareableFile
        )
    }

    private fun uriResolvable(uri: Uri): Boolean = runCatching {
        context.applicationContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    private fun ensureInsideProviderRoot(appCtx: Context, sourceFile: File): File {
        val canonicalSrc = sourceFile.canonicalPath
        val sessionsRoot = File(appCtx.filesDir, SESSIONS_DIR_NAME).canonicalPath + File.separator
        val shareRoot = File(appCtx.cacheDir, SHARE_CACHE_DIR_NAME)
        val shareRootPath = shareRoot.canonicalPath + File.separator

        if (canonicalSrc.startsWith(sessionsRoot) || canonicalSrc.startsWith(shareRootPath)) {
            return sourceFile
        }

        if (!shareRoot.exists()) {
            shareRoot.mkdirs()
        }
        val target = File(shareRoot, sourceFile.name)
        val temp = File(shareRoot, "${sourceFile.name}.tmp")
        sourceFile.inputStream().use { input ->
            temp.outputStream().use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        if (target.exists()) {
            target.delete()
        }
        if (!temp.renameTo(target)) {
            throw IOException("Failed to stage share file in ${target.absolutePath}")
        }
        return target
    }
}
