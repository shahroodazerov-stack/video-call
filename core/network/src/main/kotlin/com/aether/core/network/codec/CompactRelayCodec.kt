package com.aether.core.network.codec

import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.Ping
import com.aether.core.proto.wire.Pong
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.ServerReceipt
import com.google.protobuf.ByteString
import java.io.ByteArrayOutputStream

/**
 * Compact session-scoped wire framing (`header = 0x20`, closing G8 `<140 B` isolated 100-char text frames).
 *
 * Bit-for-bit identical to Rust `aether-relay`'s `compact.rs`. Uses per-session 1-byte peer ULID aliases
 * (`1..255`), packed `(device << 4) | type`, timestamp deltas, and implicit ciphertext length to cut
 * outbound `EncryptedMessage` framing overhead from ~48 B down to 21 B (and inbound deliveries by ~60 B).
 */
class CompactRelayCodec(
    private val selfUserId: () -> ByteArray? = { null },
    private val selfDeviceId: () -> Int = { 0 },
) {
    private val lock = Any()
    private val txAliases = LinkedHashMap<ByteKey, Int>()
    private val rxAliases = ArrayList<ByteArray>()
    private var txBaseTs: Long? = null
    private var rxBaseTs: Long? = null

    fun reset() = synchronized(lock) {
        txAliases.clear()
        rxAliases.clear()
        txBaseTs = null
        rxBaseTs = null
    }

    /** Encodes [frame] as a `0x20` compact frame when eligible, or returns `null` to fall back to standard framing. */
    fun encodeClient(frame: ClientFrame): ByteArray? = synchronized(lock) {
        when (frame.bodyCase) {
            ClientFrame.BodyCase.SEND -> encodeClientSend(frame.seq, frame.send)
            ClientFrame.BodyCase.ACK -> encodeClientAck(frame.seq, frame.ack)
            ClientFrame.BodyCase.PING -> encodeClientPing(frame.seq, frame.ping)
            else -> null
        }
    }

    /** Decodes a compact `0x20` `ServerFrame`, returning `null` if malformed or not compact. */
    fun decodeServer(frame: ByteArray): ServerFrame? = synchronized(lock) {
        if (frame.size < MIN_FRAME_LEN || frame[0] != FrameHeader.HEADER_COMPACT_V1) return null
        try {
            val kf = frame[1].toInt() and 0xFF
            val cursor = Cursor(frame, 2)
            val seq = cursor.readVarintOrAbort().toInt()
            val ackSeq = cursor.readVarintOrAbort().toInt()
            val builder = ServerFrame.newBuilder().setSeq(seq)
            if (ackSeq != 0) builder.addAckSeq(ackSeq)
            when (kf and KIND_MASK) {
                KIND_SERVER_EMPTY_ACK -> if (cursor.remaining() != 0) throw DecodeAbort()
                KIND_SERVER_DELIVER -> decodeServerDeliver(kf, cursor, builder)
                KIND_SERVER_RECEIPT -> decodeServerReceipt(kf, cursor, builder)
                KIND_SERVER_PONG -> decodeServerPong(kf, cursor, builder)
                else -> throw DecodeAbort()
            }
            builder.build()
        } catch (_: DecodeAbort) {
            null
        }
    }

    /** Symmetric server-side encode helper for local tests and cross-language compatibility checks. */
    internal fun encodeServer(frame: ServerFrame, sessionUser: ByteArray? = null, sessionDevice: Int = 0): ByteArray? =
        synchronized(lock) {
            if (frame.ackSeqCount > 1) return@synchronized null
            val ackSeqVal = if (frame.ackSeqCount == 1) frame.getAckSeq(0) else 0
            when (frame.bodyCase) {
                ServerFrame.BodyCase.BODY_NOT_SET -> if (frame.mailboxId.isEmpty) {
                    ByteArrayOutputStream(12).apply {
                        write(FrameHeader.HEADER_COMPACT_V1.toInt() and 0xFF)
                        write(KIND_SERVER_EMPTY_ACK)
                        putVarint(this, frame.seq.toLong() and 0xFFFFFFFFL)
                        putVarint(this, ackSeqVal.toLong() and 0xFFFFFFFFL)
                    }.toByteArray()
                } else {
                    null
                }
                ServerFrame.BodyCase.DELIVER -> encodeServerDeliver(frame, ackSeqVal, sessionUser, sessionDevice)
                ServerFrame.BodyCase.RECEIPT -> encodeServerReceipt(frame, ackSeqVal)
                ServerFrame.BodyCase.PONG -> encodeServerPong(frame, ackSeqVal)
                else -> null
            }
        }

    /** Symmetric client-frame decode helper for local tests. */
    internal fun decodeClient(frame: ByteArray): ClientFrame? = synchronized(lock) {
        if (frame.size < MIN_FRAME_LEN || frame[0] != FrameHeader.HEADER_COMPACT_V1) return null
        try {
            val kf = frame[1].toInt() and 0xFF
            val cursor = Cursor(frame, 2)
            val seq = cursor.readVarintOrAbort().toInt()
            val builder = ClientFrame.newBuilder().setSeq(seq)
            when (kf and KIND_MASK) {
                KIND_CLIENT_SEND -> decodeClientSend(kf, cursor, builder)
                KIND_CLIENT_ACK -> decodeClientAck(kf, cursor, builder)
                KIND_CLIENT_PING -> {
                    val clientTs = cursor.readVarintOrAbort()
                    if (cursor.remaining() != 0) throw DecodeAbort()
                    builder.setPing(Ping.newBuilder().setClientTs(clientTs))
                }
                else -> throw DecodeAbort()
            }
            builder.build()
        } catch (_: DecodeAbort) {
            null
        }
    }

    private fun isEligibleClientSend(m: EncryptedMessage): Boolean {
        val noServerFields = m.fanoutRecipients.isEmpty && m.senderUser.isEmpty && m.senderDevice == 0 && m.serverTs == 0L
        val validIds = m.id.size() == ULID_BYTES && m.recipient.size() == ULID_BYTES
        val validNibbles = m.recipientDevice in 0..MAX_NIBBLE && m.typeValue in 0..MAX_NIBBLE
        return noServerFields && validIds && validNibbles
    }

    private fun encodeClientSend(seq: Int, m: EncryptedMessage): ByteArray? {
        if (!isEligibleClientSend(m)) return null
        val peer = m.recipient.toByteArray()
        val alias = encodeTxPeer(peer)
        var kf = KIND_CLIENT_SEND
        if (alias != null) kf = kf or SEND_PEER_IS_ALIAS
        if (m.flags != 0) kf = kf or SEND_HAS_FLAGS
        if (m.deliverAt != 0L || m.expiresAt != 0L) kf = kf or SEND_HAS_EXTRA_TS
        val ct = m.ciphertext.toByteArray()
        val out = ByteArrayOutputStream(24 + ct.size)
        out.write(FrameHeader.HEADER_COMPACT_V1.toInt() and 0xFF)
        out.write(kf)
        putVarint(out, seq.toLong() and 0xFFFFFFFFL)
        if (alias != null) out.write(alias) else out.write(peer)
        out.write(((m.recipientDevice and MAX_NIBBLE) shl 4) or (m.typeValue and MAX_NIBBLE))
        out.write(m.id.toByteArray())
        if (m.flags != 0) putVarint(out, m.flags.toLong() and 0xFFFFFFFFL)
        if (m.deliverAt != 0L || m.expiresAt != 0L) {
            putVarint(out, m.deliverAt)
            putVarint(out, m.expiresAt)
        }
        out.write(ct)
        return out.toByteArray()
    }

    private fun isEligibleClientAck(a: AckBatch): Boolean {
        val validHeader = a.kindValue in 0..MAX_ACK_KIND && a.senderDevice == 0 && a.ts == 0L
        val validSender = a.senderUser.isEmpty || a.senderUser.size() == ULID_BYTES
        return validHeader && validSender && a.messageIds.size() % ULID_BYTES == 0
    }

    private fun encodeClientAck(seq: Int, a: AckBatch): ByteArray? {
        if (!isEligibleClientAck(a)) return null
        var kf = KIND_CLIENT_ACK or ((a.kindValue and MAX_ACK_KIND) shl 3)
        var senderBytes: ByteArray? = null
        var senderAlias: Int? = null
        if (a.senderUser.size() == ULID_BYTES) {
            kf = kf or ACK_HAS_SENDER
            senderBytes = a.senderUser.toByteArray()
            senderAlias = encodeTxPeer(senderBytes)
            if (senderAlias != null) kf = kf or ACK_SENDER_IS_ALIAS
        }
        val chatId = a.chatId.toByteArray()
        if (chatId.isNotEmpty()) kf = kf or ACK_HAS_CHAT_ID
        val msgIds = a.messageIds.toByteArray()
        val out = ByteArrayOutputStream(16 + chatId.size + msgIds.size)
        out.write(FrameHeader.HEADER_COMPACT_V1.toInt() and 0xFF)
        out.write(kf)
        putVarint(out, seq.toLong() and 0xFFFFFFFFL)
        if (senderBytes != null) {
            if (senderAlias != null) out.write(senderAlias) else out.write(senderBytes)
        }
        if (chatId.isNotEmpty()) {
            putVarint(out, chatId.size.toLong())
            out.write(chatId)
        }
        out.write(msgIds)
        return out.toByteArray()
    }

    private fun encodeClientPing(seq: Int, p: Ping): ByteArray {
        val out = ByteArrayOutputStream(16)
        out.write(FrameHeader.HEADER_COMPACT_V1.toInt() and 0xFF)
        out.write(KIND_CLIENT_PING)
        putVarint(out, seq.toLong() and 0xFFFFFFFFL)
        putVarint(out, p.clientTs)
        return out.toByteArray()
    }

    private fun readPeerOrAlias(isAlias: Boolean, cursor: Cursor): ByteArray = if (isAlias) {
        resolveRxAlias(cursor.readByteOrAbort()) ?: throw DecodeAbort()
    } else {
        cursor.readBytesOrAbort(ULID_BYTES).also { learnRxPeer(it) }
    }

    private fun decodeClientSend(kf: Int, cursor: Cursor, builder: ClientFrame.Builder) {
        val peer = readPeerOrAlias(kf and SEND_PEER_IS_ALIAS != 0, cursor)
        val packed = cursor.readByteOrAbort()
        val id = cursor.readBytesOrAbort(ULID_BYTES)
        val flags = if (kf and SEND_HAS_FLAGS != 0) cursor.readVarintOrAbort().toInt() else 0
        val deliverAt = if (kf and SEND_HAS_EXTRA_TS != 0) cursor.readVarintOrAbort() else 0L
        val expiresAt = if (kf and SEND_HAS_EXTRA_TS != 0) cursor.readVarintOrAbort() else 0L
        val msg = EncryptedMessage.newBuilder()
            .setId(ByteString.copyFrom(id))
            .setRecipient(ByteString.copyFrom(peer))
            .setRecipientDevice((packed ushr 4) and MAX_NIBBLE)
            .setTypeValue(packed and MAX_NIBBLE)
            .setFlags(flags)
            .setDeliverAt(deliverAt)
            .setExpiresAt(expiresAt)
            .setCiphertext(ByteString.copyFrom(cursor.readRemaining()))
            .build()
        builder.setSend(msg)
    }

    private fun decodeClientAck(kf: Int, cursor: Cursor, builder: ClientFrame.Builder) {
        val ack = AckBatch.newBuilder().setKindValue((kf ushr 3) and MAX_ACK_KIND)
        if (kf and ACK_HAS_SENDER != 0) {
            val sender = readPeerOrAlias(kf and ACK_SENDER_IS_ALIAS != 0, cursor)
            ack.setSenderUser(ByteString.copyFrom(sender))
        }
        if (kf and ACK_HAS_CHAT_ID != 0) {
            val len = cursor.readVarintOrAbort().toInt()
            ack.setChatId(ByteString.copyFrom(cursor.readBytesOrAbort(len)))
        }
        ack.setMessageIds(ByteString.copyFrom(cursor.readRemaining()))
        builder.setAck(ack)
    }

    private fun isEligibleServerDeliver(frame: ServerFrame, sessionUser: ByteArray?, sessionDevice: Int): Boolean {
        val m = frame.deliver
        val basicIds = m.id.size() == ULID_BYTES && (m.senderUser.isEmpty || m.senderUser.size() == ULID_BYTES)
        val noExtra = m.fanoutRecipients.isEmpty && m.deliverAt == 0L && m.expiresAt == 0L
        val validNibbles = m.senderDevice in 0..MAX_NIBBLE && m.typeValue in 0..MAX_NIBBLE
        val recipientOk = m.recipient.isEmpty || (sessionUser != null && m.recipient.toByteArray().contentEquals(sessionUser))
        val deviceAndMailboxOk = (m.recipientDevice == 0 || m.recipientDevice == sessionDevice) &&
            (frame.mailboxId.isEmpty || frame.mailboxId == m.id)
        return basicIds && noExtra && validNibbles && recipientOk && deviceAndMailboxOk
    }

    private fun encodeServerDeliver(frame: ServerFrame, ackSeqVal: Int, sessionUser: ByteArray?, sessionDevice: Int): ByteArray? {
        if (!isEligibleServerDeliver(frame, sessionUser, sessionDevice)) return null
        val m = frame.deliver
        var kf = KIND_SERVER_DELIVER
        var senderBytes: ByteArray? = null
        var senderAlias: Int? = null
        if (m.senderUser.size() == ULID_BYTES) {
            kf = kf or DELIVER_HAS_SENDER
            senderBytes = m.senderUser.toByteArray()
            senderAlias = encodeTxPeer(senderBytes)
            if (senderAlias != null) kf = kf or DELIVER_SENDER_IS_ALIAS
        }
        if (!frame.mailboxId.isEmpty) kf = kf or DELIVER_HAS_MAILBOX_ID
        if (m.flags != 0) kf = kf or DELIVER_HAS_FLAGS
        val (isDelta, tsVal) = encodeTs(m.serverTs)
        if (isDelta) kf = kf or DELIVER_TS_IS_DELTA
        val ct = m.ciphertext.toByteArray()
        val out = ByteArrayOutputStream(28 + ct.size)
        out.write(FrameHeader.HEADER_COMPACT_V1.toInt() and 0xFF)
        out.write(kf)
        putVarint(out, frame.seq.toLong() and 0xFFFFFFFFL)
        putVarint(out, ackSeqVal.toLong() and 0xFFFFFFFFL)
        out.write(((m.senderDevice and MAX_NIBBLE) shl 4) or (m.typeValue and MAX_NIBBLE))
        putVarint(out, tsVal)
        out.write(m.id.toByteArray())
        if (senderBytes != null) {
            if (senderAlias != null) out.write(senderAlias) else out.write(senderBytes)
        }
        if (m.flags != 0) putVarint(out, m.flags.toLong() and 0xFFFFFFFFL)
        out.write(ct)
        return out.toByteArray()
    }

    private fun encodeServerReceipt(frame: ServerFrame, ackSeqVal: Int): ByteArray? {
        val r = frame.receipt
        if (!frame.mailboxId.isEmpty || r.messageId.size() != ULID_BYTES) return null
        var kf = KIND_SERVER_RECEIPT
        val (isDelta, tsVal) = encodeTs(r.serverTs)
        if (isDelta) kf = kf or RECEIPT_TS_IS_DELTA
        val smallCounts = r.deliveredDevices in 0..7 && r.queuedDevices in 0..7 && r.recipientDevices in 0..3
        if (!smallCounts) kf = kf or RECEIPT_LARGE_COUNTS
        val out = ByteArrayOutputStream(32)
        out.write(FrameHeader.HEADER_COMPACT_V1.toInt() and 0xFF)
        out.write(kf)
        putVarint(out, frame.seq.toLong() and 0xFFFFFFFFL)
        putVarint(out, ackSeqVal.toLong() and 0xFFFFFFFFL)
        putVarint(out, tsVal)
        out.write(r.messageId.toByteArray())
        if (smallCounts) {
            out.write((r.deliveredDevices shl 5) or (r.queuedDevices shl 2) or r.recipientDevices)
        } else {
            putVarint(out, r.deliveredDevices.toLong() and 0xFFFFFFFFL)
            putVarint(out, r.queuedDevices.toLong() and 0xFFFFFFFFL)
            putVarint(out, r.recipientDevices.toLong() and 0xFFFFFFFFL)
        }
        return out.toByteArray()
    }

    private fun encodeServerPong(frame: ServerFrame, ackSeqVal: Int): ByteArray? {
        if (!frame.mailboxId.isEmpty) return null
        val p = frame.pong
        var kf = KIND_SERVER_PONG
        val (isDelta, tsVal) = encodeTs(p.serverTs)
        if (isDelta) kf = kf or PONG_TS_IS_DELTA
        val out = ByteArrayOutputStream(24)
        out.write(FrameHeader.HEADER_COMPACT_V1.toInt() and 0xFF)
        out.write(kf)
        putVarint(out, frame.seq.toLong() and 0xFFFFFFFFL)
        putVarint(out, ackSeqVal.toLong() and 0xFFFFFFFFL)
        putVarint(out, p.clientTs)
        putVarint(out, tsVal)
        return out.toByteArray()
    }

    private fun decodeServerDeliver(kf: Int, cursor: Cursor, builder: ServerFrame.Builder) {
        val packed = cursor.readByteOrAbort()
        val serverTs = decodeTs(kf and DELIVER_TS_IS_DELTA != 0, cursor.readVarintOrAbort()) ?: throw DecodeAbort()
        val idBs = ByteString.copyFrom(cursor.readBytesOrAbort(ULID_BYTES))
        if (kf and DELIVER_HAS_MAILBOX_ID != 0) builder.setMailboxId(idBs)
        val senderBytes = if (kf and DELIVER_HAS_SENDER != 0) {
            readPeerOrAlias(kf and DELIVER_SENDER_IS_ALIAS != 0, cursor)
        } else {
            null
        }
        val flags = if (kf and DELIVER_HAS_FLAGS != 0) cursor.readVarintOrAbort().toInt() else 0
        val msg = EncryptedMessage.newBuilder()
            .setId(idBs)
            .setSenderDevice((packed ushr 4) and MAX_NIBBLE)
            .setTypeValue(packed and MAX_NIBBLE)
            .setServerTs(serverTs)
            .setFlags(flags)
            .setCiphertext(ByteString.copyFrom(cursor.readRemaining()))
        if (senderBytes != null) msg.setSenderUser(ByteString.copyFrom(senderBytes))
        selfUserId()?.let { msg.setRecipient(ByteString.copyFrom(it)) }
        val dev = selfDeviceId()
        if (dev != 0) msg.setRecipientDevice(dev)
        builder.setDeliver(msg)
    }

    private fun decodeServerReceipt(kf: Int, cursor: Cursor, builder: ServerFrame.Builder) {
        val serverTs = decodeTs(kf and RECEIPT_TS_IS_DELTA != 0, cursor.readVarintOrAbort()) ?: throw DecodeAbort()
        val msgId = cursor.readBytesOrAbort(ULID_BYTES)
        val delivered: Int
        val queued: Int
        val registered: Int
        if (kf and RECEIPT_LARGE_COUNTS != 0) {
            delivered = cursor.readVarintOrAbort().toInt()
            queued = cursor.readVarintOrAbort().toInt()
            registered = cursor.readVarintOrAbort().toInt()
        } else {
            val packed = cursor.readByteOrAbort()
            delivered = (packed ushr 5) and 0x07
            queued = (packed ushr 2) and 0x07
            registered = packed and 0x03
        }
        if (cursor.remaining() != 0) throw DecodeAbort()
        builder.setReceipt(
            ServerReceipt.newBuilder()
                .setMessageId(ByteString.copyFrom(msgId))
                .setServerTs(serverTs)
                .setDeliveredDevices(delivered)
                .setQueuedDevices(queued)
                .setRecipientDevices(registered),
        )
    }

    private fun decodeServerPong(kf: Int, cursor: Cursor, builder: ServerFrame.Builder) {
        val clientTs = cursor.readVarintOrAbort()
        val serverTs = decodeTs(kf and PONG_TS_IS_DELTA != 0, cursor.readVarintOrAbort()) ?: throw DecodeAbort()
        if (cursor.remaining() != 0) throw DecodeAbort()
        builder.setPong(Pong.newBuilder().setClientTs(clientTs).setServerTs(serverTs))
    }

    private fun encodeTxPeer(id: ByteArray): Int? {
        val key = ByteKey(id)
        txAliases[key]?.let { return it }
        if (txAliases.size < MAX_ALIASES) {
            txAliases[key] = txAliases.size + 1
        }
        return null
    }

    private fun learnRxPeer(id: ByteArray) {
        if (rxAliases.size < MAX_ALIASES && rxAliases.none { it.contentEquals(id) }) {
            rxAliases.add(id.copyOf())
        }
    }

    private fun resolveRxAlias(alias: Int): ByteArray? =
        if (alias in 1..rxAliases.size) rxAliases[alias - 1] else null

    private fun encodeTs(ts: Long): Pair<Boolean, Long> {
        val base = txBaseTs
        return if (base != null && ts >= base) {
            true to (ts - base)
        } else {
            txBaseTs = ts
            false to ts
        }
    }

    private fun decodeTs(isDelta: Boolean, value: Long): Long? = if (isDelta) {
        rxBaseTs?.let { it + value }
    } else {
        rxBaseTs = value
        value
    }

    private class DecodeAbort : Exception()

    private class ByteKey(private val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean = other is ByteKey && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
    }

    private class Cursor(private val buf: ByteArray, var pos: Int) {
        fun remaining(): Int = buf.size - pos

        fun readByteOrAbort(): Int {
            if (pos >= buf.size) throw DecodeAbort()
            return buf[pos++].toInt() and 0xFF
        }

        fun readBytesOrAbort(n: Int): ByteArray {
            if (n < 0 || pos + n > buf.size) throw DecodeAbort()
            val out = buf.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        fun readRemaining(): ByteArray {
            val out = buf.copyOfRange(pos, buf.size)
            pos = buf.size
            return out
        }

        fun readVarintOrAbort(): Long {
            var v = 0L
            var shift = 0
            while (shift < 64) {
                val b = readByteOrAbort()
                v = v or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return v
                shift += 7
            }
            throw DecodeAbort()
        }
    }

    private companion object {
        const val MIN_FRAME_LEN = 3
        const val ULID_BYTES = 16
        const val MAX_ALIASES = 255
        const val MAX_NIBBLE = 0x0F
        const val MAX_ACK_KIND = 0x03

        const val KIND_MASK = 0x07
        const val KIND_CLIENT_SEND = 0
        const val KIND_CLIENT_ACK = 1
        const val KIND_CLIENT_PING = 2
        const val KIND_SERVER_DELIVER = 3
        const val KIND_SERVER_RECEIPT = 4
        const val KIND_SERVER_PONG = 5
        const val KIND_SERVER_EMPTY_ACK = 6

        const val SEND_PEER_IS_ALIAS = 0x08
        const val SEND_HAS_FLAGS = 0x10
        const val SEND_HAS_EXTRA_TS = 0x20

        const val ACK_HAS_SENDER = 0x20
        const val ACK_SENDER_IS_ALIAS = 0x40
        const val ACK_HAS_CHAT_ID = 0x80

        const val DELIVER_HAS_SENDER = 0x08
        const val DELIVER_SENDER_IS_ALIAS = 0x10
        const val DELIVER_HAS_MAILBOX_ID = 0x20
        const val DELIVER_HAS_FLAGS = 0x40
        const val DELIVER_TS_IS_DELTA = 0x80

        const val RECEIPT_TS_IS_DELTA = 0x08
        const val RECEIPT_LARGE_COUNTS = 0x10

        const val PONG_TS_IS_DELTA = 0x08

        fun putVarint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while ((v and 0x7FL.inv()) != 0L) {
                out.write(((v and 0x7FL) or 0x80L).toInt())
                v = v ushr 7
            }
            out.write((v and 0x7FL).toInt())
        }
    }
}
