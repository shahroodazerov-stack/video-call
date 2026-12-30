package com.aether.feature.calls.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.aether.core.designsystem.matter.BubbleMotion
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.engine.CallAudioTaps
import com.aether.core.webrtc.engine.PlaybackPcmListener
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** How loud a buffer of speech is, on the scale a bubble shakes by. Pure, unit-tested. */
object Loudness {
    private const val FULL_SCALE = 32_768f
    private const val QUIET_DB = -52f
    private const val LOUD_DB = -14f
    private const val DB_PER_DECADE = 20f

    /** 0 for silence and room noise, 1 for a raised voice, from interleaved little-endian PCM16. */
    fun of(pcm16le: ByteArray): Float {
        val samples = pcm16le.size / 2
        if (samples == 0) return 0f
        var sum = 0.0
        for (i in 0 until samples) {
            val value = (pcm16le[2 * i + 1].toInt() shl 8) or (pcm16le[2 * i].toInt() and 0xFF)
            sum += value.toDouble() * value
        }
        val rms = sqrt(sum / samples).toFloat() / FULL_SCALE
        if (rms <= 0f) return 0f
        return ((DB_PER_DECADE * log10(rms) - QUIET_DB) / (LOUD_DB - QUIET_DB)).coerceIn(0f, 1f)
    }

    /** Moves [current] towards [target]: quick to rise with a syllable, slow to calm down after it. */
    fun follow(current: Float, target: Float, seconds: Float): Float {
        val rate = if (target > current) RISE else FALL
        return current + (target - current) * (seconds * rate).coerceIn(0f, 1f)
    }

    private const val RISE = 26f
    private const val FALL = 6f
}

/** The far end's voice as it leaves the loudspeaker. */
private class VoiceMotion : BubbleMotion, PlaybackPcmListener {
    @Volatile
    private var heard = 0f

    override var level by mutableFloatStateOf(0f)
        private set

    override fun onPcm(sampleRate: Int, channels: Int, pcm16le: ByteArray) {
        heard = Loudness.of(pcm16le)
    }

    fun settle(seconds: Float) {
        level = Loudness.follow(level, heard, seconds)
    }
}

/** Shakes a bubble with the voice this phone is playing right now. */
@Composable
fun rememberVoiceMotion(taps: CallAudioTaps): BubbleMotion {
    if (!AetherTheme.motion.ambientAnimationsEnabled || AetherTheme.ecoMode) return BubbleMotion.Still
    val voice = remember(taps) { VoiceMotion() }
    DisposableEffect(taps, voice) {
        taps.addPlaybackListener(voice)
        onDispose { taps.removePlaybackListener(voice) }
    }
    LaunchedEffect(voice) {
        var last = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                voice.settle((now - last) / NANOS_PER_SECOND)
                last = now
            }
        }
    }
    return voice
}

/** A phone ringing: two shivers and a pause, over and over. */
@Composable
fun rememberRingMotion(): BubbleMotion {
    if (!AetherTheme.motion.ambientAnimationsEnabled || AetherTheme.ecoMode) return BubbleMotion.Still
    val level = rememberInfiniteTransition(label = "ring").animateFloat(
        initialValue = 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            keyframes {
                durationMillis = RING_MILLIS
                0f at 0
                0.75f at 160
                0.1f at 420
                0.75f at 600
                0f at 1_050
            },
            RepeatMode.Restart,
        ),
        label = "ring-level",
    )
    return remember(level) { Level(level) }
}

/** Somebody is talking and nobody measures how loud: an uneven murmur made of three rhythms. */
@Composable
fun rememberChatter(): BubbleMotion {
    if (!AetherTheme.motion.ambientAnimationsEnabled || AetherTheme.ecoMode) return BubbleMotion.Still
    val light = rememberStudioLight()
    return remember(light) {
        object : BubbleMotion {
            override val level: Float
                get() {
                    val syllables = 0.22f * sin(light.time * 9.1f) + 0.18f * sin(light.time * 14.7f + 1f)
                    return (0.42f + syllables + 0.1f * sin(light.time * 3.3f)).coerceIn(0f, 1f)
                }
        }
    }
}

/** Shakes a bubble with a loudness somebody else measured. */
@Composable
fun rememberLevelMotion(level: State<Float>): BubbleMotion = remember(level) { Level(level) }

private class Level(private val state: State<Float>) : BubbleMotion {
    override val level: Float get() = state.value
}

private const val NANOS_PER_SECOND = 1_000_000_000f
private const val RING_MILLIS = 2_400
