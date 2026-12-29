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
}
