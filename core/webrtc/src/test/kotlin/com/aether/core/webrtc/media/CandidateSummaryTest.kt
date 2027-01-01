package com.aether.core.webrtc.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CandidateSummaryTest {
    @Test
    fun `a candidate is described without its address`() {
        val sdp = "candidate:1 1 udp 41885439 203.0.113.7 49170 typ relay raddr 10.0.2.15 rport 40000 generation 0"
        assertEquals("relay/udp", candidateSummary(sdp))
    }

    @Test
    fun `a line that is not a candidate gives nothing of itself away`() {
        assertEquals("?/?", candidateSummary("203.0.113.7"))
        assertEquals("?/?", candidateSummary(""))
    }
}
