package com.aether.app.calls

import com.aether.core.media.voice.UltraLowVoiceEngine
import com.aether.core.media.voice.VoiceCodecTier
import com.aether.core.network.stealth.CallMediaKind
import com.aether.core.webrtc.ultralow.UltraLowVoiceBridge

/**
 * Concrete `:app` bridge connecting `:core:media`'s [UltraLowVoiceEngine] (streaming Codec2
 * `450 / 700C / 1300` + built-in pure-Kotlin `LPC-10 1280 / 1600`) to `:core:webrtc`'s
 * `StealthCallSession` without violating module boundaries.
 */
class UltraLowVoiceBridgeImpl(
    private val engine: UltraLowVoiceEngine = UltraLowVoiceEngine(VoiceCodecTier.CODEC2_1300),
) : UltraLowVoiceBridge, AutoCloseable {
    override val activeVoiceKind: CallMediaKind
        get() = if (engine.activeTier.isCodec2) CallMediaKind.VOICE_CODEC2 else CallMediaKind.VOICE_LPC10

    override fun encodeSuperframe(pcm8k: ShortArray, lowBitrate: Boolean): Pair<ByteArray, Boolean> {
        val target = if (lowBitrate) VoiceCodecTier.CODEC2_700C else VoiceCodecTier.CODEC2_1300
        engine.setTier(target)
        val result = engine.encodeSuperframe(pcm8k)
        return result.wireBytes to result.allSilent
    }

    override fun decodeSuperframe(kind: CallMediaKind, payload: ByteArray): ShortArray =
        engine.decodeSuperframe(payload)

    override fun close() {
        engine.close()
    }
}
