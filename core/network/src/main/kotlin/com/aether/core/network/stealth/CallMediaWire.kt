package com.aether.core.network.stealth

import java.nio.ByteBuffer
import kotlinx.coroutines.flow.Flow

/**
 * Byte-for-byte Kotlin wire codec for `MuxKind::CallMedia` (`0x0e`), matching
 * `backend-rs/crates/stealth/src/call.rs`.
 *
 * All media frames carry an ephemeral random 16-byte `callId` (zero user identity metadata),
 * a room/participant slot ready for future 2–6 person stealth rooms, and SFrame/Double-Ratchet
 * encrypted payloads.
 */
object CallMediaWire {
    const val VERSION: Int = 1
    const val HEADER_LEN: Int = 24
    const val MAX_PAYLOAD: Int = 14_000
    const val MUX_KIND_CALL_MEDIA: Int = 0x0E

    const val FLAG_RELIABLE_CONTROL: Int = 0x01
    const val FLAG_KEYFRAME: Int = 0x02
    const val FLAG_SILENCE_DTX: Int = 0x04
    const val FLAG_CONSTANT_COVER: Int = 0x08

    const val SETUP_FLAG_VIDEO: Int = 0x01
    const val SETUP_FLAG_STEALTH_ONLY: Int = 0x02
    const val SETUP_FLAG_HAS_PORTRAIT_HASH: Int = 0x04
    const val SETUP_FLAG_CONSTANT_CADENCE: Int = 0x08

    const val CAP_OPUS: Int = 1 shl 0
    const val CAP_CODEC2_1300: Int = 1 shl 1
    const val CAP_CODEC2_700C: Int = 1 shl 2
    const val CAP_CODEC2_450: Int = 1 shl 3
    const val CAP_LPC10: Int = 1 shl 4
    const val CAP_SEMANTIC_FA: Int = 1 shl 5
    const val CAP_SEMANTIC_EN: Int = 1 shl 6
    const val CAP_FACE_MESH: Int = 1 shl 7
    const val CAP_SURROUNDINGS_ROI: Int = 1 shl 8
    const val CAP_NEURAL_ENHANCER: Int = 1 shl 9
}

enum class CallMediaKind(val code: Int, val isControlPriority: Boolean) {
    SETUP_OFFER(0x01, true),
    SETUP_ACCEPT(0x02, true),
    SETUP_HANGUP(0x03, true),
    GEAR_HINT(0x04, true),
    VOICE_CODEC2(0x10, false),
    VOICE_LPC10(0x11, false),
    VOICE_OPUS(0x12, false),
    SEMANTIC_SPEECH(0x13, false),
    FACE_MESH(0x20, false),
    SURROUNDINGS_ROI(0x21, false),
    ROI_REQUEST(0x22, true),
    PORTRAIT_CHUNK(0x23, true),
    REALITY_SNAPSHOT(0x24, true),
    WALKIE_CHUNK(0x30, true),
    COVER_PAD(0x3F, false),
    ;

    companion object {
        fun fromCode(code: Int): CallMediaKind? = entries.firstOrNull { it.code == (code and 0xFF) }
    }
}

data class CallMediaPacket(
    val flags: Int,
    val callId: ByteArray,
    val roomSlot: Int = 0,
    val senderSlot: Int = 0,
    val mediaKind: CallMediaKind,
    val seq: Int,
    val tsMsDelta: Int,
    val payload: ByteArray,
) {
    val isControl: Boolean
        get() = (flags and CallMediaWire.FLAG_RELIABLE_CONTROL) != 0 || mediaKind.isControlPriority

    fun encode(): ByteArray {
        require(callId.size == 16) { "callId must be 16 bytes" }
        require(roomSlot in 0..6 && senderSlot in 0..5) { "slot out of range" }
        require(payload.size <= CallMediaWire.MAX_PAYLOAD) { "call media payload too large" }
        val buf = ByteBuffer.allocate(CallMediaWire.HEADER_LEN + payload.size)
        buf.put(((CallMediaWire.VERSION shl 4) or (flags and 0x0F)).toByte())
        buf.put(callId)
        buf.put(roomSlot.toByte())
        buf.put(senderSlot.toByte())
        buf.put(mediaKind.code.toByte())
        buf.putShort((seq and 0xFFFF).toShort())
        buf.putShort((tsMsDelta and 0xFFFF).toShort())
        buf.put(payload)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CallMediaPacket) return false
        return flags == other.flags &&
            callId.contentEquals(other.callId) &&
            roomSlot == other.roomSlot &&
            senderSlot == other.senderSlot &&
            mediaKind == other.mediaKind &&
            seq == other.seq &&
            tsMsDelta == other.tsMsDelta &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var r = flags
        r = 31 * r + callId.contentHashCode()
        r = 31 * r + roomSlot
        r = 31 * r + senderSlot
        r = 31 * r + mediaKind.hashCode()
        r = 31 * r + seq
        r = 31 * r + tsMsDelta
        r = 31 * r + payload.contentHashCode()
        return r
    }

    companion object {
        fun decode(bytes: ByteArray): CallMediaPacket {
            require(bytes.size >= CallMediaWire.HEADER_LEN) { "truncated call media header" }
            val buf = ByteBuffer.wrap(bytes)
            val vf = buf.get().toInt() and 0xFF
            val version = vf ushr 4
            require(version == CallMediaWire.VERSION) { "unsupported call media version: $version" }
            val flags = vf and 0x0F
            val callId = ByteArray(16).also { buf.get(it) }
            val roomSlot = buf.get().toInt() and 0xFF
            val senderSlot = buf.get().toInt() and 0xFF
            require(roomSlot in 0..6 && senderSlot in 0..5) { "invalid call participant slot" }
            val kind = CallMediaKind.fromCode(buf.get().toInt() and 0xFF)
                ?: throw IllegalArgumentException("unknown call media kind")
            val seq = buf.short.toInt() and 0xFFFF
            val tsMsDelta = buf.short.toInt() and 0xFFFF
            val payloadLen = buf.remaining()
            require(payloadLen <= CallMediaWire.MAX_PAYLOAD) { "call media payload exceeds limit" }
            val payload = ByteArray(payloadLen).also { buf.get(it) }
            return CallMediaPacket(
                flags = flags,
                callId = callId,
                roomSlot = roomSlot,
                senderSlot = senderSlot,
                mediaKind = kind,
                seq = seq,
                tsMsDelta = tsMsDelta,
                payload = payload,
            )
        }
    }
}

/** 1-RTT binary call setup payload (< 200 B total including [CallMediaPacket] header). */
data class CallSetupPayload(
    val flags: Int,
    val codecCaps: Int,
    val initialGear: Int,
    val portraitSha256: ByteArray?,
    val sealedKeyBundle: ByteArray,
) {
    fun encode(): ByteArray {
        require(initialGear in 1..5) { "initialGear must be in 1..5" }
        require(portraitSha256 == null || portraitSha256.size == 32) { "portraitSha256 must be 32 bytes" }
        require(sealedKeyBundle.size <= 1024) { "sealedKeyBundle too large" }
        val wireFlags = (flags and CallMediaWire.SETUP_FLAG_HAS_PORTRAIT_HASH.inv()) or
            if (portraitSha256 != null) CallMediaWire.SETUP_FLAG_HAS_PORTRAIT_HASH else 0
        val size = 6 + (if (portraitSha256 != null) 32 else 0) + sealedKeyBundle.size
        val buf = ByteBuffer.allocate(size)
        buf.put(wireFlags.toByte())
        buf.putShort((codecCaps and 0xFFFF).toShort())
        buf.put(initialGear.toByte())
        if (portraitSha256 != null) buf.put(portraitSha256)
        buf.putShort(sealedKeyBundle.size.toShort())
        buf.put(sealedKeyBundle)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CallSetupPayload) return false
        return flags == other.flags &&
            codecCaps == other.codecCaps &&
            initialGear == other.initialGear &&
            (portraitSha256?.contentEquals(other.portraitSha256) ?: (other.portraitSha256 == null)) &&
            sealedKeyBundle.contentEquals(other.sealedKeyBundle)
    }

    override fun hashCode(): Int {
        var r = flags
        r = 31 * r + codecCaps
        r = 31 * r + initialGear
        r = 31 * r + (portraitSha256?.contentHashCode() ?: 0)
        r = 31 * r + sealedKeyBundle.contentHashCode()
        return r
    }

    companion object {
        fun decode(bytes: ByteArray): CallSetupPayload {
            require(bytes.size >= 6) { "truncated call setup payload" }
            val buf = ByteBuffer.wrap(bytes)
            val rawFlags = buf.get().toInt() and 0xFF
            val codecCaps = buf.short.toInt() and 0xFFFF
            val initialGear = buf.get().toInt() and 0xFF
            require(initialGear in 1..5) { "invalid initialGear: $initialGear" }
            val hasHash = (rawFlags and CallMediaWire.SETUP_FLAG_HAS_PORTRAIT_HASH) != 0
            val hash = if (hasHash) {
                require(buf.remaining() >= 34) { "truncated portrait hash" }
                ByteArray(32).also { buf.get(it) }
            } else {
                null
            }
            require(buf.remaining() >= 2) { "truncated key bundle length" }
            val keyLen = buf.short.toInt() and 0xFFFF
            require(keyLen <= 1024 && buf.remaining() == keyLen) { "invalid sealed key bundle length" }
            val keyBundle = ByteArray(keyLen).also { buf.get(it) }
            return CallSetupPayload(
                flags = rawFlags and CallMediaWire.SETUP_FLAG_HAS_PORTRAIT_HASH.inv(),
                codecCaps = codecCaps,
                initialGear = initialGear,
                portraitSha256 = hash,
                sealedKeyBundle = keyBundle,
            )
        }
    }
}

/** 6-byte normalized Tap-to-Sharpen Region-of-Interest request (`0..255` -> `0.0..1.0`). */
data class RoiRequestPayload(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val qualityBoost: Int,
    val ttlSeconds: Int,
) {
    fun encode(): ByteArray = byteArrayOf(
        (x and 0xFF).toByte(),
        (y and 0xFF).toByte(),
        (width and 0xFF).toByte(),
        (height and 0xFF).toByte(),
        (qualityBoost and 0xFF).toByte(),
        (ttlSeconds and 0xFF).toByte(),
    )

    companion object {
        fun decode(bytes: ByteArray): RoiRequestPayload {
            require(bytes.size == 6) { "roi request must be 6 bytes" }
            return RoiRequestPayload(
                x = bytes[0].toInt() and 0xFF,
                y = bytes[1].toInt() and 0xFF,
                width = bytes[2].toInt() and 0xFF,
                height = bytes[3].toInt() and 0xFF,
                qualityBoost = bytes[4].toInt() and 0xFF,
                ttlSeconds = bytes[5].toInt() and 0xFF,
            )
        }
    }
}

/** Transport-agnostic ephemeral real-time call channel backed by `StealthConnector` or local test pipe. */
interface StealthCallChannel {
    val incomingPackets: Flow<CallMediaPacket>
    suspend fun sendPacket(packet: CallMediaPacket): Boolean
}
