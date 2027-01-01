package com.aether.app

import android.app.Application
import android.os.StrictMode
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.aether.app.di.ApplicationScope
import com.aether.app.platform.AppLock
import com.aether.app.startup.DeferredInitializer
import com.aether.app.startup.MemoryTrimCoordinator
import com.aether.app.startup.PushSetup
import com.aether.app.startup.StartupTrace
import com.aether.core.common.privacy.MaximumPrivacy
import com.aether.core.crypto.applock.AppLockLifecycleObserver
import com.aether.core.database.prefs.SecurityPreferencesRepository
import com.aether.core.network.server.DeadProxy
import com.aether.core.network.server.ServerCodeStore
import dagger.hilt.android.HiltAndroidApp
import java.net.ProxySelector
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.map

@HiltAndroidApp
class AetherApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var servers: ServerCodeStore

    @Inject
    lateinit var deferredInitializer: DeferredInitializer

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    lateinit var securityPreferences: SecurityPreferencesRepository

    @Inject
    lateinit var appLock: AppLock

    @Inject
    lateinit var memoryTrimCoordinator: MemoryTrimCoordinator

    override fun onCreate() {
        StartupTrace.measureOnCreate {
            super.onCreate()
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("fa-IR"))
            com.aether.core.designsystem.matter.MatterRendering.renderInBackground()
            val maximumPrivacy = readMaximumPrivacy()
            MaximumPrivacy.on = maximumPrivacy
            // Maximum privacy: no Firebase, and anything that asks Java for a route is sent nowhere.
            if (maximumPrivacy) ProxySelector.setDefault(DeadProxy) else PushSetup.initialize(this)
            appLock.start(securityPreferences.preferences.map { it.appLock }, applicationScope)
            AppLockLifecycleObserver(appLock.engine).install()
            memoryTrimCoordinator.installProcessLifecycleObserver(applicationScope)
            deferredInitializer.start(applicationScope)
        }
    }

    /**
     * Read on the main thread on purpose: it decides whether anything may leave the phone directly, so it has to be
     * known before the first thing that could connect, and that can be the next line.
     */
    private fun readMaximumPrivacy(): Boolean {
        val policy = StrictMode.allowThreadDiskWrites()
        return try {
            servers.maxPrivacy
        } finally {
            StrictMode.setThreadPolicy(policy)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::memoryTrimCoordinator.isInitialized) {
            memoryTrimCoordinator.onAndroidTrimMemory(level, applicationScope)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        @Suppress("DEPRECATION")
        super.onLowMemory()
        if (::memoryTrimCoordinator.isInitialized) {
            memoryTrimCoordinator.onLowMemory(applicationScope)
        }
    }

    /** WorkManager is initialised lazily on first use with the Hilt worker factory (default initializer removed). */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .setMinimumLoggingLevel(if (BuildConfig.DEBUG) android.util.Log.INFO else android.util.Log.ERROR)
            .build()
}
