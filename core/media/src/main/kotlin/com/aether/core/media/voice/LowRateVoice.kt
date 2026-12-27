package com.aether.core.media.voice

import com.aether.core.media.transcription.AudioPcmDecoder
import java.io.File
import java.nio.ByteBuffer

/** Experimental local codec. Only pass authenticated objects to decode. Never infer capability from file size. */
object LowRateVoice {
    const val MIME = "application/x-aether-codec2"
    const val EXTENSION = "ac2"
    private const val VERSION = 1
    private const val HEADER = 6
    private const val RATE = 8_000
    private const val LIMIT = RATE * 60
    const val MAX_BYTES = HEADER + LIMIT / 320 * 7
    val available by lazy {
        try {
            System.loadLibrary("aether_note")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    enum class Mode(val code: Int) { LOW(8), HIGH(4) }

    private external fun pack(mode: Int, pcm: ShortArray): ByteArray?

    private external fun unpack(mode: Int, samples: Int, data: ByteArray): ShortArray?

    suspend fun encode(file: File, mode: Mode): ByteArray? {
        if (!available) return null
        val pcm = ShortArray(LIMIT)
        var count = 0
        AudioPcmDecoder(RATE).decode(file) { block ->
            require(block.size <= LIMIT - count)
            block.copyInto(pcm, count)
            count += block.size
        }
        val frames = pack(mode.code, pcm.copyOf(count)) ?: return null
        return ByteBuffer.allocate(HEADER + frames.size)
            .put(VERSION.toByte()).put(mode.code.toByte()).putInt(count).put(frames).array()
    }

    fun decode(bytes: ByteArray): ShortArray? {
        if (!available || bytes.size !in (HEADER + 1)..MAX_BYTES) return null
        val input = ByteBuffer.wrap(bytes)
        if (input.get().toInt() != VERSION) return null
        return unpack(input.get().toInt(), input.int, bytes.copyOfRange(HEADER, bytes.size))
    }
}
