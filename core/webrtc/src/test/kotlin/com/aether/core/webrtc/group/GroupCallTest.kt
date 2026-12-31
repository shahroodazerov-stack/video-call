package com.aether.core.webrtc.group

import com.aether.core.webrtc.e2ee.CallMediaKeyRing
import com.aether.core.webrtc.net.CallNetworkProfile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GroupCallTest {
    private fun pubs(n: Int) = (0 until n).map { VideoPublicationRef("p$it", "TR_$it", screenShare = false) }

    @Test
    fun `only visible tiles are subscribed, sized to the tile`() {
        val visible = listOf(TileViewport("p0", 1080, 1200), TileViewport("p1", 540, 400), TileViewport("p2", 320, 180))
        val plan = TileSubscriptionPlanner.plan(pubs(64), visible, CallNetworkProfile.STANDARD_4G)
        assertEquals(64, plan.size)
        assertEquals(3, plan.values.count { it.subscribed })
        assertEquals(TileQuality.HIGH, plan.getValue("TR_0").quality)
        assertEquals(TileQuality.MEDIUM, plan.getValue("TR_1").quality)
        assertEquals(TileQuality.LOW, plan.getValue("TR_2").quality)
        assertFalse(plan.getValue("TR_63").subscribed)
    }

    @Test
    fun `network budget caps video subscriptions and screen share wins`() {
        val visible = (0 until 12).map { TileViewport("p$it", 270, 240) } + TileViewport("p5", 1920, 1080, screenShare = true)
        val publications = pubs(12) + VideoPublicationRef("p5", "TR_SS", screenShare = true)
        val plan3g = TileSubscriptionPlanner.plan(publications, visible, CallNetworkProfile.CONSTRAINED_3G)
        assertEquals(4, plan3g.values.count { it.subscribed })
        assertTrue(plan3g.getValue("TR_SS").subscribed)
        assertEquals(TileQuality.MEDIUM, plan3g.getValue("TR_SS").quality, "text needs more than the smallest layer")
        val cameras3g = plan3g.filter { (sid, tile) -> sid != "TR_SS" && tile.subscribed }.values
        assertEquals(setOf(TileQuality.LOW), cameras3g.map { it.quality }.toSet(), "3G caps every camera at LOW")
        assertEquals(9, TileSubscriptionPlanner.plan(publications, visible, CallNetworkProfile.STANDARD_4G).values.count { it.subscribed })
        assertEquals(0, TileSubscriptionPlanner.plan(publications, visible, CallNetworkProfile.SURVIVAL_2G).values.count { it.subscribed })
        val saver = TileSubscriptionPlanner.plan(publications, visible, CallNetworkProfile.UNLIMITED_WIFI, audioOnlySaver = true)
        assertEquals(0, saver.values.count { it.subscribed })
    }

    @Test
    fun `a slow link takes few small pictures, and of a member that sends no other everyone takes the small one`() {
        val publications = pubs(4)
        val visible = publications.map { TileViewport(it.participantId, 1_600, 1_000) }
        fun plan(most: VideoBudget.Step, small: Set<String> = emptySet()) =
            TileSubscriptionPlanner.plan(publications, visible, CallNetworkProfile.UNLIMITED_WIFI, most = most, sendingSmall = small)
        assertEquals(0, plan(VideoBudget.Step.NONE).values.count { it.subscribed })
        assertEquals(listOf(TileQuality.LOW), plan(VideoBudget.Step.ONE).values.filter { it.subscribed }.map { it.quality })
        val mixed = plan(VideoBudget.Step.HIGH, setOf(publications[0].participantId))
        assertEquals(TileQuality.LOW, mixed.getValue(publications[0].trackSid).quality)
        assertEquals(TileQuality.HIGH, mixed.getValue(publications[1].trackSid).quality)
    }

    @Test
    fun `data messages are sealed per sender and cannot be forged`() {
        val alice = "aa:1"
        val bob = "bb:1"
        val mallory = "cc:1"
        val aliceRing = CallMediaKeyRing(alice)
        val bobRing = CallMediaKeyRing(bob)
        val aliceSealer = GroupDataSealer(aliceRing)
        val bobSealer = GroupDataSealer(bobRing)
        assertNull(aliceSealer.seal("reaction", byteArrayOf(1)), "no key yet")
        val key = aliceRing.rotateLocal()
        bobRing.installRemote(alice, key.keyIndex, key.material.copyOf())

        val sealed = aliceSealer.seal("reaction", "👍".toByteArray())!!
        assertArrayEquals("👍".toByteArray(), bobSealer.open(alice, "reaction", sealed))
        assertNull(bobSealer.open(alice, "reaction", sealed), "replay rejected")
        val second = aliceSealer.seal("reaction", byteArrayOf(2))!!
        assertNull(bobSealer.open(mallory, "reaction", second), "sender identity bound to key id")
        assertNull(bobSealer.open(alice, "hand", second), "topic is authenticated")
        assertNotEquals(GroupDataSealer.participantTag(alice), GroupDataSealer.participantTag(bob))
    }
}
