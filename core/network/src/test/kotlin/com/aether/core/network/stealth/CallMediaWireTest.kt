package com.aether.core.network.stealth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallMediaWireTest {
    @Test
    fun oneRttSetupPacketMatchesRustWireFormatAndStaysUnder200Bytes() {
        val setup = CallSetupPayload(
            flags = CallMediaWire.SETUP_FLAG_VIDEO or CallMediaWire.SETUP_FLAG_STEALTH_ONLY,
            codecCaps = CallMediaWire.CAP_OPUS or
                CallMediaWire.CAP_CODEC2_1300 or
                CallMediaWire.CAP_CODEC2_700C or
                CallMediaWire.CAP_CODEC2_450 or
                CallMediaWire.CAP_LPC10 or
                CallMediaWire.CAP_SEMANTIC_FA or
                CallMediaWire.CAP_SEMANTIC_EN or
                CallMediaWire.CAP_FACE_MESH or
                CallMediaWire.CAP_SURROUNDINGS_ROI,
            initialGear = 3,
            portraitSha256 = ByteArray(32) { 0x5A.toByte() },
            sealedKeyBundle = ByteArray(80) { 0xAB.toByte() },
        )
        val encodedSetup = setup.encode()
        val pkt = CallMediaPacket(
            flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
            callId = ByteArray(16) { 0x11.toByte() },
            roomSlot = 0,
            senderSlot = 0,
            mediaKind = CallMediaKind.SETUP_OFFER,
            seq = 1,
            tsMsDelta = 0,
            payload = encodedSetup,
        )
        val wire = pkt.encode()
        assertEquals(24 + 6 + 32 + 80, wire.size)
        assertTrue("1-RTT setup packet must be < 200 B, was ${wire.size}", wire.size < 200)

        val decodedPkt = CallMediaPacket.decode(wire)
        assertEquals(pkt, decodedPkt)
        assertTrue(decodedPkt.isControl)
        val decodedSetup = CallSetupPayload.decode(decodedPkt.payload)
        assertEquals(setup, decodedSetup)
    }

    @Test
    fun voiceAndRoiPacketsRoundTripAndControlClassificationWorks() {
        val roi = RoiRequestPayload(x = 64, y = 48, width = 120, height = 120, qualityBoost = 3, ttlSeconds = 10)
        val roiPkt = CallMediaPacket(
            flags = CallMediaWire.FLAG_RELIABLE_CONTROL,
            callId = ByteArray(16) { 0x22.toByte() },
            roomSlot = 2,
            senderSlot = 1,
            mediaKind = CallMediaKind.ROI_REQUEST,
            seq = 7,
            tsMsDelta = 250,
            payload = roi.encode(),
        )
        val decodedRoiPkt = CallMediaPacket.decode(roiPkt.encode())
        assertEquals(roiPkt, decodedRoiPkt)
        assertEquals(roi, RoiRequestPayload.decode(decodedRoiPkt.payload))
        assertTrue(decodedRoiPkt.isControl)

        val voicePkt = CallMediaPacket(
            flags = 0,
            callId = ByteArray(16) { 0x33.toByte() },
            mediaKind = CallMediaKind.VOICE_LPC10,
            seq = 42,
            tsMsDelta = 200,
            payload = byteArrayOf(1, 2, 3, 4, 5),
        )
        val decodedVoice = CallMediaPacket.decode(voicePkt.encode())
        assertFalse(decodedVoice.isControl)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), decodedVoice.payload)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedVersion() {
        val bad = ByteArray(24)
        bad[0] = 0x20 // version 2
        CallMediaPacket.decode(bad)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOutOfRangeGear() {
        CallSetupPayload(
            flags = 0,
            codecCaps = CallMediaWire.CAP_LPC10,
            initialGear = 6,
            portraitSha256 = null,
            sealedKeyBundle = ByteArray(16),
        ).encode()
    }
}
