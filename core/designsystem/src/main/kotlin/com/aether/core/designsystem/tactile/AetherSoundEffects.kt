package com.aether.core.designsystem.tactile

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import com.aether.core.common.log.SafeLogger
import java.util.EnumMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** Subtle opt-in ceramic and optical-crystal acoustic cues paired with tactile controls. */
enum class TactileSound {
    /** Crisp, dry matte-ceramic tap for cards, buttons, and navigation tabs. */
    CeramicClick,

    /** Rising crystalline confirmation pop for primary CTAs and message sends. */
    CrystalPop,

    /** Precision mechanical watch-crown tick for switches, sliders, and palette detents. */
    DetentTick,

    /** Serene harmonic bell shimmer for elevated reveal moments. */
    SoftChime,
}

/** Semantic tactile audio triggers. Obtain via [LocalAetherSoundEffects]; disabled by default. */
@Stable
interface AetherSoundEffects {
    fun play(sound: TactileSound)
    fun release()
}

/** Silent implementation used by default, in previews, in tests, and when tactile sounds are turned off. */
object NoOpAetherSoundEffects : AetherSoundEffects {
    override fun play(sound: TactileSound) = Unit
    override fun release() = Unit
}

/**
 * Pure Kotlin DSP synthesizing short (16–26 ms), whisper-quiet (< -18 dBFS) 16-bit PCM sine-decay buffers
 * for ceramic and crystal interactions with zero bundled audio assets.
 */
object TactileWaveformSynth {
    const val DEFAULT_SAMPLE_RATE = 22_050
    private const val PCM_MAX = 32_767.0
    private const val FADE_OUT_MS = 2.0

    private data class VoiceSpec(
        val durationMs: Double,
        val gain: Double,
        val startHz: Double,
        val endHz: Double,
        val harmonicHz: Double,
        val harmonicGain: Double,
        val bodyHz: Double,
        val bodyGain: Double,
        val attackMs: Double,
        val decayRate: Double,
    )

    private fun specFor(sound: TactileSound): VoiceSpec = when (sound) {
        TactileSound.CeramicClick -> VoiceSpec(
            durationMs = 18.0,
            gain = 0.085,
            startHz = 1420.0,
            endHz = 1420.0,
            harmonicHz = 3280.0,
            harmonicGain = 0.35,
            bodyHz = 540.0,
            bodyGain = 0.20,
            attackMs = 1.5,
            decayRate = 5.2,
        )
        TactileSound.CrystalPop -> VoiceSpec(
            durationMs = 24.0,
            gain = 0.095,
            startHz = 980.0,
            endHz = 1680.0,
            harmonicHz = 2940.0,
            harmonicGain = 0.32,
            bodyHz = 0.0,
            bodyGain = 0.0,
            attackMs = 1.8,
            decayRate = 4.4,
        )
        TactileSound.DetentTick -> VoiceSpec(
            durationMs = 16.0,
            gain = 0.075,
            startHz = 2250.0,
            endHz = 2250.0,
            harmonicHz = 4100.0,
            harmonicGain = 0.28,
            bodyHz = 0.0,
            bodyGain = 0.0,
            attackMs = 0.8,
            decayRate = 6.2,
        )
        TactileSound.SoftChime -> VoiceSpec(
            durationMs = 26.0,
            gain = 0.088,
            startHz = 1174.66,
            endHz = 1174.66,
            harmonicHz = 1760.0,
            harmonicGain = 0.45,
            bodyHz = 2349.32,
            bodyGain = 0.18,
            attackMs = 2.5,
            decayRate = 3.8,
        )
    }

    /** Synthesizes a mono 16-bit signed PCM buffer for [sound] at [sampleRate] Hz. */
    fun synthesize(sound: TactileSound, sampleRate: Int = DEFAULT_SAMPLE_RATE): ShortArray {
        require(sampleRate > 0) { "sampleRate must be positive, was $sampleRate" }
        val spec = specFor(sound)
        val count = max(1, (sampleRate * spec.durationMs / 1000.0).roundToInt())
        val attackSamples = max(1, (sampleRate * spec.attackMs / 1000.0).roundToInt())
        val fadeOutSamples = max(1, (sampleRate * FADE_OUT_MS / 1000.0).roundToInt())
        val normalization = 1.0 + spec.harmonicGain + spec.bodyGain
        val samples = ShortArray(count)
        var phase = 0.0
        val denominator = max(1, count - 1).toDouble()

        for (i in 0 until count) {
            val timeSec = i.toDouble() / sampleRate
            val progress = i.toDouble() / denominator
            val freq = spec.startHz + (spec.endHz - spec.startHz) * progress
            phase += 2.0 * PI * freq / sampleRate

            var signal = sin(phase)
            if (spec.harmonicGain > 0.0) {
                signal += spec.harmonicGain * sin(2.0 * PI * spec.harmonicHz * timeSec)
            }
            if (spec.bodyGain > 0.0) {
                signal += spec.bodyGain * sin(2.0 * PI * spec.bodyHz * timeSec)
            }
            signal /= normalization

            val attackEnv = if (i < attackSamples) 0.5 * (1.0 - cos(PI * i / attackSamples)) else 1.0
            val decayEnv = exp(-spec.decayRate * progress)
            val remaining = (count - 1) - i
            val fadeOutEnv = if (remaining < fadeOutSamples) 0.5 * (1.0 - cos(PI * remaining / fadeOutSamples)) else 1.0

            val value = (signal * spec.gain * attackEnv * decayEnv * fadeOutEnv).coerceIn(-1.0, 1.0)
            samples[i] = (value * PCM_MAX).roundToInt().toShort()
        }
        return samples
    }

    /** Peak amplitude of [samples] in dBFS (`-Infinity` for silent/empty buffers). */
    fun peakDbfs(samples: ShortArray): Double {
        if (samples.isEmpty()) return Double.NEGATIVE_INFINITY
        var peak = 0
        for (sample in samples) {
            val magnitude = abs(sample.toInt())
            if (magnitude > peak) peak = magnitude
        }
        if (peak == 0) return Double.NEGATIVE_INFINITY
        return 20.0 * log10(peak.toDouble() / PCM_MAX)
    }
}

/**
 * Off-main-thread lazy [AudioTrack] static-buffer player for opt-in tactile sounds.
 * Strictly no-op when disabled or when audio initialization is unavailable (e.g. Robolectric/headless).
 */
@Stable
class AndroidAetherSoundEffects(private val enabled: Boolean) : AetherSoundEffects {
    private val released = AtomicBoolean(false)
    private val lock = Any()
    private var executor: ExecutorService? = null
    private val tracks = EnumMap<TactileSound, AudioTrack>(TactileSound::class.java)

    override fun play(sound: TactileSound) {
        if (!enabled || released.get()) return
        val targetExecutor = obtainExecutor() ?: return
        try {
            targetExecutor.execute { playOnAudioThread(sound) }
        } catch (ignored: RejectedExecutionException) {
            SafeLogger.d(TAG) { "Tactile sound rejected after release: $sound (${ignored.javaClass.simpleName})" }
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        val targetExecutor = synchronized(lock) {
            val current = executor
            executor = null
            current
        }
        if (targetExecutor == null) {
            releaseAllTracks()
            return
        }
        try {
            targetExecutor.execute { releaseAllTracks() }
        } catch (ignored: RejectedExecutionException) {
            releaseAllTracks()
        } finally {
            targetExecutor.shutdown()
        }
    }

    private fun obtainExecutor(): ExecutorService? = synchronized(lock) {
        if (released.get()) return null
        executor ?: Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, THREAD_NAME).apply { isDaemon = true }
        }.also { executor = it }
    }

    private fun playOnAudioThread(sound: TactileSound) {
        if (released.get()) return
        try {
            val track = tracks[sound] ?: buildStaticTrack(sound)?.also { tracks[sound] = it } ?: return
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.stop()
            }
            track.reloadStaticData()
            track.play()
        } catch (ignored: RuntimeException) {
            SafeLogger.d(TAG) { "Tactile sound playback unavailable for $sound (${ignored.javaClass.simpleName})" }
        }
    }

    private fun buildStaticTrack(sound: TactileSound): AudioTrack? {
        val pcm = TactileWaveformSynth.synthesize(sound, TactileWaveformSynth.DEFAULT_SAMPLE_RATE)
        val bufferBytes = pcm.size * Short.SIZE_BYTES
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(TactileWaveformSynth.DEFAULT_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(bufferBytes)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }
        val written = track.write(pcm, 0, pcm.size)
        if (written < 0) {
            track.release()
            return null
        }
        return track
    }

    private fun releaseAllTracks() {
        val iterator = tracks.values.iterator()
        while (iterator.hasNext()) {
            val track = iterator.next()
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
                track.release()
            } catch (ignored: RuntimeException) {
                SafeLogger.d(TAG) { "Ignoring tactile AudioTrack release failure (${ignored.javaClass.simpleName})" }
            }
            iterator.remove()
        }
    }

    private companion object {
        const val TAG = "AetherSound"
        const val THREAD_NAME = "aether-tactile-audio"
    }
}

val LocalAetherSoundEffects = staticCompositionLocalOf<AetherSoundEffects> { NoOpAetherSoundEffects }

/** Remembers a lifecycle-safe tactile sound player bound to the user's opt-in [enabled] preference. */
@Composable
fun rememberAetherSoundEffects(enabled: Boolean): AetherSoundEffects {
    val effects = remember(enabled) {
        if (enabled) AndroidAetherSoundEffects(enabled = true) else NoOpAetherSoundEffects
    }
    DisposableEffect(effects) {
        onDispose { effects.release() }
    }
    return effects
}
