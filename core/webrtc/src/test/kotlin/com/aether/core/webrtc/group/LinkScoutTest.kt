package com.aether.core.webrtc.group

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinkScoutTest {
    private val scout = LinkScout()

    private fun asks(seconds: Int, members: Int = 1) = (1..seconds).count { scout.tick(members) }

    @Test
    fun `a slow link is known after one answer and left alone for a minute`() {
        assertFalse(scout.tick(0), "nobody to ask")
        assertTrue(scout.tick(1))
        assertTrue(scout.busy)
        scout.onAnswer(50_000, 49_000)
        assertEquals(50_000L, scout.upBps)
        assertEquals(49_000L, scout.downBps)
        assertEquals(0, asks(50))
        assertFalse(scout.busy)
        assertTrue(asks(20) > 0, "after a minute it looks again")
    }

    @Test
    fun `a fast answer has to be confirmed`() {
        scout.tick(1)
        scout.onAnswer(6_000_000, 6_000_000)
        assertNull(scout.upBps)
        assertTrue(scout.tick(1), "asked again at once")
        scout.onAnswer(52_000, 5_000_000)
        assertEquals(52_000L, scout.upBps)
        assertEquals(5_000_000L, scout.downBps)
    }

    @Test
    fun `a slow member does not make our link slow`() {
        scout.tick(3)
        scout.onAnswer(40_000, 40_000)
        assertEquals(1, asks(3, members = 3))
        scout.onAnswer(100_000, 90_000)
        assertEquals(100_000L, scout.upBps)
        assertEquals(1, asks(3, members = 3))
        scout.onAnswer(16_000, 16_000)
        assertEquals(100_000L, scout.upBps)
        assertEquals(0, asks(30, members = 3))
    }

    @Test
    fun `without an answer it gives up for a while, and another network starts afresh`() {
        assertEquals(5, asks(60))
        assertNull(scout.upBps)
        scout.reset()
        assertTrue(scout.tick(1))
    }

    @Test
    fun `the time between two packets tells the speed of each direction`() {
        val (anna, ben) = LinkPair() to LinkPair()
        val asked = anna.ask()
        var back = emptyList<ByteArray>()
        assertNull(ben.onPacket("anna", asked[0], atMillis = 0.0) { back = it })
        assertNull(ben.onPacket("anna", asked[1], atMillis = 132.8) { back = it })
        assertNull(anna.onPacket("ben", back[0], atMillis = 200.0) { })
        val answer = anna.onPacket("ben", back[1], atMillis = 266.4) { }
        assertNotNull(answer)
        assertEquals(50_000.0, answer!!.upBps.toDouble(), 1_000.0)
        assertEquals(100_000.0, answer.downBps.toDouble(), 1_000.0)
    }

    @Test
    fun `packets that are lost, late or nonsense say nothing`() {
        val pair = LinkPair()
        val (first, old) = pair.ask()
        val (_, second) = pair.ask()
        val asked = mutableListOf<List<ByteArray>>()
        LinkPair().run {
            assertNull(onPacket("anna", second, 0.0) { asked += it })
            onPacket("anna", first, 1.0) { asked += it }
            onPacket("anna", second, 2.0) { asked += it }
            onPacket("anna", byteArrayOf(1, 2), 3.0) { asked += it }
            onPacket("cleo", old, 4.0) { asked += it }
        }
        assertTrue(asked.isEmpty())
    }
}
