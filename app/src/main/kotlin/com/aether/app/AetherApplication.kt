package com.aether.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.aether.app.di.ApplicationScope
import com.aether.app.startup.DeferredInitializer
import com.aether.app.startup.PushSetup
import com.aether.app.startup.StartupTrace
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope

@HiltAndroidApp
class AetherApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var deferredInitializer: DeferredInitializer

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    override fun onCreate() {
        StartupTrace.measureOnCreate {
            super.onCreate()
            PushSetup.initialize(this)
            deferredInitializer.start(applicationScope)
        }
    }

    /** WorkManager is initialised lazily on first use with the Hilt worker factory (default initializer removed). */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .setMinimumLoggingLevel(if (BuildConfig.DEBUG) android.util.Log.INFO else android.util.Log.ERROR)
            .build()
}
