package com.aether.core.network.relay

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the user can see the app (any activity started). */
interface AppVisibility {
    val foreground: StateFlow<Boolean>
}

/** Follows [ProcessLifecycleOwner]; the observer is registered on the main thread, as the lifecycle requires. */
class ProcessAppVisibility : AppVisibility {
    private val lifecycle = ProcessLifecycleOwner.get().lifecycle
    private val state = MutableStateFlow(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))

    override val foreground: StateFlow<Boolean> = state.asStateFlow()

    init {
        Handler(Looper.getMainLooper()).post {
            lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        state.value = true
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        state.value = false
                    }
                },
            )
        }
    }
}
