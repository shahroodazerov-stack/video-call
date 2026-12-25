package com.aether.core.webrtc.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import com.aether.core.common.log.SafeLogger
import com.aether.core.webrtc.screenshare.ScreenAudioMixer
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import livekit.org.webrtc.AudioSource
import livekit.org.webrtc.DefaultVideoDecoderFactory
import livekit.org.webrtc.DefaultVideoEncoderFactory
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.ExternalAudioProcessingFactory
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.audio.JavaAudioDeviceModule

/**
 * Owns the process-wide libwebrtc [PeerConnectionFactory] for 1:1 P2P calls (Phase 141). It uses the prefixed
 * libwebrtc bundled with the LiveKit SDK so only one native WebRTC library ships in the APK.
 *
 * - Video: hardware-first [DefaultVideoEncoderFactory] / [DefaultVideoDecoderFactory] (MediaCodec with libvpx/libaom
 *   software fallback), H.264 High profile enabled.
 * - Audio: [JavaAudioDeviceModule] on the low-latency (AAudio) path with `VOICE_COMMUNICATION` capture so the
 *   platform routes through the telephony audio HAL; AEC3/AGC2/NS run in libwebrtc's APM.
 * - Capture post-processing: an [ExternalAudioProcessingFactory] whose processor is swapped at runtime by the noise
 *   suppression modes (Phase 151) and observed by live captions (Phase 157).
 */
@Singleton
class PeerConnectionFactoryProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val config: AudioProcessingConfig,
    private val audioTaps: CallAudioTaps,
) {
    private val lock = Any()

    /** System-audio mixer for screen sharing (Phase 155), installed on the ADM's capture path. */
    val screenAudioMixer = ScreenAudioMixer()
    private var state: FactoryState? = null

    /** Shared EGL context for encoders, decoders and renderers. */
    val eglBase: EglBase get() = obtain().eglBase

    val factory: PeerConnectionFactory get() = obtain().factory

    val audioDeviceModule: JavaAudioDeviceModule get() = obtain().adm

    /** Capture post-processing hook (noise suppression). */
    val audioProcessing: ExternalAudioProcessingFactory get() = obtain().processing

    /** Creates a microphone source with the APM constraints of [apm] (default: the injected config). */
    fun createAudioSource(apm: AudioProcessingConfig = config): AudioSource {
        val constraints = MediaConstraints()
        apm.sourceConstraints().forEach { (k, v) -> constraints.mandatory.add(MediaConstraints.KeyValuePair(k, v)) }
        return factory.createAudioSource(constraints)
    }

    /**
     * Releases native resources; the next access re-creates them. The audio processing hook is not destroyed: libwebrtc
     * keeps one per process, shared with every LiveKit room, and [ExternalAudioProcessingFactory.destroy] frees it
     * without forgetting it, so the next call to use or destroy it crashes the process.
     */
    fun release() = synchronized(lock) {
        state?.let {
            it.factory.dispose()
            it.adm.release()
            it.eglBase.release()
        }
        state = null
    }

    private fun obtain(): FactoryState = synchronized(lock) { state ?: create().also { state = it } }

    private fun create(): FactoryState {
        initializeGlobals(context)
        val egl = EglBase.create()
        val adm = JavaAudioDeviceModule.builder(context)
            .setUseLowLatency(config.lowLatency)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(config.useHardwareAec(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()))
            .setUseHardwareNoiseSuppressor(config.useHardwareNs(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()))
            .setUseStereoOutput(config.stereoOutput)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setPlaybackSamplesReadyCallback { samples -> audioTaps.onPlayback(samples.sampleRate, samples.channelCount, samples.data) }
            .setAudioBufferCallback(screenAudioMixer)
            .setAudioRecordErrorCallback(AudioErrorLogger)
            .setAudioTrackErrorCallback(AudioErrorLogger)
            .createAudioDeviceModule()
        val processing = ExternalAudioProcessingFactory()
        val factory = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setAudioDeviceModule(adm)
            .setAudioProcessingFactory(processing)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        SafeLogger.i(TAG) { "PeerConnectionFactory ready (lowLatency=${config.lowLatency})" }
        return FactoryState(egl, adm, processing, factory)
    }

    private class FactoryState(
        val eglBase: EglBase,
        val adm: JavaAudioDeviceModule,
        val processing: ExternalAudioProcessingFactory,
        val factory: PeerConnectionFactory,
    )

    companion object {
        private const val TAG = "PcFactory"

        @Volatile
        private var initialized = false

        /** One-time libwebrtc global initialisation (native library + field trials). */
        fun initializeGlobals(context: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setFieldTrials(FieldTrials.aetherDefaults().asString())
                        .setEnableInternalTracer(false)
                        .createInitializationOptions(),
                )
                initialized = true
            }
        }
    }
}

private object AudioErrorLogger : JavaAudioDeviceModule.AudioRecordErrorCallback, JavaAudioDeviceModule.AudioTrackErrorCallback {
    private const val TAG = "CallAudio"

    override fun onWebRtcAudioRecordInitError(errorMessage: String?) = SafeLogger.e(TAG) { "record init: $errorMessage" }

    override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?, errorMessage: String?) =
        SafeLogger.e(TAG) { "record start $errorCode: $errorMessage" }

    override fun onWebRtcAudioRecordError(errorMessage: String?) = SafeLogger.e(TAG) { "record: $errorMessage" }

    override fun onWebRtcAudioTrackInitError(errorMessage: String?) = SafeLogger.e(TAG) { "track init: $errorMessage" }

    override fun onWebRtcAudioTrackStartError(errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?, errorMessage: String?) =
        SafeLogger.e(TAG) { "track start $errorCode: $errorMessage" }

    override fun onWebRtcAudioTrackError(errorMessage: String?) = SafeLogger.e(TAG) { "track: $errorMessage" }
}
