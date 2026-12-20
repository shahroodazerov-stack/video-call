package com.aether.core.sync.calls

import com.aether.core.common.id.Ulid
import com.aether.core.proto.wire.CallSignal
import com.aether.core.proto.wire.PreKeyBundle
import com.aether.core.sync.groups.Device
import com.aether.core.sync.groups.GroupNetwork
import com.aether.core.sync.prekey.PreKeyBundleSource
import com.aether.core.sync.prekey.SessionBootstrapper
import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CallSignalCipherTest {
    private val network = GroupNetwork()
    private val alice = network.device("alice")
    private val bob1 = network.device("bob")
    private val bob2 = network.device("bob", userId = bob1.userId, deviceId = 2)

    private object NoBundles : PreKeyBundleSource {
        override suspend fun fetchBundles(user: Ulid, deviceId: Int?): List<PreKeyBundle> = emptyList()
    }

    private fun Device.signals() = CallSignalCipher(
        sessions,
        db.deviceDao(),
        SessionBootstrapper(NoBundles, sessions, db.userDao(), db.deviceDao(), network.clock),
        credentials,
    )

    private fun signal(from: Device, to: Device, toDevice: Int, payload: CallSignal.Builder.() -> Unit): CallSignal =
        CallSignal.newBuilder()
            .setCallId(ByteString.copyFromUtf8("call-1"))
            .setFromUser(ByteString.copyFrom(Ulid.parse(from.userId).toBytes()))
            .setFromDevice(from.address.deviceId)
            .setToUser(ByteString.copyFrom(Ulid.parse(to.userId).toBytes()))
            .setToDevice(toDevice)
            .apply(payload)
            .build()

    private val sdp = "v=0\r\no=- 46117317 2 IN IP4 192.168.1.23\r\na=candidate:1 1 udp 2122260223 192.168.1.23 54321 typ host\r\n"

    private fun offer(): CallSignal = signal(alice, bob1, 0) { setOffer(CallSignal.SdpOffer.newBuilder().setSdp(sdp).setVideo(true)) }

    private fun CallSignal.leaks(): Boolean = toByteString().toStringUtf8().let { "192.168.1.23" in it || "v=0" in it }

    @Test
    fun `an offer to every device becomes one sealed offer per device and opens only on its own device`() = runBlocking {
        network.connectAll()
        val wire = alice.signals().seal(offer())
        assertEquals(listOf(1, 2), wire.map { it.toDevice }.sorted())
        wire.forEach {
            assertTrue(it.hasOffer())
            assertTrue(it.offer.sdp.isEmpty() && !it.offer.video && !it.offer.sealed.isEmpty)
            assertFalse("SDP visible to the gateway", it.leaks())
        }
        val forBob1 = wire.single { it.toDevice == 1 }
        val opened = bob1.signals().open(forBob1)!!
        assertEquals(sdp, opened.offer.sdp)
        assertTrue(opened.offer.video)
        assertEquals(forBob1.callId, opened.callId)
        assertEquals(1, opened.toDevice)
        // The copy sealed for device 2 is useless to device 1, and a replay to its owner fails (key already used).
        assertNull(bob1.signals().open(wire.single { it.toDevice == 2 }))
        assertNull(bob1.signals().open(forBob1))
    }

    @Test
    fun `answers and trickled candidates round-trip to the targeted device`() = runBlocking {
        network.connectAll()
        val answer = signal(bob2, alice, 1) { setAnswer(CallSignal.SdpAnswer.newBuilder().setSdp(sdp)) }
        val sealedAnswer = bob2.signals().seal(answer).single()
        assertFalse(sealedAnswer.leaks())
        assertEquals(sdp, alice.signals().open(sealedAnswer)!!.answer.sdp)

        val ice = CallSignal.IceCandidates.newBuilder()
            .addCandidates(CallSignal.IceCandidate.newBuilder().setCandidate("candidate:1 1 udp 1 192.168.1.23 9 typ host").setSdpMid("0"))
        val sealedIce = alice.signals().seal(signal(alice, bob2, 2) { setIce(ice) }).single()
        assertFalse(sealedIce.leaks())
        assertEquals(0, sealedIce.ice.candidatesCount)
        assertEquals(ice.build(), bob2.signals().open(sealedIce)!!.ice)

        val restartOffer = signal(alice, bob2, 2) { setIceRestart(CallSignal.IceRestartOffer.newBuilder().setSdp(sdp)) }
        val restart = alice.signals().seal(restartOffer).single()
        assertEquals(sdp, bob2.signals().open(restart)!!.iceRestart.sdp)
    }

    @Test
    fun `signals without secrets pass through untouched both ways`() = runBlocking {
        network.connectAll()
        val ringing = signal(bob1, alice, 1) { setRinging(CallSignal.RingingNotice.getDefaultInstance()) }
        val normal = CallSignal.HangupDetail.newBuilder().setReason(CallSignal.HangupDetail.Reason.NORMAL)
        val hangup = signal(alice, bob1, 0) { setHangup(normal) }
        val turn = CallSignal.newBuilder().setCallId(ByteString.copyFromUtf8("call-1"))
            .setTurnCredentials(com.aether.core.proto.wire.TurnCredentials.newBuilder().setUsername("1:u").setPassword("p")).build()
        assertEquals(listOf(ringing), bob1.signals().seal(ringing))
        assertEquals(listOf(hangup), alice.signals().seal(hangup))
        assertSame(turn, alice.signals().open(turn))
        assertSame(hangup, bob1.signals().open(hangup))
    }

    @Test
    fun `unsealed, re-addressed or re-typed content is dropped`() = runBlocking {
        network.connectAll()
        assertNull("cleartext SDP must not be accepted", bob1.signals().open(offer().toBuilder().setToDevice(1).build()))

        val moved = alice.signals().seal(offer()).single { it.toDevice == 1 }.toBuilder()
            .setCallId(ByteString.copyFromUtf8("call-2")).build()
        assertNull(bob1.signals().open(moved))

        val sealed = alice.signals().seal(offer()).single { it.toDevice == 1 }.offer.sealed
        val retyped = signal(alice, bob1, 1) { setIceRestart(CallSignal.IceRestartOffer.newBuilder().setSealed(sealed)) }
        assertNull(bob1.signals().open(retyped))

        val spoofed = alice.signals().seal(offer()).single { it.toDevice == 1 }.toBuilder()
            .setFromUser(ByteString.copyFrom(Ulid.parse(bob2.userId).toBytes())).setFromDevice(2).build()
        assertNull("a signal decrypts only under the session of the device the gateway stamped", bob1.signals().open(spoofed))
    }

    @Test
    fun `a callee without any reachable session is an error, never a cleartext send`() = runBlocking {
        val stranger = network.device("carol")
        val e = assertThrows(CallSignalSealException::class.java) {
            runBlocking { alice.signals().seal(signal(alice, stranger, 0) { setOffer(CallSignal.SdpOffer.newBuilder().setSdp(sdp)) }) }
        }
        assertTrue(e is java.io.IOException)
    }
}
