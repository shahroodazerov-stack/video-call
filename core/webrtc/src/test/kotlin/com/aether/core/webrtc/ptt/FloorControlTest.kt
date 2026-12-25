package com.aether.core.webrtc.ptt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FloorControlTest {
    /** Delivers [effect]'s message from [from] to every other member. */
    private fun broadcast(from: String, effect: FloorEffect, now: Long, vararg others: FloorControl) {
        val msg = effect.send ?: return
        val wire = FloorMessage.decode(FloorMessage.encode(msg))!!
        others.forEach { it.onMessage(from, wire, now) }
    }

    @Test
    fun `codec round-trips and rejects junk`() {
        listOf(FloorMessage.Take(7, 1234), FloorMessage.Keepalive(7), FloorMessage.Release(9)).forEach {
            assertEquals(it, FloorMessage.decode(FloorMessage.encode(it)))
        }
        assertNull(FloorMessage.decode(ByteArray(3)))
        assertNull(FloorMessage.decode(FloorMessage.encode(FloorMessage.Release(1)).also { it[1] = 9 }))
    }

    @Test
    fun `press talks immediately and others see the talker until release`() {
        val a = FloorControl("a")
        val b = FloorControl("b")
        val take = a.press(1_000)
        assertEquals(true, take.transmit)
        assertTrue(take.send is FloorMessage.Take)
        broadcast("a", take, 1_050, b)
        assertEquals("a", b.state.holder)
        assertTrue(b.press(1_100).denied, "busy channel refuses a second talker")
        broadcast("a", a.release(2_000), 2_050, b)
        assertNull(b.state.holder)
        assertEquals(true, b.press(2_100).transmit)
        assertEquals(2, b.state.term)
    }

    @Test
    fun `simultaneous presses resolve to the same winner everywhere`() {
        val a = FloorControl("a")
        val b = FloorControl("b")
        val c = FloorControl("c")
        val takeB = b.press(1_000)
        val takeA = a.press(1_000)
        // Every member hears both (in different orders).
        broadcast("b", takeB, 1_100, a, c)
        broadcast("a", takeA, 1_100, b, c)
        assertEquals("a", a.state.holder)
        assertEquals("a", b.state.holder)
        assertEquals("a", c.state.holder)

        val d = FloorControl("d")
        val early = FloorControl("z")
        val lateTake = d.press(2_000)
        val earlyTake = early.press(1_990)
        val loserEffect = d.onMessage("z", earlyTake.send!!, 2_010)
        assertEquals(false, loserEffect.transmit, "loser stops transmitting")
        early.onMessage("d", lateTake.send!!, 2_010)
        assertEquals("z", early.state.holder)
    }

    @Test
    fun `whoever joins while someone talks finds the floor taken`() {
        val a = FloorControl("a")
        repeat(2) {
            a.press(0)
            a.release(0)
        }
        a.press(0)
        val eager = FloorControl("eager")
        assertEquals(true, eager.press(900).transmit)
        val late = FloorControl("late")
        val keepalive = checkNotNull(a.tick(1_000).send)
        assertEquals(false, eager.onMessage("a", keepalive, 1_000).transmit, "stops talking over the holder")
        late.onMessage("a", keepalive, 1_000)
        assertEquals("a", late.state.holder)
        assertEquals(true, late.press(1_100).denied)
    }

    @Test
    fun `silent holder times out and long talks are cut`() {
        val a = FloorControl("a")
        val b = FloorControl("b")
        broadcast("a", a.press(0), 0, b)
        assertEquals(FloorMessage.Keepalive(1), a.tick(1_000).send)
        broadcast("a", a.tick(2_000), 2_000, b)
        b.tick(4_500)
        assertEquals("a", b.state.holder, "keepalive at 2 s keeps the floor")
        b.tick(5_100)
        assertNull(b.state.holder, "no keepalive for 3 s frees the floor")

        val talker = FloorControl("t")
        talker.press(0)
        val cut = talker.tick(FloorControl.MAX_TALK_MS)
        assertEquals(false, cut.transmit)
        assertTrue(cut.send is FloorMessage.Release)
        assertFalse(talker.state.heldBy("t"))
    }

    @Test
    fun `a newer term is followed even if a release was lost`() {
        val a = FloorControl("a")
        val c = FloorControl("c")
        broadcast("x", FloorEffect(send = FloorMessage.Take(1, 0)), 0, a, c)
        // x's Release never reached c; y then takes term 2.
        a.onMessage("x", FloorMessage.Release(1), 500)
        broadcast("y", FloorEffect(send = FloorMessage.Take(2, 600)), 600, a, c)
        assertEquals("y", a.state.holder)
        assertEquals("y", c.state.holder)
        assertEquals(FloorEffect(), c.onMessage("y", FloorMessage.Take(1, 0), 700), "stale terms are ignored")
    }
}
