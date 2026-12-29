package com.aether.core.media

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.media.sticker.StickerImageLoader
import com.aether.core.media.thumbnail.ThumbnailLoader
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MemoryTrimMediaTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        MemoryTrimRegistry.setEcoMode(false)
    }

    @Test
    fun thumbnailLoaderUsesBoundedBudgetAndRespondsToEcoAndTrim() {
        MemoryTrimRegistry.setEcoMode(false)
        val loader = ThumbnailLoader(context, SingleAetherDispatchers(Dispatchers.Unconfined))
        assertEquals(ThumbnailLoader.STANDARD_CACHE_BYTES, loader.maxCacheBytes())

        MemoryTrimRegistry.setEcoMode(true)
        assertEquals(ThumbnailLoader.ECO_CACHE_BYTES, loader.maxCacheBytes())

        MemoryTrimRegistry.setEcoMode(false)
        assertEquals(ThumbnailLoader.STANDARD_CACHE_BYTES, loader.maxCacheBytes())

        MemoryTrimRegistry.trim(MemoryTrimLevel.MODERATE)
        MemoryTrimRegistry.trim(MemoryTrimLevel.UI_HIDDEN)
        assertEquals(0, loader.cachedBytes())
    }

    @Test
    fun stickerImageLoaderCapsMemoryCacheAndDisablesDiskCache() {
        val stickerLoader = StickerImageLoader(context)
        assertEquals(StickerImageLoader.MAX_MEMORY_CACHE_BYTES, stickerLoader.loader.memoryCache?.maxSize)
        assertNull(stickerLoader.loader.diskCache)
        MemoryTrimRegistry.trim(MemoryTrimLevel.CRITICAL)
        assertEquals(0L, stickerLoader.loader.memoryCache?.size ?: 0L)
    }
}
