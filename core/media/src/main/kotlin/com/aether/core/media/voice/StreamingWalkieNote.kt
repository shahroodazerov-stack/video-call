package com.aether.core.media.voice

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * One live-streaming chunk of an ultra-low-bitrate Walkie Note (`~250 B` = `1.5–4 s` of Codec2
 * `450/700C` or built-in `LPC-10 1280` speech).
 *
 * Receiver playback begins immediately as soon as `chunkIndex == 0` arrives — even while the
 * sender is still recording or while remaining chunks trickle across a `320 b/s` blackout!
 */
data class WalkieNoteChunk(
    val noteId: ByteArray,
    val chunkIndex: Int,
    val isFinal: Boolean,
    val superframesPayload: ByteArray,
) {
    fun encode(): ByteArray {
        require(noteId.size == 16) { "noteId must be 16 bytes" }
        val buf = ByteBuffer.allocate(HEADER_LEN + superframesPayload.size)
        buf.put(VERSION.toByte())
        buf.put(if (isFinal) 1.toByte() else 0.toByte())
        buf.put(noteId)
        buf.putShort((chunkIndex and 0xFFFF).toShort())
        buf.put(superframesPayload)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WalkieNoteChunk) return false
        return noteId.contentEquals(other.noteId) &&
            chunkIndex == other.chunkIndex &&
            isFinal == other.isFinal &&
            superframesPayload.contentEquals(other.superframesPayload)
    }

    override fun hashCode(): Int {
        var r = noteId.contentHashCode()
        r = 31 * r + chunkIndex
        r = 31 * r + isFinal.hashCode()
        r = 31 * r + superframesPayload.contentHashCode()
        return r
    }

    companion object {
        const val VERSION: Int = 1
        const val HEADER_LEN: Int = 20
        const val TARGET_CHUNK_BYTES: Int = 250

        fun decode(raw: ByteArray): WalkieNoteChunk {
            require(raw.size >= HEADER_LEN) { "truncated walkie chunk" }
            val buf = ByteBuffer.wrap(raw)
            val version = buf.get().toInt() and 0xFF
            require(version == VERSION) { "unsupported walkie chunk version $version" }
            val isFinal = buf.get().toInt() != 0
            val id = ByteArray(16).also { buf.get(it) }
            val idx = buf.short.toInt() and 0xFFFF
            val body = ByteArray(buf.remaining()).also { buf.get(it) }
            return WalkieNoteChunk(id, idx, isFinal, body)
        }
    }
}

/**
 * Sender-side live walkie-note streamer: encodes incoming 8 kHz mono PCM via [UltraLowVoiceEngine]
 * and flushes compact `~250 B` [WalkieNoteChunk]s while the user is still speaking.
 */
class StreamingWalkieNoteEncoder(
    private val noteId: ByteArray,
    private val engine: UltraLowVoiceEngine = UltraLowVoiceEngine(VoiceCodecTier.CODEC2_450),
    private val targetChunkBytes: Int = WalkieNoteChunk.TARGET_CHUNK_BYTES,
) {
    private val pending = ByteArrayOutputStream()
    private var nextIndex = 0

    /** Feeds one PCM block (e.g. `200–400 ms` @ 8 kHz); returns zero or more ready chunks to send immediately. */
    fun feedPcm(pcm8k: ShortArray): List<WalkieNoteChunk> {
        val superframe = engine.encodeSuperframe(pcm8k).wireBytes
        writeLengthPrefixed(pending, superframe)
        val out = mutableListOf<WalkieNoteChunk>()
        if (pending.size() >= targetChunkBytes) {
            out += WalkieNoteChunk(
                noteId = noteId.copyOf(),
                chunkIndex = nextIndex++,
                isFinal = false,
                superframesPayload = pending.toByteArray(),
            )
            pending.reset()
        }
        return out
    }

    /** Flushes any remaining audio and emits the final chunk (`isFinal = true`). */
    fun finish(): WalkieNoteChunk {
        val bytes = pending.toByteArray()
        pending.reset()
        return WalkieNoteChunk(
            noteId = noteId.copyOf(),
            chunkIndex = nextIndex++,
            isFinal = true,
            superframesPayload = bytes,
        )
    }

    private fun writeLengthPrefixed(out: ByteArrayOutputStream, bytes: ByteArray) {
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }
}

/**
 * Receiver-side progressive walkie-note decoder: starts yielding playable 8 kHz PCM immediately as
 * soon as chunk `0` (`~250 B`) arrives, tolerating out-of-order delivery across blackout links.
 */
class StreamingWalkieNoteDecoder(
    private val engine: UltraLowVoiceEngine = UltraLowVoiceEngine(VoiceCodecTier.CODEC2_450),
) {
    private val reorderBuffer = mutableMapOf<Int, WalkieNoteChunk>()
    private var nextPlayableIndex = 0
    var completed: Boolean = false
        private set

    /**
     * Accepts an arriving [WalkieNoteChunk] and immediately returns all contiguous decoded 8 kHz PCM
     * samples ready for playback (non-empty as soon as chunk `0` arrives!).
     */
    fun acceptChunk(chunk: WalkieNoteChunk): ShortArray {
        if (chunk.chunkIndex < nextPlayableIndex) return ShortArray(0)
        reorderBuffer[chunk.chunkIndex] = chunk
        val playable = mutableListOf<ShortArray>()
        while (true) {
            val next = reorderBuffer.remove(nextPlayableIndex) ?: break
            nextPlayableIndex++
            decodeSuperframeBatch(next.superframesPayload, playable)
            if (next.isFinal) {
                completed = true
                break
            }
        }
        val totalSamples = playable.sumOf { it.size }
        val merged = ShortArray(totalSamples)
        var off = 0
        for (block in playable) {
            block.copyInto(merged, off)
            off += block.size
        }
        return merged
    }

    private fun decodeSuperframeBatch(payload: ByteArray, out: MutableList<ShortArray>) {
        var pos = 0
        while (pos + 2 <= payload.size) {
            val len = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
            pos += 2
            if (len <= 0 || pos + len > payload.size) break
            val frameBytes = payload.copyOfRange(pos, pos + len)
            pos += len
            out += engine.decodeSuperframe(frameBytes)
        }
    }
}
