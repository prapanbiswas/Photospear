package app.spherecam.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import app.spherecam.container
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.max

private const val MAX_MEMORY_CACHE_DIVISOR = 16L // LruCache size = 1/16 of Runtime maxMemory.
private const val BYTES_PER_KB = 1024L
private const val MIN_CACHE_KB = 1024
private const val DEFAULT_THUMB_MAX_SIDE_PX = 512

/**
 * Cancellation-safe, off-main-thread thumbnail decoder backed by an [LruCache] sized to 1/16
 * of process max memory. Used by Gallery, Home, and Queue cards without Glide/Coil.
 */
class ThumbnailLoader(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private val maxCacheKb: Int = ((Runtime.getRuntime().maxMemory() / MAX_MEMORY_CACHE_DIVISOR) / BYTES_PER_KB)
        .toInt()
        .coerceAtLeast(MIN_CACHE_KB)

    private val cache = object : LruCache<String, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / BYTES_PER_KB.toInt()).coerceAtLeast(1)
    }

    suspend fun load(path: String?, maxSidePx: Int = DEFAULT_THUMB_MAX_SIDE_PX): Bitmap? {
        if (path.isNullOrBlank()) return null
        return withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            val file = File(path)
            if (!file.isFile || file.length() <= 0L) return@withContext null

            val cacheKey = "${file.absolutePath}@${file.lastModified()}#$maxSidePx"
            val cached = synchronized(cache) {
                cache.get(cacheKey)?.takeIf { !it.isRecycled }
            }
            if (cached != null) return@withContext cached

            coroutineContext.ensureActive()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

            var sample = 1
            val maxSide = max(bounds.outWidth, bounds.outHeight)
            while ((maxSide / sample) >= maxSidePx * 2) {
                sample *= 2
            }

            coroutineContext.ensureActive()
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return@withContext null
            if (!coroutineContext.run { runCatching { ensureActive() }.isSuccess }) {
                decoded.recycle()
                coroutineContext.ensureActive()
            }

            synchronized(cache) {
                cache.put(cacheKey, decoded)
            }
            decoded
        }
    }

    fun clear() {
        synchronized(cache) {
            cache.evictAll()
        }
    }
}

@Composable
fun rememberSessionThumbnail(
    path: String?,
    maxSidePx: Int = DEFAULT_THUMB_MAX_SIDE_PX
): ImageBitmap? {
    val loader = LocalContext.current.container.thumbnailLoader
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = path, key2 = maxSidePx) {
        value = loader.load(path, maxSidePx)?.asImageBitmap()
    }
    return bitmap
}
