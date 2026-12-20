package app.spherecam.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import app.spherecam.core.session.AtomicFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max

// Maximum long side (in pixels) for `thumb_capture.jpg` per CONTRACT runtime_files.
private const val MAX_CAPTURE_THUMB_LONG_SIDE_PX = 512

// JPEG quality for compact gallery preview thumbnails (consistent with viewer proxy / thumb compression).
private const val CAPTURE_THUMB_JPEG_QUALITY = 88

// Initial output buffer size in bytes (32 KB) to minimize buffer reallocations during JPEG compression.
private const val THUMB_BUFFER_INITIAL_CAPACITY = 32 * 1024

// Full circle degrees for normalizing camera sensorOrientation.
private const val FULL_CIRCLE_DEG = 360

/**
 * Generates `thumb_capture.jpg` (<= 512 px long side) from frame 0 off the main thread using
 * `BitmapFactory` `inSampleSize` (avoiding a full-resolution decode), rotates for display using
 * `session.camera.sensorOrientation`, and writes atomically.
 */
class CaptureThumbnailWriter(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val logger: (String) -> Unit = {}
) {

    suspend fun writeFromFrame0(
        frame0File: File,
        destThumbFile: File,
        sensorOrientation: Int
    ): Boolean = withContext(ioDispatcher) {
        runCatching {
            if (!frame0File.isFile || frame0File.length() <= 0L) {
                return@runCatching false
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(frame0File.absolutePath, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) {
                return@runCatching false
            }

            val sampleSize = computeInSampleSize(srcW, srcH)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val sampled = BitmapFactory.decodeFile(frame0File.absolutePath, decodeOpts)
                ?: return@runCatching false

            val normalizedRotation = ((sensorOrientation % FULL_CIRCLE_DEG) + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG
            val longSide = max(sampled.width, sampled.height)
            val scale = if (longSide > MAX_CAPTURE_THUMB_LONG_SIDE_PX) {
                MAX_CAPTURE_THUMB_LONG_SIDE_PX.toFloat() / longSide.toFloat()
            } else {
                1f
            }

            val transformed: Bitmap = if (scale < 1f || normalizedRotation != 0) {
                val matrix = Matrix().apply {
                    if (scale < 1f) {
                        postScale(scale, scale)
                    }
                    if (normalizedRotation != 0) {
                        postRotate(normalizedRotation.toFloat())
                    }
                }
                Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, matrix, true)
            } else {
                sampled
            }

            try {
                val bytes = ByteArrayOutputStream(THUMB_BUFFER_INITIAL_CAPACITY).use { out ->
                    val ok = transformed.compress(Bitmap.CompressFormat.JPEG, CAPTURE_THUMB_JPEG_QUALITY, out)
                    if (!ok) return@runCatching false
                    out.toByteArray()
                }
                AtomicFile.writeAtomically(destThumbFile, bytes)
                true
            } finally {
                if (transformed !== sampled) {
                    transformed.recycle()
                }
                sampled.recycle()
            }
        }.onFailure { err ->
            logger("Failed to write capture thumbnail ${destThumbFile.name}: ${err.message}")
        }.getOrDefault(false)
    }

    private fun computeInSampleSize(width: Int, height: Int): Int {
        val maxDim = max(width, height)
        var sample = 1
        while ((maxDim / sample) >= MAX_CAPTURE_THUMB_LONG_SIDE_PX * 2) {
            sample *= 2
        }
        return sample
    }
}
