package com.aether.core.webrtc.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.twilio.audioswitch.AudioDevice
import com.twilio.audioswitch.AudioSwitch
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [AudioRouting] on Twilio's AudioSwitch (bundled with LiveKit): Bluetooth SCO, wired headsets, earpiece, speaker,
 * with audio focus handled for `USAGE_VOICE_COMMUNICATION`. AudioSwitch requires the main thread; calls are posted.
 */
@Singleton
class AudioSwitchRouting @Inject constructor(@ApplicationContext private val context: Context) : AudioRouting {
    private val main = Handler(Looper.getMainLooper())
    private var audioSwitch: AudioSwitch? = null
    private val _state = MutableStateFlow(AudioRouteState.EMPTY)
    override val state: StateFlow<AudioRouteState> = _state.asStateFlow()

    override fun start() = onMain {
        if (audioSwitch != null) return@onMain
        val switch = AudioSwitch(context, false)
        switch.start { devices, selected ->
            _state.value = AudioRouteState(
                selected = selected?.let({ it.route }),
                available = devices.map({ it.route }).distinct().toImmutableList(),
                selectedName = selected?.name,
            )
        }
        audioSwitch = switch
    }

    override fun activate() = onMain { audioSwitch?.activate() }

    override fun select(route: AudioRoute) = onMain {
        val switch = audioSwitch ?: return@onMain
        switch.availableAudioDevices.firstOrNull { it.route == route }?.let(switch::selectDevice)
    }

    override fun stop() = onMain {
        audioSwitch?.stop()
        audioSwitch = null
        _state.value = AudioRouteState.EMPTY
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}

/** The kind of output an AudioSwitch device is; group calls use the same switch through LiveKit. */
internal val AudioDevice.route: AudioRoute
    get() = when (this) {
        is AudioDevice.BluetoothHeadset -> AudioRoute.BLUETOOTH
        is AudioDevice.WiredHeadset -> AudioRoute.WIRED_HEADSET
        is AudioDevice.Speakerphone -> AudioRoute.SPEAKER
        is AudioDevice.Earpiece -> AudioRoute.EARPIECE
    }
