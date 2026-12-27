package com.aether.core.sync.outbox

import com.aether.core.common.id.Ulid
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * What an outbox row asks the network to do, stored pre-encryption in `OutboxEntity.payload` (the row lives in the
 * SQLCipher database). Encryption happens at send time so a retry after a session reset still succeeds.
 */
sealed interface OutboxPayload {
    /**
     * An end-to-end encrypted `Content` for every active device of [recipients] (and the sender's other devices when
     * [selfSync]). [envelopeId] is the relay message id: the server deduplicates retries on it, so it doubles as the
     * idempotency key and is what receipts reference.
     */
    class Envelope(
        val envelopeId: Ulid,
        val recipients: List<String>,
        val content: ByteArray,
        val groupId: Ulid? = null,
        val flags: Int = 0,
        val deliverAtMillis: Long = 0L,
        val selfSync: Boolean = true,
        /**
         * Sender-Key distribution (Phase 110) this content is encrypted under: the group id for group traffic. When set,
         * the sealer encrypts **once** and the relay fans the single ciphertext out to every recipient device; `null`
         * means pairwise Double Ratchet envelopes per device (1:1 chats, Sender Key distribution, membership snapshots).
         */
        val senderKeyDistribution: Ulid? = null,
        /**
         * Unix ms after which the relay drops the envelope undelivered (`EncryptedMessage.expires_at`, Phase 161): a
         * story's 24-hour lifetime. 0 = the relay's mailbox default.
         */
        val expiresAtMillis: Long = 0L,
        /** Only this device of the single recipient gets it (a message sent again because that device lost it); 0 = all. */
        val onlyDevice: Int = 0,
    ) : OutboxPayload {
        init {
            require(recipients.isNotEmpty() || selfSync) { "an envelope needs at least one recipient" }
            require(onlyDevice == 0 || recipients.size == 1 && !selfSync && senderKeyDistribution == null) {
                "one device of one recipient"
            }
        }

        fun withContent(content: ByteArray): Envelope = Envelope(
            envelopeId, recipients, content, groupId, flags, deliverAtMillis, selfSync, senderKeyDistribution,
            expiresAtMillis, onlyDevice,
        )

        /** The same envelope sealed pairwise per device (transports without a fan-out relay, e.g. the Nearby mesh). */
        fun pairwise(): Envelope =
            Envelope(envelopeId, recipients, content, groupId, flags, deliverAtMillis, selfSync, null, expiresAtMillis, onlyDevice)
    }

    /** End-to-end receipts ([kind] = `AckBatch.Kind` number) for messages [senderUser] sent in [chatId]. */
    class Receipt(
        val kind: Int,
        val chatId: Ulid,
        val senderUser: Ulid,
        val messageIds: List<Ulid>,
    ) : OutboxPayload

    companion object {
        /**
         * Version 4 appends [Envelope.onlyDevice]; version 3 appended [Envelope.expiresAtMillis]; version 2 appended
         * [Envelope.senderKeyDistribution]; version 1 rows
         * (queued before that upgrade) stay pairwise. Older rows decode with the defaults.
         */
        private const val VERSION = 4
        private const val VERSION_EXPIRY = 3
        private const val VERSION_SENDER_KEY = 2
        private const val VERSION_PAIRWISE_ONLY = 1
        private const val TYPE_ENVELOPE = 1
        private const val TYPE_RECEIPT = 2
        private const val MAX_CONTENT = 256 * 1024
        private const val MAX_LIST = 100_000

        fun encode(payload: OutboxPayload): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeByte(VERSION)
                when (payload) {
                    is Envelope -> {
                        out.writeByte(TYPE_ENVELOPE)
                        out.writeUlid(payload.envelopeId)
                        out.writeInt(payload.recipients.size)
                        payload.recipients.forEach(out::writeUTF)
                        out.writeBoolean(payload.groupId != null)
                        payload.groupId?.let { out.writeUlid(it) }
                        out.writeInt(payload.flags)
                        out.writeLong(payload.deliverAtMillis)
                        out.writeBoolean(payload.selfSync)
                        out.writeInt(payload.content.size)
                        out.write(payload.content)
                        out.writeBoolean(payload.senderKeyDistribution != null)
                        payload.senderKeyDistribution?.let { out.writeUlid(it) }
                        out.writeLong(payload.expiresAtMillis)
                        out.writeInt(payload.onlyDevice)
                    }
                    is Receipt -> {
                        out.writeByte(TYPE_RECEIPT)
                        out.writeInt(payload.kind)
                        out.writeUlid(payload.chatId)
                        out.writeUlid(payload.senderUser)
                        out.writeInt(payload.messageIds.size)
                        payload.messageIds.forEach { out.writeUlid(it) }
                    }
                }
            }
            return bytes.toByteArray()
        }

        /** Throws [IOException] for a corrupt or unknown payload. */
        fun decode(bytes: ByteArray): OutboxPayload = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readUnsignedByte()
            if (version !in VERSION_PAIRWISE_ONLY..VERSION) throw IOException("unknown outbox payload version")
            when (input.readUnsignedByte()) {
                TYPE_ENVELOPE -> {
                    val id = input.readUlid()
                    val recipients = List(input.readCount()) { input.readUTF() }
                    val group = if (input.readBoolean()) input.readUlid() else null
                    val flags = input.readInt()
                    val deliverAt = input.readLong()
                    val selfSync = input.readBoolean()
                    val size = input.readInt()
                    if (size !in 0..MAX_CONTENT) throw IOException("content size $size")
                    val content = ByteArray(size).also(input::readFully)
                    val distribution = if (version >= VERSION_SENDER_KEY && input.readBoolean()) input.readUlid() else null
                    val expiresAt = if (version >= VERSION_EXPIRY) input.readLong() else 0L
                    val onlyDevice = if (version >= VERSION) input.readInt() else 0
                    Envelope(id, recipients, content, group, flags, deliverAt, selfSync, distribution, expiresAt, onlyDevice)
                }
                TYPE_RECEIPT -> Receipt(
                    kind = input.readInt(),
                    chatId = input.readUlid(),
                    senderUser = input.readUlid(),
                    messageIds = List(input.readCount()) { input.readUlid() },
                )
                else -> throw IOException("unknown outbox payload type")
            }
        }

        private fun DataOutputStream.writeUlid(id: Ulid) = write(id.toBytes())

        private fun DataInputStream.readUlid(): Ulid = Ulid.fromBytes(ByteArray(Ulid.BYTES).also(::readFully))

        private fun DataInputStream.readCount(): Int = readInt().also { if (it !in 0..MAX_LIST) throw IOException("list size $it") }
    }
}
