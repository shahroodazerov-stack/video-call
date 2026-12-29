package com.aether.core.media.thumbnail

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.common.memory.MemoryTrimmable
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.image.BitmapLoader
import com.aether.core.media.video.VideoProbe
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/**
 * Decodes small preview bitmaps (camera carousel, gallery grid, album composer, trimmer) off the main thread with a
 * tightly bounded Eco-aware LRU. Uses the platform thumbnail provider for `content://` media, the EXIF-aware
 * [BitmapLoader] for images and a key frame for video. Automatically evicts entries on [onTrimMemory].
 */
@Singleton
class ThumbnailLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dispatchers: AetherDispatchers,
) : MemoryTrimmable {
    private val images = BitmapLoader(context.contentResolver)
    private val videos = VideoProbe(context)
    private val cache = object : LruCache<String, Bitmap>(
        if (MemoryTrimRegistry.isEcoMode()) ECO_CACHE_BYTES else STANDARD_CACHE_BYTES,
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    init {
        MemoryTrimRegistry.register(this)
    }

    fun applyEcoBudget(eco: Boolean) {
        cache.resize(if (eco) ECO_CACHE_BYTES else STANDARD_CACHE_BYTES)
    }

    fun maxCacheBytes(): Int = cache.maxSize()

    fun clear() {
        cache.evictAll()
    }

    fun cachedBytes(): Int = cache.size()

    override fun onEcoModeChanged(eco: Boolean) {
        applyEcoBudget(eco)
    }

    override fun onTrimMemory(level: MemoryTrimLevel) {
        when (level) {
            MemoryTrimLevel.MODERATE -> cache.trimToSize(cache.maxSize() / 2)
            MemoryTrimLevel.UI_HIDDEN, MemoryTrimLevel.CRITICAL -> cache.evictAll()
        }
    }

    suspend fun load(uri: Uri, isVideo: Boolean, maxEdge: Int): Bitmap? {
        val key = "$uri@$maxEdge"
        cache.get(key)?.let { return it }
        val bitmap = withContext(dispatchers.io) {
            try {
                platformThumbnail(uri, maxEdge) ?: decode(uri, isVideo, maxEdge)
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "thumbnail unavailable" }
                null
            }
        }
        bitmap?.let { cache.put(key, it) }
        return bitmap
    }

    private fun platformThumbnail(uri: Uri, maxEdge: Int): Bitmap? {
        if (uri.scheme != "content" || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            context.contentResolver.loadThumbnail(uri, Size(maxEdge, maxEdge), null)
        } catch (e: IOException) {
            SafeLogger.d(TAG) { "no platform thumbnail: ${e.javaClass.simpleName}" }
            null
        }
    }

    private fun decode(uri: Uri, isVideo: Boolean, maxEdge: Int): Bitmap? =
        if (isVideo) videos.frame(uri, 0, maxEdge) else images.decode(uri, maxEdge)

    companion object {
        private const val TAG = "Thumbnails"
        const val STANDARD_CACHE_BYTES = 6 * 1024 * 1024
        const val ECO_CACHE_BYTES = 2 * 1024 * 1024
    }
}

/** Center-cropped thumbnail that fills [modifier]'s bounds; shows a neutral tile while decoding. */
@Composable
fun MediaThumbnail(uri: Uri, isVideo: Boolean, loader: ThumbnailLoader, modifier: Modifier = Modifier, maxEdge: Int = 256) {
    val image by produceState<ImageBitmap?>(null, uri, maxEdge) { value = loader.load(uri, isVideo, maxEdge)?.asImageBitmap() }
    val current = image
    if (current != null) {
        Image(current, contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier)
    } else {
        Box(modifier.background(AetherTheme.colors.surfaceGlass))
    }
}
