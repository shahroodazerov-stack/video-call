package com.aether.core.sync.account

import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.device.DeviceLabel
import com.aether.core.crypto.device.DevicePlatformKind
import com.aether.core.crypto.identity.IdentityKeyPair
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.PersistentIdentityStore
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.database.AetherDatabase
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.DevicePlatform
import com.aether.core.sync.outbox.DeviceAddress
import com.aether.core.sync.testing.inMemoryDatabase
import java.security.SecureRandom
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.function.ThrowingRunnable
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 164 — QR linking end to end against an in-memory gateway, the Room device list and new-device alerts. */
@RunWith(RobolectricTestRunner::class)
class DeviceLinkManagerTest {
    private val clock = FakeClock(Instant.parse("2026-12-17T15:00:00Z").toEpochMilli())
    private val random = SecureRandom()
    private val account = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD")
    private val gateway = FakeGateway()
    private var published = false
    private val primary = Side(1, DeviceLabel("Pixel 9 Pro", DevicePlatformKind.Android))
    private val companion = Side(null, DeviceLabel("Galaxy Tab S10", DevicePlatformKind.Android))

    @After
    fun tearDown() {
        primary.db.close()
        companion.db.close()
    }

    /** The gateway's device registry, provisioning mailbox and link codes for one account. */
    private inner class FakeGateway {
        val devices = sortedMapOf<Int, Triple<Int, Instant, ByteArray?>>()
        val parked = mutableMapOf<String, ByteArray>()
        val codes = mutableSetOf<String>()

        fun forDevice(self: () -> Int?) = object : LinkGateway {
            override suspend fun mintLinkCode() = ByteArray(32).also { random.nextBytes(it); codes += it.toList().toString() }

            override suspend fun putProvisioning(provisioningId: ByteArray, envelope: ByteArray) {
                check(parked.put(provisioningId.toList().toString(), envelope) == null)
            }

            override suspend fun takeProvisioning(provisioningId: ByteArray) = parked.remove(provisioningId.toList().toString())

            override suspend fun listDevices(selfDeviceId: Int) = devices.map { (id, d) ->
                LinkedDevice(id, d.first, d.second.toString(), d.second.plusSeconds(60).toString(), id == self(), d.third)
            }

            override suspend fun removeDevice(deviceId: Int) {
                devices.remove(deviceId)
            }
        }

        fun redeem(code: ByteArray, registrationId: Int, label: ByteArray?): Int {
            check(codes.remove(code.toList().toString())) { "unknown link code" }
            val id = (2..6).first { it !in devices }
            devices[id] = Triple(registrationId, Instant.ofEpochMilli(clock.nowMillis()), label)
            return id
        }
    }

    private inner class Side(deviceId: Int?, label: DeviceLabel) {
        val db: AetherDatabase = inMemoryDatabase(clock)
        val accounts = AccountStore(InMemorySecureBlobStore())
        val identity: IdentityStore = PersistentIdentityStore.inMemory(clock, random)
        val alerts = mutableListOf<Pair<Int, String?>>()
        val connected = mutableSetOf<DeviceAddress>()
        var deviceId: Int? = deviceId
        val manager = DeviceLinkManager(
            accounts,
            gateway.forDevice { this.deviceId },
            identity,
            { provision, self ->
                identity.importLocalIdentity(provision.identity, 4242)
                val id = gateway.redeem(provision.provisioningCode, 4242, self.seal(provision.identity, random))
                this.deviceId = id
                save(id, primary = false)
                accounts.current()!!.toState()
            },
            db.deviceDao(),
            { id, name -> alerts += id to name },
            label,
            clock,
            SingleAetherDispatchers(Dispatchers.Unconfined),
            random,
            { device -> published && connected.add(device) },
        )

        suspend fun save(id: Int, primary: Boolean) {
            val self = UserEntity(id = account.toString(), displayName = "Ada", isSelf = true, createdAt = now(), updatedAt = now())
            db.userDao().upsert(self)
            accounts.save(AccountRecord(account, id, primary, "Ada", ByteArray(32) { 1 }, clock.nowMillis(), true))
        }
    }

    private fun now() = Instant.ofEpochMilli(clock.nowMillis())

    private suspend fun registerPrimary(): IdentityKeyPair {
        val identity = primary.identity.createLocalIdentity()
        primary.save(1, primary = true)
        gateway.devices[1] = Triple(77, now(), null)
        return identity
    }

    @Test
    fun companionLinksThroughTheQrCodeAndBothListsAgree(): Unit = runBlocking {
        val identity = registerPrimary()
        primary.manager.refresh()
        val link = companion.manager.startCompanionLink()
        val waiting = async { companion.manager.awaitProvision(link, pollMillis = 5) }

        val approved = primary.manager.approveCompanion(link.qrContent)
        val shownOnPrimary = approved.verificationCode
        val pending = checkNotNull(waiting.await())
        assertEquals(shownOnPrimary, pending.verificationCode)
        assertArrayEquals("both sides address the same history transfer", approved.transferId, pending.transferId)

        clock.advanceBy(1_000)
        val state = companion.manager.completeCompanionLink(pending)
        assertEquals(2, state.deviceId)
        assertTrue(!state.isPrimary)
        assertArrayEquals(identity.publicKey.serialize(), companion.identity.getIdentityKeyPair().publicKey.serialize())
        assertTrue("one envelope, one code", gateway.parked.isEmpty() && gateway.codes.isEmpty())

        assertEquals(listOf(2), primary.manager.refresh())
        assertTrue("approved on this device: no alert", primary.alerts.isEmpty())
        val seenByPrimary = primary.manager.selfDevices.first()
        assertEquals(listOf(1, 2), seenByPrimary.map { it.deviceId })
        assertEquals(listOf("Pixel 9 Pro", "Galaxy Tab S10"), seenByPrimary.map { it.name })
        assertEquals(DevicePlatform.ANDROID, seenByPrimary[1].platform)
        assertTrue(seenByPrimary[0].isCurrentDevice)

        val seenByCompanion = companion.manager.selfDevices.first()
        assertEquals(listOf(2, 1), seenByCompanion.map { it.deviceId })
        assertNull("the primary never published a label", seenByCompanion[1].name)
        assertTrue(companion.alerts.isEmpty())
    }

    @Test
    fun theHistoryWaitsUntilTheCompanionCanBeWrittenTo(): Unit = runBlocking {
        registerPrimary()
        val link = companion.manager.startCompanionLink()
        primary.manager.approveCompanion(link.qrContent)
        assertFalse("nobody joined", primary.manager.awaitCompanion(pollMillis = 1, timeoutMillis = 20))
        companion.manager.completeCompanionLink(checkNotNull(companion.manager.awaitProvision(link, pollMillis = 5)))
        assertFalse("no prekeys yet", primary.manager.awaitCompanion(pollMillis = 1, timeoutMillis = 20))
        assertTrue("nothing is sent to it before", primary.manager.selfDevices.first().none { it.deviceId == 2 })
        published = true
        assertTrue(primary.manager.awaitCompanion(pollMillis = 1))
        assertEquals(setOf(DeviceAddress(account.toString(), 2)), primary.connected)
        assertEquals(listOf(1, 2), primary.manager.selfDevices.first().map { it.deviceId })
    }

    @Test
    fun devicesThatAppearWithoutApprovalHereRaiseAnAlert(): Unit = runBlocking {
        val identity = registerPrimary()
        assertEquals(emptyList<Int>(), primary.manager.refresh())
        gateway.devices[2] = Triple(5, now(), DeviceLabel("Unknown laptop", DevicePlatformKind.Desktop).seal(identity, random))
        gateway.devices[3] = Triple(6, now(), byteArrayOf(1, 2, 3))
        assertEquals(listOf(2, 3), primary.manager.refresh())
        assertEquals(listOf(2 to "Unknown laptop", 3 to null), primary.alerts)
        assertEquals(DevicePlatform.DESKTOP, primary.manager.selfDevices.first()[1].platform)

        // A refresh that changes nothing stays quiet; a slot reused by a different device alerts again.
        primary.manager.refresh()
        gateway.devices[3] = Triple(9, now().plusSeconds(30), null)
        primary.manager.refresh()
        assertEquals(3, primary.alerts.size)
    }

    @Test
    fun revokingLogsTheCompanionOutEverywhere(): Unit = runBlocking {
        registerPrimary()
        gateway.devices[2] = Triple(5, now(), null)
        primary.manager.refresh()
        primary.manager.revoke(2)
        assertTrue(2 !in gateway.devices)
        primary.manager.refresh()
        val revoked = primary.manager.selfDevices.first().single { it.deviceId == 2 }
        assertNotNull(revoked.revokedAt)
        assertThrows(IllegalArgumentException::class.java, ThrowingRunnable { runBlocking { primary.manager.revoke(1) } })
    }

    @Test
    fun badCodesAndSilenceFailClosed(): Unit = runBlocking {
        registerPrimary()
        assertThrows(
            MalformedDataException::class.java,
            ThrowingRunnable { runBlocking { primary.manager.approveCompanion("https://evil") } },
        )
        val link = companion.manager.startCompanionLink()
        assertNull(companion.manager.awaitProvision(link, pollMillis = 5, timeoutMillis = 50))
        assertTrue(gateway.codes.isEmpty())
    }
}
