package com.aether.app.startup

import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.crossfade
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.database.AetherDatabase
import com.aether.core.database.AetherDatabaseMemory
import com.aether.core.database.prefs.StealthPreferencesRepository
import com.aether.core.network.server.ServerCodeStore
import com.google.android.gms.net.CronetProviderInstaller
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okio.Path.Companion.toOkioPath

/**
 * Off-main-thread warm-up (Phase 019) tuned for low RAM and fast cold start:
 * - SQLCipher: loads the native library and opens the encrypted database with bounded page caches.
 * - Coil: registers a tightly capped singleton loader (6% heap, max 16 MB; 4 MB on low-RAM/Eco)
 *   built lazily on first image request and wired into [MemoryTrimCoordinator].
 * - Cronet: skipped entirely in Stealth / Iran Blackout / Eco mode (avoiding loading the Play
 *   Services Chromium native stack when OkHttp/Stealth is active), and installed concurrently
 *   with SQLCipher otherwise so HTTP/3 / HTTP/2 relay startup never races the 1.5 s fallback timer.
 * - WorkManager: initialised on demand through [androidx.work.Configuration.Provider] in the Application.
 * - [AppRuntime]: network sensing now; relay/sync/calls once the account record says this device is registered.
 */
@Singleton
class DeferredInitializer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: Lazy<AetherDatabase>,
    private val dispatchers: AetherDispatchers,
    private val runtime: Lazy<AppRuntime>,
    private val stealthPreferences: StealthPreferencesRepository,
    private val memoryTrimCoordinator: MemoryTrimCoordinator,
    private val servers: ServerCodeStore,
) {
    fun start(scope: CoroutineScope) {
        installCoil()
        val initialEco = MemoryTrimCoordinator.isLowRamDevice(context) || MemoryTrimCoordinator.isPowerSaveMode(context)
        AetherDatabaseMemory.ecoBudgetEnabled = initialEco
        MemoryTrimRegistry.setEcoMode(initialEco)
        scope.launch(dispatchers.default) {
            StartupTrace.measureStep("runtime") { runtime.get().start(scope) }
        }
        scope.launch(dispatchers.io) {
            StartupTrace.measureStep("sqlcipher") { warmDatabase() }
        }
        scope.launch(dispatchers.io) {
            val prefs = runCatching { stealthPreferences.preferences.first() }.getOrDefault(StealthPreferencesRepository.DEFAULT)
            val eco = MemoryTrimCoordinator.resolveEcoActive(context, prefs)
            AetherDatabaseMemory.ecoBudgetEnabled = eco
            MemoryTrimRegistry.setEcoMode(eco)
            val activeBridgeTunnel = (prefs.stealthEnabled || prefs.iranBlackoutMode) && prefs.bridgeUris.isNotEmpty()
            if (!eco && !activeBridgeTunnel) {
                StartupTrace.measureStep("cronet") { installCronetProvider() }
            }
        }
    }

    private fun warmDatabase() {
        runCatching {
            database.get().openHelper.writableDatabase
            memoryTrimCoordinator.markDatabaseInitialized()
        }.onFailure { SafeLogger.e(StartupTrace.TAG, it) { "database warm-up failed" } }
    }

    private fun installCoil() {
        SingletonImageLoader.setSafe { ctx ->
            memoryTrimCoordinator.markCoilInitialized()
            val lowRam = MemoryTrimCoordinator.isLowRamDevice(ctx) || AetherDatabaseMemory.ecoBudgetEnabled
            val maxHeapBytes = Runtime.getRuntime().maxMemory()
            val targetMemBytes = if (lowRam) {
                ECO_MEMORY_CACHE_BYTES
            } else {
                (maxHeapBytes * MEMORY_CACHE_PERCENT).toLong().coerceIn(MIN_MEMORY_CACHE_BYTES, MAX_MEMORY_CACHE_BYTES)
            }
            val targetDiskBytes = if (lowRam) ECO_DISK_CACHE_BYTES else STANDARD_DISK_CACHE_BYTES
            ImageLoader.Builder(ctx)
                .memoryCache { MemoryCache.Builder().maxSizeBytes(targetMemBytes).build() }
                .diskCache {
                    DiskCache.Builder()
                        .directory(ctx.cacheDir.resolve("coil").toOkioPath())
                        .maxSizeBytes(targetDiskBytes)
                        .build()
                }
                .crossfade(!lowRam)
                .build()
        }
    }

    private fun installCronetProvider() {
        // Play services would fetch its engine over a connection of its own.
        if (servers.maxPrivacy) return
        CronetProviderInstaller.installProvider(context).addOnFailureListener {
            SafeLogger.w(StartupTrace.TAG, it) { "Cronet provider unavailable; OkHttp transport stays active" }
        }
    }

    companion object {
        const val MEMORY_CACHE_PERCENT = 0.06
        const val MIN_MEMORY_CACHE_BYTES = 4L * 1024 * 1024
        const val MAX_MEMORY_CACHE_BYTES = 16L * 1024 * 1024
        const val ECO_MEMORY_CACHE_BYTES = 4L * 1024 * 1024
        const val STANDARD_DISK_CACHE_BYTES = 32L * 1024 * 1024
        const val ECO_DISK_CACHE_BYTES = 8L * 1024 * 1024
    }
}
