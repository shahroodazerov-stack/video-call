package com.aether.core.webrtc.group

import com.aether.core.webrtc.stats.StatsEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UnheardMicrophoneTest {
    private val microphone = UnheardMicrophone()

    private fun sent(packets: Int, ssrc: Long = 1, kind: String = "audio") =
        StatsEntry("out$ssrc", "outbound-rtp", mapOf("kind" to kind, "ssrc" to ssrc, "packetsSent" to packets))

    private fun report(ssrc: Long = 1) = StatsEntry("in$ssrc", "remote-inbound-rtp", mapOf("kind" to "audio", "ssrc" to ssrc))

    @Test
    fun `a microphone the server never reports on is published again`() {
        val asked = (1..5).map { microphone.check(listOf(sent(it * 50))) }
        assertEquals(listOf(false, false, false, false, true), asked)
    }

    @Test
    fun `one the server reports on is left alone`() {
        assertFalse((1..100).any { microphone.check(listOf(sent(it * 50), report())) })
    }

    @Test
    fun `a report about another track does not count`() {
        assertTrue((1..5).any { microphone.check(listOf(sent(it * 50), report(ssrc = 2))) })
    }

    @Test
    fun `nothing is expected of a silent or missing microphone`() {
        assertFalse((1..100).any { microphone.check(listOf(sent(it * 2))) })
        assertFalse((1..100).any { microphone.check(listOf(sent(it * 50, kind = "video"))) })
        assertFalse((1..100).any { microphone.check(emptyList()) })
    }

    @Test
    fun `where nothing helps it is tried less and less often`() {
        val asked = (1..100).filter { microphone.check(listOf(sent(it * 50, ssrc = it / 50L))) }
        assertTrue(asked.size in 2..4) { "$asked" }
    }

    @Test
    fun `a new connection gets the full time`() {
        repeat(4) { assertFalse(microphone.check(listOf(sent((it + 1) * 50)))) }
        microphone.reset()
        assertFalse(microphone.check(listOf(sent(250))))
    }
}
