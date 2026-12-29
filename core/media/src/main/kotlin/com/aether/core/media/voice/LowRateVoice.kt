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

    enum class Mode(val code: Int, val bytesPerFrame: Int, val nominalBps: Int) {
        ULTRA_LOW(10, 3, 450),
        LOW(8, 4, 700),
        HIGH(4, 7, 1300),
    }

    const val FRAME_SAMPLES: Int = 320

    private external fun pack(mode: Int, pcm: ShortArray): ByteArray?

    private external fun unpack(mode: Int, samples: Int, data: ByteArray): ShortArray?

    private external fun streamOpen(mode: Int): Long

    private external fun streamEncode(handle: Long, pcm: ShortArray): ByteArray?

    private external fun streamDecode(handle: Long, data: ByteArray): ShortArray?

    private external fun streamClose(handle: Long)

    /** Stateful live-streaming Codec2 handle for 8 kHz mono 40 ms (`320`-sample) frames. */
    class Stream internal constructor(val mode: Mode, private var handle: Long) : AutoCloseable {
        @Synchronized
        fun encodeFrames(pcm: ShortArray): ByteArray? {
            if (handle == 0L || pcm.isEmpty() || pcm.size % FRAME_SAMPLES != 0) return null
            return streamEncode(handle, pcm)
        }

        @Synchronized
        fun decodeFrames(encoded: ByteArray): ShortArray? {
            if (handle == 0L || encoded.isEmpty() || encoded.size % mode.bytesPerFrame != 0) return null
            return streamDecode(handle, encoded)
        }

        @Synchronized
        override fun close() {
            if (handle != 0L) {
                streamClose(handle)
                handle = 0L
            }
        }
    }

    fun openStream(mode: Mode): Stream? {
        if (!available) return null
        val h = streamOpen(mode.code)
        return if (h != 0L) Stream(mode, h) else null
    }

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
