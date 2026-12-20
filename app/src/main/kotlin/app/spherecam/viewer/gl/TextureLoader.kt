package app.spherecam.viewer.gl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.spherecam.core.viewer.CropResolution
import app.spherecam.core.viewer.GpanoMetadata
import app.spherecam.core.viewer.GpanoParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException

private const val DEFAULT_MAX_WIDTH_CAP = 4096
private const val MIN_TEXTURE_SIZE_GUARD = 512

data class PanoInspection(
    val imageWidth: Int,
    val imageHeight: Int,
    val fileSizeBytes: Long,
    val gpano: GpanoMetadata?,
    val crop: CropResolution
)

class TextureLoader(
    private val ioDispatcher: CoroutineDispatcher
) {

    suspend fun inspect(source: PanoSource): PanoInspection = withContext(ioDispatcher) {
        val file = resolveReadableFile(source)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) {
            throw IOException("Corrupt or unsupported panorama image: ${file.absolutePath}")
        }
        val gpano = BufferedInputStream(file.inputStream()).use { stream ->
            GpanoParser.parseFromStream(stream)
        }
        val crop = GpanoParser.resolveCrop(gpano, srcW, srcH)
        PanoInspection(
            imageWidth = srcW,
            imageHeight = srcH,
            fileSizeBytes = file.length(),
            gpano = gpano,
            crop = crop
        )
    }

    suspend fun decode(
        source: PanoSource,
        maxTextureSize: Int,
        maxWidthCap: Int = DEFAULT_MAX_WIDTH_CAP
    ): Bitmap = withContext(ioDispatcher) {
        val file = resolveReadableFile(source)

        val effectiveMaxSize = maxTextureSize.coerceAtLeast(MIN_TEXTURE_SIZE_GUARD)
        val widthLimit = minOf(effectiveMaxSize, maxWidthCap)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) {
            throw IOException("Corrupt or unsupported panorama image: ${file.absolutePath}")
        }

        var sampleSize = 1
        while ((srcW / sampleSize) > widthLimit || (srcH / sampleSize) > effectiveMaxSize) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            ?: throw IOException("Failed to decode panorama bitmap: ${file.absolutePath}")

        if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            val converted = decoded.copy(Bitmap.Config.ARGB_8888, false)
            decoded.recycle()
            converted ?: throw IOException("Failed to convert panorama bitmap to ARGB_8888")
        }
    }

    private fun resolveReadableFile(source: PanoSource): File {
        return when (source) {
            is PanoSource.FileSource -> {
                val target = File(source.path)
                if (!target.exists() || !target.isFile || !target.canRead()) {
                    throw IOException("Panorama file is missing or unreadable: ${source.path}")
                }
                target
            }
        }
    }
}
