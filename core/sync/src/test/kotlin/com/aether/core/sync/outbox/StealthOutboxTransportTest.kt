package com.aether.core.sync.outbox

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.database.model.OutboxPriority
import com.aether.core.network.http.AetherHttpClient
import com.aether.core.network.http.AuthenticatedHttp
import com.aether.core.network.http.HttpEngineKind
import com.aether.core.network.http.HttpRequest
import com.aether.core.network.http.HttpResponse
import com.aether.core.network.http.NetworkConfig
import com.aether.core.network.stealth.BridgePool
import com.aether.core.network.stealth.PinnedDohResolver
import com.aether.core.network.transport.StealthConnector
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.ClientFrame
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.ServerFrame
import com.aether.core.proto.wire.ServerReceipt
import com.google.protobuf.ByteString
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StealthOutboxTransportTest {
    @Test
    fun deliveryKeyDirectoryStoresValidatesAndPublishesKeys() = runTest {
        val dir = DeliveryKeyDirectory()
        val peer = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAV")
        val key = ByteArray(32) { (it + 1).toByte() }
        dir.putPeerKey(peer, key)
        assertArrayEquals(key, dir.getPeerKey(peer))
        dir.removePeerKey(peer)
        assertNull(dir.getPeerKey(peer))

        assertTrue(runCatching { dir.putPeerKey(peer, ByteArray(8)) }.isFailure)

        val requests = mutableListOf<HttpRequest>()
        val fakeClient = object : AetherHttpClient {
            override val engine = HttpEngineKind.OKHTTP
            override suspend fun execute(request: HttpRequest): HttpResponse {
                requests += request
                return HttpResponse(204, emptyMap(), ByteArray(0), "h2", HttpEngineKind.OKHTTP)
            }
        }
        val authed = AuthenticatedHttp(
            clientSource = { fakeClient },
            tokens = { "tok" },
            config = NetworkConfig(apiBaseUrl = "https://gateway.example"),
        )
        assertTrue(dir.publishOwnKey(authed, key))
        assertEquals("PUT", requests.single().method)
        assertTrue(requests.single().url.endsWith("v1/account/delivery-key"))
    }

    @Test
    fun stealthOutboxTransportDelegatesWhenIneligibleOrUnreachable() = runTest {
        val clock = FakeClock(1_750_000_000_000L)
        val pool = BridgePool(clock, initialBridges = emptyList(), initialEnabled = false)
        val stealth = StealthConnector(pool, PinnedDohResolver(emptyList(), fallbackSystemDns = false))
        val dir = DeliveryKeyDirectory()
        val peer = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAV")
        val msgId = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FBW")
        var delegated = 0
        val delegate = OutboxTransport { _, _ ->
            delegated++
            ServerFrame.newBuilder()
                .setReceipt(ServerReceipt.newBuilder().setMessageId(msgId.toByteString()))
                .build()
        }
        val transport = StealthOutboxTransport(delegate, pool, stealth, dir, nowMillis = clock::nowMillis)
        val frame = ClientFrame.newBuilder()
            .setSeq(1)
            .setSend(
                EncryptedMessage.newBuilder()
                    .setId(msgId.toByteString())
                    .setRecipient(peer.toByteString())
                    .setRecipientDevice(1)
                    .setType(EncryptedMessage.Type.UNIDENTIFIED_SENDER)
                    .setCiphertext(ByteString.copyFromUtf8("sealed")),
            )
            .build()

        // Stealth disabled -> delegates directly.
        transport.send(OutboxPriority.P1_TEXT_MESSAGES, frame)
        assertEquals(1, delegated)

        // Stealth enabled, no peer delivery key -> delegates.
        pool.setStealthEnabled(true)
        transport.send(OutboxPriority.P1_TEXT_MESSAGES, frame)
        assertEquals(2, delegated)

        // Stealth enabled + peer key present + no bridges (IOException) -> falls back to delegate.
        dir.putPeerKey(peer, ByteArray(32) { 0x55 })
        transport.send(OutboxPriority.P1_TEXT_MESSAGES, frame)
        assertEquals(3, delegated)
    }
}
