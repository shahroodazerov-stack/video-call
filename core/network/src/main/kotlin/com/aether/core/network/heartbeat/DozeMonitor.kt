package com.aether.core.network.heartbeat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the device is in Doze (deep idle); heartbeats stretch to 110 s while it is. */
interface DozeState {
    val dozing: StateFlow<Boolean>
}

/** Tracks `PowerManager.isDeviceIdleMode` via `ACTION_DEVICE_IDLE_MODE_CHANGED`. */
class AndroidDozeMonitor(private val context: Context) : DozeState {
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val _dozing = MutableStateFlow(powerManager.isDeviceIdleMode)
    private var registered = false

    override val dozing: StateFlow<Boolean> = _dozing.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            _dozing.value = powerManager.isDeviceIdleMode
        }
    }

    @Synchronized
    fun start() {
        if (registered) return
        // A protected system broadcast: NOT_EXPORTED still receives it, and Android 14+ requires the flag.
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
        _dozing.value = powerManager.isDeviceIdleMode
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        context.unregisterReceiver(receiver)
        registered = false
    }
}
