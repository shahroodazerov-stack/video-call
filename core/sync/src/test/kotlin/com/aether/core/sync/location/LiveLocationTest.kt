package com.aether.core.sync.location

import com.aether.core.common.id.Ulid
import com.aether.core.database.model.MessageType
import com.aether.core.network.nqe.NetworkProfile
import com.aether.core.sync.groups.GroupNetwork
import com.aether.core.sync.groups.NewGroup
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 115 — static pins and live location over the sealed group pipeline. */
@RunWith(RobolectricTestRunner::class)
class LiveLocationTest {
    private val net = GroupNetwork()
    private val alice = net.device("alice")
    private val bob = net.device("bob")
    private val carol = net.device("carol")

    private suspend fun group(): Ulid {
        net.connectAll()
        val id = alice.groups.createGroup(NewGroup("Hike", null, listOf(bob.userId, carol.userId)))
        net.deliverAll()
        return id
    }

    @Test
    fun `a static pin carries coordinates and a locally rendered thumbnail`() = runBlocking<Unit> {
        val chat = group()
        val id = alice.locations.sendPin(chat, LocationFix(38.7223, -9.1393, accuracyMeters = 12f, atMillis = 0), label = " Praça ")
        net.deliverAll()
        val mine = requireNotNull(alice.db.messageDao().location(id))
        assertEquals("Praça", mine.label)
        assertTrue(File(requireNotNull(mine.mapThumbnailPath)).length() > 0)
        val theirs = requireNotNull(bob.db.messageDao().location(id))
        assertEquals(38.7223, theirs.latitude, 1e-6)
        assertEquals(-9.1393, theirs.longitude, 1e-6)
        assertFalse(theirs.isLive)
        assertEquals(MessageType.LOCATION, bob.db.messageDao().get(id)?.type)
        assertNull(theirs.mapThumbnailPath)
        assertNotNull(bob.locations.thumbnailFor(id))
        assertNotNull(bob.db.messageDao().location(id)?.mapThumbnailPath)
    }

    @Test
    fun `live updates move the same bubble and stop for everyone`() = runBlocking<Unit> {
        val chat = group()
        alice.locationSource.current = LocationFix(38.70, -9.14, 20f, atMillis = net.clock.nowMillis())
        val id = requireNotNull(alice.locations.startLive(chat, LiveDuration.MINUTES_15))
        net.deliverAll()
        assertEquals(listOf(true), alice.keeperStates)
        assertEquals(MessageType.LIVE_LOCATION, bob.db.messageDao().get(id)?.type)
        val until = requireNotNull(bob.db.messageDao().location(id)?.liveUntil)
        assertEquals(net.now().plusSeconds(15 * 60), until)
        assertEquals(LiveLocationPolicy.cadence(NetworkProfile.STANDARD_4G, false), alice.locationSource.requested.last())

        net.clock.advanceBy(11_000)
        alice.locationSource.emit(LocationFix(38.71, -9.14, 15f, atMillis = net.clock.nowMillis()))
        eventually { alice.locations.observeShare(chat).first()?.seq == 1 }
        net.deliverAll()
        val moved = requireNotNull(bob.db.messageDao().location(id))
        assertEquals(38.71, moved.latitude, 1e-6)
        assertTrue(moved.isLive)

        // Too soon and too close: throttled, nothing is sent.
        val frames = alice.sentFrames.size
        net.clock.advanceBy(2_000)
        alice.locationSource.emit(LocationFix(38.7101, -9.14, 15f, atMillis = net.clock.nowMillis()))
        delay(SETTLE_MILLIS)
        assertEquals(frames, alice.sentFrames.size)
        assertEquals(1, alice.locations.observeShare(chat).first()?.seq)

        alice.locations.stopLive(chat)
        net.deliverAll()
        assertFalse(requireNotNull(carol.db.messageDao().location(id)).isLive)
        assertNull(alice.locations.observeShare(chat).first())
        assertEquals(listOf(true, false), alice.keeperStates)
    }

    @Test
    fun `stopping all shares ends each one for everyone and releases the keeper`() = runBlocking<Unit> {
        val first = group()
        val second = group()
        alice.locationSource.current = LocationFix(38.70, -9.14, 20f, atMillis = net.clock.nowMillis())
        val a = requireNotNull(alice.locations.startLive(first, LiveDuration.MINUTES_15))
        val b = requireNotNull(alice.locations.startLive(second, LiveDuration.HOUR_1))
        net.deliverAll()
        net.clock.advanceBy(5_000)

        alice.locations.stopAll()
        net.deliverAll()
        assertFalse(requireNotNull(bob.db.messageDao().location(a)).isLive)
        assertFalse(requireNotNull(bob.db.messageDao().location(b)).isLive)
        assertTrue(alice.locations.observeShares().first().isEmpty())
        assertEquals(false, alice.keeperStates.last())
    }

    @Test
    fun `only the sharer can move a live location`() = runBlocking<Unit> {
        val chat = group()
        alice.locationSource.current = LocationFix(10.0, 20.0, atMillis = net.clock.nowMillis())
        val id = requireNotNull(alice.locations.startLive(chat, LiveDuration.HOUR_1))
        net.deliverAll()
        // Bob forges an update for Alice's share by reusing her message id.
        bob.locationSource.current = LocationFix(0.0, 0.0, atMillis = net.clock.nowMillis())
        bob.db.dbMetaDao().put(
            com.aether.core.database.entity.DbMetaEntity(
                "location.live",
                """[{"chatId":"$chat","messageId":"$id","untilMillis":${net.clock.nowMillis() + 3_600_000}}]""",
                net.now(),
            ),
        )
        net.clock.advanceBy(60_000)
        val cadence = LiveLocationPolicy.cadence(NetworkProfile.STANDARD_4G, false)
        bob.locations.onFix(LocationFix(1.0, 1.0, atMillis = net.clock.nowMillis()), cadence)
        net.deliverAll()
        assertEquals(10.0, requireNotNull(carol.db.messageDao().location(id)).latitude, 1e-6)
    }

    /** Location updates arrive on Room's observer thread; wait (bounded) for their effect. */
    private suspend fun eventually(condition: suspend () -> Boolean) {
        repeat(SETTLE_MILLIS.toInt()) {
            if (condition()) return
            delay(1)
        }
        assertTrue("condition not reached", condition())
    }

    @Test
    fun `cadence slows down on 2G and on low battery`() {
        val wifi = LiveLocationPolicy.cadence(NetworkProfile.UNLIMITED_WIFI, batteryLow = false)
        val survival = LiveLocationPolicy.cadence(NetworkProfile.SURVIVAL_2G, batteryLow = false)
        val tired = LiveLocationPolicy.cadence(NetworkProfile.SURVIVAL_2G, batteryLow = true)
        assertTrue(survival.intervalMillis >= 12 * wifi.intervalMillis)
        assertEquals(2 * survival.intervalMillis, tired.intervalMillis)
        val a = LocationFix(0.0, 0.0, atMillis = 0)
        assertFalse(LiveLocationPolicy.shouldSend(a, a.copy(latitude = 0.0001, atMillis = survival.intervalMillis), survival))
        assertTrue(LiveLocationPolicy.shouldSend(a, a.copy(latitude = 0.001, atMillis = survival.intervalMillis), survival))
        assertTrue(LiveLocationPolicy.shouldSend(a, a.copy(atMillis = survival.heartbeatMillis), survival))
        assertEquals(111_195.0, LiveLocationPolicy.distanceMeters(a, a.copy(latitude = 1.0)), 1.0)
    }

    @Test
    fun `mercator geometry matches the tile grid`() {
        assertEquals(128.0, MapProjection.worldX(0.0, 0), 1e-9)
        assertEquals(128.0, MapProjection.worldY(0.0, 0), 1e-9)
        assertEquals(2.387, MapProjection.metersPerPixel(0.0, 16), 0.01)
        val step = MapProjection.gridStepDegrees(16, 384)
        assertTrue(step > 0.0 && step <= 0.01)
    }
}

private const val SETTLE_MILLIS = 500L
