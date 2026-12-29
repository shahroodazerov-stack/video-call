package com.aether.core.network.codec

import com.aether.core.proto.wire.AckBatch
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.ServerReceipt
import com.google.protobuf.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactRelayCodecTest {
    @Test
    fun isolated100CharTextFrameStaysStrictlyUnder140Bytes() {
        val client = CompactRelayCodec()
        val server = CompactRelayCodec()
        val peer = ByteArray(16) { (it + 1).toByte() }
        // Realistic 100-char text: zstd-compressed Content (~50 B) + Double Ratchet header (40 B) + AEAD tag (16 B) = 106 B
        val ciphertext = ByteArray(106) { 0xAB.toByte() }

        val first = ClientFrame.newBuilder()
            .setSeq(1)
            .setSend(
                EncryptedMessage.newBuilder()
                    .setId(ByteString.copyFrom(ByteArray(16) { 1 }))
                    .setRecipient(ByteString.copyFrom(peer))
                    .setRecipientDevice(1)
                    .setTypeValue(1)
                    .setCiphertext(ByteString.copyFrom(ciphertext)),
            )
            .build()
        val wire1 = client.encodeClient(first)
        assertNotNull(wire1)
        assertEquals(first, server.decodeClient(requireNotNull(wire1)))

        val second = ClientFrame.newBuilder()
            .setSeq(2)
            .setSend(
                EncryptedMessage.newBuilder()
                    .setId(ByteString.copyFrom(ByteArray(16) { 2 }))
                    .setRecipient(ByteString.copyFrom(peer))
                    .setRecipientDevice(1)
                    .setType(EncryptedMessage.Type.UNIDENTIFIED_SENDER)
                    .setCiphertext(ByteString.copyFrom(ciphertext)),
            )
            .build()
        val wire2 = requireNotNull(client.encodeClient(second))
        assertEquals(FrameHeader.HEADER_COMPACT_V1, wire2[0])
        assertTrue("Compact 100-char text frame was ${wire2.size} B, expected < 140 B", wire2.size < 140)
        assertEquals(21 + 106, wire2.size)
        assertEquals(second, server.decodeClient(wire2))
    }

    @Test
    fun serverDeliverReceiptAndClientAckRoundTripLosslessly() {
        val selfUser = ByteArray(16) { (0x40 + it).toByte() }
        val serverCodec = CompactRelayCodec()
        val clientCodec = CompactRelayCodec(selfUserId = { selfUser }, selfDeviceId = { 1 })

        val id1 = ByteArray(16) { 0x11 }
        val deliver1 = ServerFrame.newBuilder()
            .setSeq(1)
            .setMailboxId(ByteString.copyFrom(id1))
            .setDeliver(
                EncryptedMessage.newBuilder()
                    .setId(ByteString.copyFrom(id1))
                    .setRecipient(ByteString.copyFrom(selfUser))
                    .setRecipientDevice(1)
                    .setType(EncryptedMessage.Type.UNIDENTIFIED_SENDER)
                    .setServerTs(1_750_000_000_000L)
                    .setCiphertext(ByteString.copyFrom(ByteArray(106) { 0xCD.toByte() })),
            )
            .build()
        val wireDeliver1 = requireNotNull(serverCodec.encodeServer(deliver1, selfUser, 1))
        assertTrue("Compact ServerDeliver was ${wireDeliver1.size} B, expected < 140 B", wireDeliver1.size < 140)
        assertEquals(deliver1, clientCodec.decodeServer(wireDeliver1))

        val receipt = ServerFrame.newBuilder()
            .setSeq(2)
            .addAckSeq(1)
            .setReceipt(
                ServerReceipt.newBuilder()
                    .setMessageId(ByteString.copyFrom(id1))
                    .setServerTs(1_750_000_000_500L)
                    .setDeliveredDevices(1)
                    .setQueuedDevices(1)
                    .setRecipientDevices(1),
            )
            .build()
        val wireReceipt = requireNotNull(serverCodec.encodeServer(receipt, selfUser, 1))
        assertTrue("Compact ServerReceipt was ${wireReceipt.size} B, expected <= 25 B", wireReceipt.size <= 25)
        assertEquals(receipt, clientCodec.decodeServer(wireReceipt))

        val ack = ClientFrame.newBuilder()
            .setSeq(0)
            .setAck(
                AckBatch.newBuilder()
                    .setKind(AckBatch.Kind.SERVER_DELIVERY)
                    .setMessageIds(ByteString.copyFrom(id1)),
            )
            .build()
        val wireAck = requireNotNull(clientCodec.encodeClient(ack))
        assertEquals(19, wireAck.size)
        assertEquals(ack, serverCodec.decodeClient(wireAck))
    }

    @Test
    fun flagsExtraTimestampsIdentifiedDeliverAndWireFrameCodecRoundTrip() {
        val selfUser = ByteArray(16) { (0x50 + it).toByte() }
        val sender = ByteArray(16) { (0x60 + it).toByte() }
        val server = CompactRelayCodec()
        val client = CompactRelayCodec(selfUserId = { selfUser }, selfDeviceId = { 2 })

        // Client send with flags + deliverAt + expiresAt
        val richSend = ClientFrame.newBuilder()
            .setSeq(7)
            .setSend(
                EncryptedMessage.newBuilder()
                    .setId(ByteString.copyFrom(ByteArray(16) { 9 }))
                    .setRecipient(ByteString.copyFrom(sender))
                    .setRecipientDevice(3)
                    .setType(EncryptedMessage.Type.PREKEY)
                    .setFlags(5)
                    .setDeliverAt(1_750_000_010_000L)
                    .setExpiresAt(1_750_000_090_000L)
                    .setCiphertext(ByteString.copyFrom(ByteArray(40) { 0x22 })),
            )
            .build()
        val richWire = requireNotNull(client.encodeClient(richSend))
        assertEquals(richSend, server.decodeClient(richWire))

        // Identified sender deliver (first creates alias, second reuses alias + timestamp delta)
        val deliver1 = ServerFrame.newBuilder()
            .setSeq(10)
            .setDeliver(
                EncryptedMessage.newBuilder()
                    .setId(ByteString.copyFrom(ByteArray(16) { 0x31 }))
                    .setSenderUser(ByteString.copyFrom(sender))
                    .setSenderDevice(1)
                    .setRecipient(ByteString.copyFrom(selfUser))
                    .setRecipientDevice(2)
                    .setType(EncryptedMessage.Type.CIPHERTEXT)
                    .setServerTs(1_750_000_100_000L)
                    .setFlags(2)
                    .setCiphertext(ByteString.copyFrom(ByteArray(32) { 0x44 })),
            )
            .build()
        val d1Wire = requireNotNull(server.encodeServer(deliver1, selfUser, 2))
        assertEquals(deliver1, client.decodeServer(d1Wire))

        val deliver2 = deliver1.toBuilder()
            .setSeq(11)
            .setDeliver(
                deliver1.deliver.toBuilder()
                    .setId(ByteString.copyFrom(ByteArray(16) { 0x32 }))
                    .setServerTs(1_750_000_100_500L),
            )
            .build()
        val d2Wire = requireNotNull(server.encodeServer(deliver2, selfUser, 2))
        assertTrue("Second identified deliver should use 1-byte alias", d2Wire.size < d1Wire.size)
        assertEquals(deliver2, client.decodeServer(d2Wire))

        // Ping + Pong + large receipt counts round-trip
        val ping = ClientFrame.newBuilder()
            .setSeq(13)
            .setPing(com.aether.core.proto.wire.Ping.newBuilder().setClientTs(1_750_000_101_000L))
            .build()
        assertEquals(ping, server.decodeClient(requireNotNull(client.encodeClient(ping))))
        val pong = ServerFrame.newBuilder()
            .setSeq(14)
            .setPong(
                com.aether.core.proto.wire.Pong.newBuilder()
                    .setClientTs(1_750_000_101_000L)
                    .setServerTs(1_750_000_101_200L),
            )
            .build()
        assertEquals(pong, client.decodeServer(requireNotNull(server.encodeServer(pong, selfUser, 2))))
        val bigReceipt = ServerFrame.newBuilder()
            .setSeq(15)
            .setReceipt(
                ServerReceipt.newBuilder()
                    .setMessageId(ByteString.copyFrom(ByteArray(16) { 0x33 }))
                    .setServerTs(1_750_000_101_500L)
                    .setDeliveredDevices(12)
                    .setQueuedDevices(9)
                    .setRecipientDevices(6),
            )
            .build()
        assertEquals(bigReceipt, client.decodeServer(requireNotNull(server.encodeServer(bigReceipt, selfUser, 2))))

        // Ack with explicit senderUser
        val ackWithSender = ClientFrame.newBuilder()
            .setSeq(12)
            .setAck(
                AckBatch.newBuilder()
                    .setKind(AckBatch.Kind.READ)
                    .setSenderUser(ByteString.copyFrom(sender))
                    .setMessageIds(ByteString.copyFrom(ByteArray(32) { 0x77 })),
            )
            .build()
        val ackWire = requireNotNull(client.encodeClient(ackWithSender))
        assertEquals(ackWithSender, server.decodeClient(ackWire))

        // WireFrameCodec compact mode + decodeServer + session reset + fallback for ineligible frame
        val compressor = ZstdDictionaryCompressor({ null })
        try {
            val pairedServer = CompactRelayCodec()
            val wireCodec = WireFrameCodec(
                compressor = compressor,
                stats = null,
                compact = CompactRelayCodec(selfUserId = { selfUser }, selfDeviceId = { 2 }),
                compactEnabled = { true },
            )
            val encoded = wireCodec.encodeClient(richSend)
            assertEquals(FrameHeader.HEADER_COMPACT_V1, encoded[0])
            val decodedPong = wireCodec.decodeServer(requireNotNull(pairedServer.encodeServer(pong, selfUser, 2)))
            assertEquals(pong, decodedPong)
            val ineligible = ClientFrame.newBuilder().setSeq(16).build()
            val fallback = wireCodec.encodeClient(ineligible)
            assertTrue(fallback[0] != FrameHeader.HEADER_COMPACT_V1)
            wireCodec.resetSession()
        } finally {
            compressor.close()
        }

        // Malformed compact frames fail safely without throwing
        assertEquals(null, client.decodeClient(byteArrayOf()))
        assertEquals(null, client.decodeClient(byteArrayOf(0x00, 0x01)))
        assertEquals(null, client.decodeClient(byteArrayOf(FrameHeader.HEADER_COMPACT_V1, 0x01)))
        assertEquals(null, client.decodeServer(byteArrayOf(FrameHeader.HEADER_COMPACT_V1, 0x01)))
        assertEquals(null, client.decodeServer(byteArrayOf(FrameHeader.HEADER_COMPACT_V1, 0x0F, 0x01)))
    }
}
