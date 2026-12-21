package com.aether.core.sync.outbox

import com.aether.core.common.id.Ulid
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Phase 079 — several queued messages to the same recipients sealed as ONE envelope (the offline backlog flush).
 * The burst is compressed as a whole before encryption, which is where the chat_v1 dictionary reaches its
 * ≥ 55 % savings (single short messages are below the 48-byte compression threshold), and the radio wakes for
 * one frame instead of dozens.
 *
 * Plaintext layout (before dictionary compression):
 * ```
 * [0x00 marker][0x01 version][count: u16] then count × ([16-byte message ULID][length: u32][serialized Content])
 * ```
 * A burst of one lets a message travel under an envelope id other than its own (a resend, which the relay would
 * otherwise drop as a duplicate).
 *
 * 0x00 can never start a serialized `Content` (protobuf field number 0 is invalid; an empty `Content` is zero
 * bytes), so receivers tell bursts from single messages unambiguously.
 */
object EnvelopeBurst {
    const val MARKER: Byte = 0
    const val VERSION: Byte = 1
    const val MAX_ITEMS = 64

    /** Upper bound of one burst's uncompressed plaintext. */
    const val MAX_BYTES = 48 * 1024
    private const val ULID_BYTES = 16
    private const val HEADER = 4
    private const val ITEM_HEADER = ULID_BYTES + Int.SIZE_BYTES
    private const val HASH_BYTES = 10
    private const val TIME_BYTES = 6

    class Item(val id: Ulid, val content: ByteArray)

    fun encodedSize(contents: List<ByteArray>): Int = HEADER + contents.sumOf { ITEM_HEADER + it.size }

    fun encode(items: List<Item>): ByteArray {
        require(items.size in 1..MAX_ITEMS) { "a burst carries 1..$MAX_ITEMS messages" }
        val out = ByteArrayOutputStream(encodedSize(items.map { it.content }))
        out.write(byteArrayOf(MARKER, VERSION) + ByteBuffer.allocate(2).putShort(items.size.toShort()).array())
        items.forEach { item ->
            out.write(item.id.toBytes())
            out.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(item.content.size).array())
            out.write(item.content)
        }
        return out.toByteArray()
    }

    fun isBurst(plaintext: ByteArray): Boolean = plaintext.size >= HEADER && plaintext[0] == MARKER

    @Throws(IOException::class)
    fun decode(plaintext: ByteArray): List<Item> {
        if (!isBurst(plaintext) || plaintext[1] != VERSION) throw IOException("not a version-1 burst")
        val buf = ByteBuffer.wrap(plaintext, 2, plaintext.size - 2)
        val count = buf.short.toInt() and 0xFFFF
        if (count !in 1..MAX_ITEMS) throw IOException("bad burst size $count")
        return List(count) {
            if (buf.remaining() < ITEM_HEADER) throw IOException("truncated burst")
            val id = Ulid.fromBytes(ByteArray(ULID_BYTES).also { buf.get(it) })
            val length = buf.int
            if (length < 0 || length > buf.remaining()) throw IOException("truncated burst item")
            Item(id, ByteArray(length).also { buf.get(it) })
        }.also { if (buf.hasRemaining()) throw IOException("trailing bytes after burst") }
    }

    /**
     * Relay id of a burst: the first member's timestamp + 80 bits of SHA-256 over all member ids. A retry of the same
     * composition reuses the id (the relay de-duplicates it); a different composition gets a new id, and receivers
     * drop members they already stored by their own ids.
     */
    fun burstId(members: List<Ulid>): Ulid {
        val digest = MessageDigest.getInstance("SHA-256")
        members.forEach { digest.update(it.toBytes()) }
        val hash = digest.digest()
        val bytes = members.first().toBytes().copyOf()
        hash.copyInto(bytes, destinationOffset = TIME_BYTES, startIndex = 0, endIndex = HASH_BYTES)
        return Ulid.fromBytes(bytes)
    }
}
