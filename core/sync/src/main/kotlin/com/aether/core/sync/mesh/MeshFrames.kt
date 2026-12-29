package com.aether.core.sync.mesh

import com.aether.core.common.id.Ulid
import java.nio.ByteBuffer

/**
 * Mesh wire frames (one per Nearby / RFCOMM / Wi-Fi Direct payload):
 * ```
 * HELLO      [0x01][16 user ULID][4 device id]
 * ENVELOPE   [0x02][EncryptedMessage protobuf]
 * BLOB_CHUNK [0x03][16 transfer id][2 index][2 count][2 media-id length][media id][chunk]
 * DTN_BUNDLE [0x04][16 bundle id][16 recipient ULID][4 device][8 expires_at][1 hop][1 max_hops][envelope]
 * ```
 * Blobs are already-encrypted media (voice notes sealed with their per-attachment media key), split into
 * chunks that fit [MeshTransport.MAX_PAYLOAD].
 */
internal sealed interface MeshFrame {
    data class Hello(val user: Ulid, val device: Int) : MeshFrame

    class Envelope(val encryptedMessage: ByteArray) : MeshFrame

    class BlobChunk(val transferId: Ulid, val index: Int, val count: Int, val mediaId: ByteArray, val data: ByteArray) : MeshFrame

    class Dtn(val bundle: DtnBundle) : MeshFrame

    companion object {
        const val HELLO: Byte = 1
        const val ENVELOPE: Byte = 2
        const val BLOB_CHUNK: Byte = 3
        const val DTN_BUNDLE: Byte = 4
        private const val ULID_BYTES = 16
        private const val SHORT_MASK = 0xFFFF
        private const val BYTE_MASK = 0xFF
        private const val BLOB_HEADER = 1 + ULID_BYTES + 2 + 2 + 2
        private const val DTN_HEADER = 1 + ULID_BYTES + ULID_BYTES + Int.SIZE_BYTES + Long.SIZE_BYTES + 2
        const val MAX_MEDIA_ID = 64

        /** Chunk payload size that keeps every BLOB_CHUNK frame within the transport limit. */
        const val CHUNK_DATA = MeshTransport.MAX_PAYLOAD - BLOB_HEADER - MAX_MEDIA_ID

        /** Maximum encrypted envelope size that fits inside one DTN_BUNDLE mesh frame. */
        const val MAX_DTN_ENVELOPE = MeshTransport.MAX_PAYLOAD - DTN_HEADER

        fun encode(frame: MeshFrame): ByteArray = when (frame) {
            is Hello -> ByteBuffer.allocate(1 + ULID_BYTES + Int.SIZE_BYTES)
                .put(HELLO)
                .put(frame.user.toBytes())
                .putInt(frame.device)
                .array()
            is Envelope -> byteArrayOf(ENVELOPE) + frame.encryptedMessage
            is BlobChunk -> ByteBuffer.allocate(BLOB_HEADER + frame.mediaId.size + frame.data.size)
                .put(BLOB_CHUNK)
                .put(frame.transferId.toBytes())
                .putShort(frame.index.toShort())
                .putShort(frame.count.toShort())
                .putShort(frame.mediaId.size.toShort())
                .put(frame.mediaId)
                .put(frame.data)
                .array()
            is Dtn -> encodeDtn(frame.bundle)
        }

        /** Returns null for malformed or unknown frames (a hostile peer can send anything). */
        fun decode(bytes: ByteArray): MeshFrame? {
            if (bytes.isEmpty()) return null
            val buf = ByteBuffer.wrap(bytes, 1, bytes.size - 1)
            return when (bytes[0]) {
                HELLO -> if (buf.remaining() != ULID_BYTES + Int.SIZE_BYTES) null else Hello(ulid(buf), buf.int)
                ENVELOPE -> Envelope(bytes.copyOfRange(1, bytes.size))
                BLOB_CHUNK -> decodeChunk(buf)
                DTN_BUNDLE -> decodeDtn(buf)
                else -> null
            }
        }

        private fun encodeDtn(bundle: DtnBundle): ByteArray = ByteBuffer
            .allocate(DTN_HEADER + bundle.encryptedEnvelope.size)
            .put(DTN_BUNDLE)
            .put(bundle.bundleId.toBytes())
            .put(bundle.recipientUser.toBytes())
            .putInt(bundle.recipientDevice)
            .putLong(bundle.expiresAtMillis)
            .put(bundle.hopCount.toByte())
            .put(bundle.maxHops.toByte())
            .put(bundle.encryptedEnvelope)
            .array()

        private fun decodeChunk(buf: ByteBuffer): BlobChunk? {
            if (buf.remaining() < BLOB_HEADER - 1) return null
            val transfer = ulid(buf)
            val index = buf.short.toInt() and SHORT_MASK
            val count = buf.short.toInt() and SHORT_MASK
            val idLen = buf.short.toInt() and SHORT_MASK
            val invalid = idLen == 0 || idLen > MAX_MEDIA_ID || buf.remaining() < idLen || count == 0 || index >= count
            if (invalid) return null
            val mediaId = ByteArray(idLen).also { buf.get(it) }
            val data = ByteArray(buf.remaining()).also { buf.get(it) }
            return BlobChunk(transfer, index, count, mediaId, data)
        }

        private fun decodeDtn(buf: ByteBuffer): Dtn? {
            if (buf.remaining() < DTN_HEADER) return null
            val bundleId = ulid(buf)
            val recipientUser = ulid(buf)
            val recipientDevice = buf.int
            val expiresAtMillis = buf.long
            val hopCount = buf.get().toInt() and BYTE_MASK
            val maxHops = buf.get().toInt() and BYTE_MASK
            val payloadSize = buf.remaining()
            val invalid = recipientDevice < 0 || maxHops == 0 || hopCount > maxHops || payloadSize == 0 || payloadSize > MAX_DTN_ENVELOPE
            if (invalid) return null
            val payload = ByteArray(payloadSize).also { buf.get(it) }
            return Dtn(DtnBundle(bundleId, recipientUser, recipientDevice, expiresAtMillis, hopCount, maxHops, payload))
        }

        private fun ulid(buf: ByteBuffer): Ulid = Ulid.fromBytes(ByteArray(ULID_BYTES).also { buf.get(it) })
    }
}
