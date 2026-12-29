package com.aether.app.startup

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.PowerManager
import coil3.SingletonImageLoader
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.database.AetherDatabase
import com.aether.core.database.AetherDatabaseMemory
import com.aether.core.database.prefs.EcoModePolicy
import com.aether.core.database.prefs.StealthPreferences
import com.aether.core.network.relay.AppVisibility
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Coordinates process-wide RAM reclamation across Android's `onTrimMemory` / `onLowMemory` callbacks
 * and foreground-to-background transitions via [AppVisibility] (backed by `ProcessLifecycleOwner`).
 *
 * Strictly avoids triggering lazy Hilt or native library initialization just to trim: Coil and
 * SQLCipher are trimmed only when already initialized/open, and [MemoryTrimRegistry] only notifies
 * caches and decoders (`ThumbnailLoader`, `StickerImageLoader`, `MeshSnapshotCache`,
 * `ZstdDictionaryCompressor`, `VoskTranscriber`, `VoicePlaybackController`) that are already alive.
 */
@Singleton
class MemoryTrimCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: Lazy<AetherDatabase>,
    private val visibility: AppVisibility,
    private val dispatchers: AetherDispatchers,
) {
    private val coilInitialized = AtomicBoolean(false)
    private val databaseInitialized = AtomicBoolean(false)
    private val lifecycleInstalled = AtomicBoolean(false)

    fun markCoilInitialized() {
        coilInitialized.set(true)
    }

    fun markDatabaseInitialized() {
        databaseInitialized.set(true)
    }

    fun installProcessLifecycleObserver(scope: CoroutineScope) {
        if (!lifecycleInstalled.compareAndSet(false, true)) return
        scope.launch(dispatchers.default) {
            var wasForeground = visibility.foreground.value
            visibility.foreground.collect { foreground ->
                if (wasForeground && !foreground) {
                    trim(MemoryTrimLevel.UI_HIDDEN, scope)
                }
                wasForeground = foreground
            }
        }
    }

    fun onAndroidTrimMemory(androidLevel: Int, scope: CoroutineScope) {
        val level = mapAndroidLevel(androidLevel) ?: return
        trim(level, scope)
    }

    fun onLowMemory(scope: CoroutineScope) {
        trim(MemoryTrimLevel.CRITICAL, scope)
    }

    fun trim(level: MemoryTrimLevel, scope: CoroutineScope) {
        val trimmed = MemoryTrimRegistry.trim(level)
        if (coilInitialized.get()) {
            runCatching {
                val cache = SingletonImageLoader.get(context).memoryCache
                if (cache != null) {
                    when (level) {
                        MemoryTrimLevel.MODERATE -> cache.trimToSize(cache.maxSize / 2)
                        MemoryTrimLevel.UI_HIDDEN, MemoryTrimLevel.CRITICAL -> cache.clear()
                    }
                }
            }
        }
        if (databaseInitialized.get()) {
            scope.launch(dispatchers.io) {
                runCatching {
                    val db = database.get()
                    if (db.isOpen) {
                        AetherDatabaseMemory.shrinkMemory(db.openHelper.writableDatabase)
                    }
                }
            }
        }
        SafeLogger.d(TAG) { "trimmed memory (level=$level, participants=$trimmed)" }
    }

    companion object {
        private const val TAG = "MemoryTrim"

        @Suppress("DEPRECATION")
        fun mapAndroidLevel(androidLevel: Int): MemoryTrimLevel? = when {
            androidLevel >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                androidLevel == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                androidLevel == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryTrimLevel.CRITICAL
            androidLevel >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> MemoryTrimLevel.UI_HIDDEN
            androidLevel >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> MemoryTrimLevel.MODERATE
            else -> null
        }

        fun isLowRamDevice(context: Context): Boolean = runCatching {
            context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
        }.getOrDefault(false)

        fun isPowerSaveMode(context: Context): Boolean = runCatching {
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)

        fun resolveEcoActive(context: Context, prefs: StealthPreferences): Boolean = EcoModePolicy.isEcoActive(
            mode = prefs.ecoMode,
            isLowRamDevice = isLowRamDevice(context),
            isPowerSaveMode = isPowerSaveMode(context),
            stealthOrBlackout = prefs.stealthEnabled || prefs.iranBlackoutMode,
        )
    }
}
