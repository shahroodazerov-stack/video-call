package com.aether.core.webrtc.group

import com.aether.core.common.time.FakeClock
import com.aether.core.webrtc.group.layout.GridShape
import com.aether.core.webrtc.group.layout.GroupLayoutMode
import com.aether.core.webrtc.group.layout.GroupLayoutPlanner
import com.aether.core.webrtc.group.layout.SpeakerRanker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GroupLayoutTest {
    private fun member(id: String, order: Int, speaking: Boolean = false, level: Float = 0f, local: Boolean = false) =
        GroupParticipant(id, id, isLocal = local, audioLevel = level, speaking = speaking, joinOrder = order)

    @Test
    fun `grid shapes follow 2x2, 3x2 and 4x2 and rotate in portrait`() {
        assertEquals(GridShape(1, 1), GroupLayoutPlanner.shapeFor(1, portrait = false))
        assertEquals(GridShape(2, 2), GroupLayoutPlanner.shapeFor(4, portrait = false))
        assertEquals(GridShape(3, 2), GroupLayoutPlanner.shapeFor(5, portrait = false))
        assertEquals(GridShape(4, 2), GroupLayoutPlanner.shapeFor(8, portrait = false))
        assertEquals(GridShape(2, 4), GroupLayoutPlanner.shapeFor(8, portrait = true))
        assertEquals(GridShape(1, 2), GroupLayoutPlanner.shapeFor(2, portrait = true))
    }

    @Test
    fun `grid pages through 8 tiles and centres a short last row`() {
        val ids = (0 until 20).map { "p$it" }
        val first = GroupLayoutPlanner.layout(ids, GroupLayoutMode.GRID, 1600, 900)
        assertEquals(8, first.tiles.size)
        assertEquals(3, first.pageCount)
        val last = GroupLayoutPlanner.layout(ids, GroupLayoutMode.GRID, 1600, 900, page = 9)
        assertEquals(2, last.page)
        assertEquals(listOf("p16", "p17", "p18", "p19"), last.tiles.map { it.participantId })

        val three = GroupLayoutPlanner.layout(listOf("a", "b", "c"), GroupLayoutMode.GRID, 1000, 1000)
        val bottom = three.tiles.last()
        assertEquals((1000 - bottom.width) / 2, bottom.x, "lone tile on the last row is centred")
        assertTrue(three.tiles.all { it.x + it.width <= 1000 && it.y + it.height <= 1000 })
    }

    @Test
    fun `spotlight shows one main tile and a filmstrip, screen share takes the stage`() {
        val ids = listOf("a", "b", "c", "d")
        val spot = GroupLayoutPlanner.layout(ids, GroupLayoutMode.SPOTLIGHT, 1080, 1920)
        assertEquals("a", spot.tiles.single().participantId)
        assertEquals(listOf("b", "c", "d"), spot.filmstrip)
        val share = GroupLayoutPlanner.layout(ids, GroupLayoutMode.GRID, 1080, 1920, screenShareId = "c")
        assertTrue(share.tiles.single().screenShare)
        assertEquals(4, share.filmstrip.size, "presenter's camera stays in the filmstrip")
        assertEquals(5, share.viewports(filmstripTilePx = 160).size)
    }

    @Test
    fun `active speaker needs sustained speech and is held against flapping`() {
        val ranker = SpeakerRanker()
        val quiet = listOf(member("me", 0, local = true), member("a", 1), member("b", 2), member("c", 3))
        assertEquals(listOf("me", "a", "b", "c"), ranker.update(quiet, null, 0))

        fun speaking(vararg ids: String) = quiet.map { if (it.id in ids) it.copy(speaking = true, audioLevel = 0.5f) else it }
        ranker.update(speaking("c"), null, 1_000)
        assertNull(ranker.activeSpeakerId, "a 0 ms blip is not enough")
        assertEquals("c", ranker.update(speaking("c"), null, 1_500).first())
        assertEquals("c", ranker.activeSpeakerId)
        ranker.update(speaking("b"), null, 1_600)
        ranker.update(speaking("b"), null, 2_100)
        assertEquals("c", ranker.activeSpeakerId, "held for 1.5 s")
        ranker.update(speaking("b"), null, 3_100)
        assertEquals("b", ranker.activeSpeakerId)
        assertEquals("a", ranker.update(speaking("b"), "a", 3_200).first(), "pinned member always first")
        ranker.update(speaking("me"), null, 5_000)
        ranker.update(speaking("me"), null, 9_000)
        assertFalse(ranker.activeSpeakerId == "me", "local member is never spotlighted")
    }

    @Test
    fun `glow follows the audio level only while speaking`() {
        assertEquals(0f, GroupLayoutPlanner.glow(0.8f, speaking = false))
        assertEquals(0.25f, GroupLayoutPlanner.glow(0.03f, speaking = true))
        assertEquals(1f, GroupLayoutPlanner.glow(1f, speaking = true))
    }

    @Test
    fun `interaction codec round-trips and rejects garbage`() {
        for (m in listOf(CallInteraction.Reaction("🎉"), CallInteraction.HandRaise(true), CallInteraction.HandRaise(false))) {
            assertEquals(m, CallInteraction.decode(CallInteraction.encode(m)))
        }
        assertNull(CallInteraction.decode(byteArrayOf(1, 1, 99)))
        assertNull(CallInteraction.decode(byteArrayOf(2, 1, 0)))
        assertNull(CallInteraction.decode(byteArrayOf(1, 2, 7)))
    }

    @Test
    fun `reactions float, expire and are throttled per sender`() = runTest {
        val clock = FakeClock(startMillis = 0)
        val incoming = MutableSharedFlow<GroupDataMessage>(extraBufferCapacity = 16)
        val sent = mutableListOf<ByteArray>()
        val hands = mutableListOf<Pair<String, Boolean>>()
        val interactions = GroupCallInteractions(
            scope = backgroundScope,
            clock = clock,
            localParticipantId = "me",
            incoming = incoming,
            publish = { _, payload -> sent += payload },
            onHand = { id, raised -> hands += id to raised },
        )
        runCurrent()
        repeat(7) { interactions.react("👏") }
        assertEquals(5, interactions.reactions.value.size)
        assertEquals(5, sent.size)
        val hand = CallInteraction.encode(CallInteraction.HandRaise(true))
        incoming.emit(GroupDataMessage("bob", CallInteraction.TOPIC, hand))
        incoming.emit(GroupDataMessage("bob", CallInteraction.TOPIC, CallInteraction.encode(CallInteraction.Reaction("🔥"))))
        runCurrent()
        assertEquals(listOf("bob" to true), hands)
        assertEquals(6, interactions.reactions.value.size)
        advanceTimeBy(3_001)
        assertTrue(interactions.reactions.value.isEmpty())
        interactions.setHandRaised(true)
        assertTrue(interactions.handRaised.value)
        assertEquals("me" to true, hands.last())
        val before = sent.size
        advanceTimeBy(GroupCallInteractions.HAND_REPEAT_MS + 1)
        assertEquals(before + 1, sent.size, "whoever joins later learns of the raised hand")
        interactions.setHandRaised(false)
        advanceTimeBy(GroupCallInteractions.HAND_REPEAT_MS * 2)
        assertEquals(before + 2, sent.size)
        assertEquals(CallInteraction.HandRaise(false), CallInteraction.decode(sent.last()))
    }
}
