package com.aether.core.sync.prekey

import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.identity.IdentityKeyPair
import com.aether.core.crypto.identity.PersistentIdentityStore
import com.aether.core.crypto.identity.PersistentPreKeyStore
import com.aether.core.crypto.identity.PreKeyGenerator
import com.aether.core.crypto.identity.ProtocolAddress
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.crypto.prekey.PreKeyUpload
import com.aether.core.crypto.session.PersistentSessionStore
import com.aether.core.crypto.session.SessionManager
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.UserEntity
import com.aether.core.network.http.ApiException
import com.aether.core.proto.wire.OneTimePreKey
import com.aether.core.proto.wire.PqPreKey
import com.aether.core.proto.wire.PreKeyBundle
import com.aether.core.proto.wire.SignedPreKey
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.testing.inMemoryDatabase
import com.google.protobuf.ByteString
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionBootstrapperTest {
    private val clock = FakeClock()
    private val random = SecureRandom()
    private val db: AetherDatabase = inMemoryDatabase(clock)
    private val blobs = InMemorySecureBlobStore()
    private val identity = PersistentIdentityStore(blobs, clock, random)
    private val sessions = SessionManager(identity, PersistentPreKeyStore(blobs, random), PersistentSessionStore(blobs), clock, random)
    private val peer = IdentityKeyPair.generate(random)
    private val gen = PreKeyGenerator(random)

    private val source = FakeSource()
    private val bootstrapper = SessionBootstrapper(source, sessions, db.userDao(), db.deviceDao(), clock, retryAfterMillis = 1_000)

    private class FakeSource : PreKeyBundleSource {
        val calls = mutableListOf<Pair<Ulid, Int?>>()
        var reply: (Int?) -> List<PreKeyBundle> = { emptyList() }

        override suspend fun fetchBundles(user: Ulid, deviceId: Int?): List<PreKeyBundle> {
            calls += user to deviceId
            return reply(deviceId)
        }
    }

    @Before
    fun setUp() = runBlocking {
        identity.createLocalIdentity()
        Unit
    }

    @After
    fun tearDown() = db.close()

    private fun bundle(device: Int, withPq: Boolean = true): PreKeyBundle {
        val spk = gen.signedPreKey(peer, device * 10, 0)
        val opk = gen.oneTimePreKeys(device * 100, 1).single()
        val kpk = gen.kyberPreKey(peer, device * 10 + 1, 0, lastResort = false)
        return PreKeyBundle.newBuilder()
            .setRegistrationId(4000 + device)
            .setDeviceId(device)
            .setIdentityKey(ByteString.copyFrom(peer.publicKey.signingKey))
            .setIdentityAgreementKey(ByteString.copyFrom(peer.publicKey.agreementKey))
            .setIdentityAgreementSignature(ByteString.copyFrom(PreKeyUpload.agreementSignature(peer)))
            .setSignedPrekey(
                SignedPreKey.newBuilder().setKeyId(spk.id).setPublicKey(ByteString.copyFrom(spk.keyPair.publicKey))
                    .setSignature(ByteString.copyFrom(spk.signature)),
            )
            .setOneTimePrekey(OneTimePreKey.newBuilder().setKeyId(opk.id).setPublicKey(ByteString.copyFrom(opk.keyPair.publicKey)))
            .apply {
                if (withPq) {
                    setPqPrekey(
                        PqPreKey.newBuilder().setKeyId(kpk.id).setPublicKey(ByteString.copyFrom(kpk.keyPair.publicKey))
                            .setSignature(ByteString.copyFrom(kpk.signature)),
                    )
                }
            }
            .build()
    }

    private suspend fun knownPeer() {
        val now = Instant.ofEpochMilli(clock.nowMillis())
        db.userDao().upsert(UserEntity(id = PEER, displayName = "Bob", createdAt = now, updatedAt = now))
    }

    @Test
    fun `all-device requests fetch every bundle and record new devices of known users`() = runTest {
        knownPeer()
        source.reply = { listOf(bundle(1), bundle(2)) }
        assertEquals(2, bootstrapper.establish(listOf(DeviceAddress(PEER, DeviceAddress.ALL_DEVICES), DeviceAddress(PEER, 1))))
        assertEquals(listOf(Ulid.parse(PEER) to null), source.calls)
        assertTrue(sessions.hasSession(ProtocolAddress(PEER, 1)))
        assertTrue(sessions.hasSession(ProtocolAddress(PEER, 2)))
        val device = db.deviceDao().get(PEER, 2)
        assertNotNull(device)
        assertEquals(4002, device!!.registrationId)

        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        assertEquals(Ulid.parse(PEER) to 1, source.calls.last())
    }

    @Test
    fun `devices of unknown users get sessions but no directory rows`() = runTest {
        source.reply = { device -> listOf(bundle(device!!)) }
        assertEquals(1, bootstrapper.establish(listOf(DeviceAddress(PEER, 3))))
        assertNull(db.deviceDao().get(PEER, 3))
        assertTrue(sessions.hasSession(ProtocolAddress(PEER, 3)))
    }

    @Test
    fun `missing bundles and fetch failures are not retried within the back-off window`() = runTest {
        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        assertEquals(1, source.calls.size)

        clock.advanceBy(1_001)
        source.reply = { throw IOException("offline") }
        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        assertEquals(2, source.calls.size)
        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        assertEquals(2, source.calls.size)

        clock.advanceBy(1_001)
        source.reply = { listOf(bundle(1)) }
        assertEquals(1, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
    }

    @Test
    fun `a device still being linked is looked for again at once, a hopeless one only now and then`() = runTest {
        knownPeer()
        source.reply = { listOf(bundle(1)) }
        repeat(2) { assertEquals(emptyList<DeviceAddress>(), bootstrapper.discover(PEER, count = 3).filter { it.deviceId != 1 }) }
        source.reply = { listOf(bundle(1), bundle(2)) }
        assertEquals(listOf(DeviceAddress(PEER, 2)), bootstrapper.discover(PEER, count = 3))

        repeat(10) { bootstrapper.discover(PEER, count = 3) }
        val calls = source.calls.size
        assertEquals(3 + SessionBootstrapper.EARLY_LOOKUPS, calls)
        clock.advanceBy(1_001)
        bootstrapper.discover(PEER, count = 3)
        assertEquals(calls + 1, source.calls.size)
    }

    @Test
    fun `a throttled fetch waits for the gateway's retry hint`() = runTest {
        source.reply = { throw ApiException(429, "rate_limited", retryAfterMillis = 1_200_000) }
        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        clock.advanceBy(1_001)
        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        assertEquals("the 1 s back-off is not enough", 1, source.calls.size)
        clock.advanceBy(1_200_000)
        source.reply = { listOf(bundle(1)) }
        assertEquals(1, bootstrapper.establish(listOf(DeviceAddress(PEER, 1))))
        assertEquals(2, source.calls.size)
    }

    @Test
    fun `unusable bundles and out of range devices are skipped`() = runTest {
        knownPeer()
        source.reply = { listOf(bundle(1, withPq = false), bundle(200), bundle(2)) }
        assertEquals(1, bootstrapper.establish(listOf(DeviceAddress(PEER, DeviceAddress.ALL_DEVICES))))
        assertFalse(sessions.hasSession(ProtocolAddress(PEER, 1)))
        assertTrue(sessions.hasSession(ProtocolAddress(PEER, 2)))
        assertNull(db.deviceDao().get(PEER, 200))
    }

    @Test
    fun `refreshing replaces an existing session once per interval`() = runTest {
        val address = DeviceAddress(PEER, 1)
        assertFalse("nothing published", bootstrapper.refresh(address))
        source.reply = { listOf(bundle(1)) }
        bootstrapper.establish(listOf(address))
        val fetched = source.calls.size
        assertTrue(bootstrapper.refresh(address))
        assertTrue(bootstrapper.refresh(address))
        assertEquals("one prekey per interval, however often it is asked for", fetched + 1, source.calls.size)
        clock.advanceBy(SessionBootstrapper.REFRESH_INTERVAL_MS)
        assertTrue(bootstrapper.refresh(address))
        assertEquals(fetched + 2, source.calls.size)
    }

    @Test
    fun `malformed user ids are ignored without a fetch`() = runTest {
        assertEquals(0, bootstrapper.establish(listOf(DeviceAddress("not-a-user", 1))))
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun `start serves the needs flow and wakes the outbox only when sessions were created`() = runTest {
        source.reply = { device -> listOf(bundle(device!!)) }
        val needs = MutableSharedFlow<List<DeviceAddress>>()
        var wakes = 0
        val scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val job = bootstrapper.start(scope, needs) { wakes++ }
        needs.emit(listOf(DeviceAddress(PEER, 1)))
        needs.emit(listOf(DeviceAddress(PEER, 1)))
        assertEquals(1, wakes)
        job.cancel()
    }

    private companion object {
        const val PEER = "01HZZZZZZZZZZZZZZZZZZZZZZB"
    }
}
