package com.aether.app.platform

import com.aether.core.common.time.Clock
import com.aether.core.crypto.applock.AppLockConfig
import com.aether.core.crypto.applock.AppLockEngine
import com.aether.core.crypto.applock.AppLockState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn

/** The process-wide app lock: the Security setting drives the [AppLockEngine], which the activity observes. */
@Singleton
class AppLock @Inject constructor(clock: Clock) {
    val engine = AppLockEngine(clock)
    private var loaded = false

    /** Null until the setting is read, so nothing is drawn that the lock should have covered. */
    lateinit var state: StateFlow<AppLockState?>
        private set

    fun start(enabled: Flow<Boolean>, scope: CoroutineScope) {
        val applied = enabled.distinctUntilChanged().onEach {
            engine.configure(AppLockConfig(enabled = it))
            // The first value is a cold start, which begins locked; turning the lock on later must not lock at once.
            if (!loaded) engine.lockNow()
            loaded = true
        }
        state = combine(applied, engine.state) { _, state -> state }.stateIn(scope, SharingStarted.Eagerly, null)
    }
}
