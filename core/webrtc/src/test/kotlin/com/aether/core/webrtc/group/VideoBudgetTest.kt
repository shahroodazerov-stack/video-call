package com.aether.core.webrtc.group

import com.aether.core.webrtc.group.VideoBudget.Step
import com.aether.core.webrtc.stats.LinkMetrics
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VideoBudgetTest {
    private val budget = VideoBudget()

    private fun metrics(rtt: Double = 100.0, loss: Double = 0.0) = LinkMetrics(
        timestampMs = 0,
        availableOutgoingBps = null,
        uplinkLossFraction = 0.0,
        downlinkLossFraction = loss,
        sendBps = 0,
        receiveBps = 0,
        audioSendBps = 0,
        roundTripTimeMs = rtt,
        jitterMs = null,
    )

    private fun run(seconds: Int, shown: Int = 1, voices: Int = shown, kbps: Long? = null, rtt: Double = 100.0, busy: Boolean = false) =
        (1..seconds).map { budget.onDownlink(metrics(rtt), shown, voices, kbps?.times(1_000), busy) }

    @Test
    fun `no picture until the link is known, then as many as fit`() {
        assertEquals(Step.NONE, run(3).last())
        assertEquals(Step.ONE, run(20, kbps = 50).last(), "one picture and one voice take 46")
        budget.reset()
        assertEquals(Step.NONE, run(500, kbps = 40).last())
        budget.reset()
        assertEquals(Step.ONE, run(500, shown = 3, kbps = 100).last(), "three voices and two pictures take 104")
        budget.reset()
        assertEquals(Step.FOUR, run(20, shown = 3, kbps = 150).last(), "all three")
    }

    @Test
    fun `a fast link shows the large pictures within seconds`() {
        val steps = run(8, kbps = 6_000)
        assertEquals(Step.ONE, steps.first())
        assertTrue(steps.indexOf(Step.HIGH) in 1..5)
        assertTrue(budget.roomy)
    }

    @Test
    fun `when nobody answers it feels its way slowly`() {
        val steps = run(300, shown = 4)
        assertEquals(6, steps.indexOf(Step.ONE) + 1)
        assertTrue(steps.indexOf(Step.TWO) in 8..20)
        assertTrue(steps.indexOf(Step.MEDIUM) > 100)
    }

    @Test
    fun `a line empties before the next picture, which waits for longer each time`() {
        run(10, kbps = 50)
        assertEquals(Step.NONE, run(5, kbps = 50, rtt = 1_500.0).last())
        assertEquals(Step.NONE, run(25, kbps = 50).last())
        assertEquals(Step.ONE, run(15, kbps = 50).last())
        assertEquals(Step.NONE, run(5, kbps = 50, rtt = 1_500.0).last())
        assertEquals(Step.NONE, run(60, kbps = 50).last())
    }

    @Test
    fun `a speed check that read a little too low does not cost the picture`() {
        assertEquals(Step.ONE, run(5, kbps = 45).last())
    }

    @Test
    fun `what went well for a while is not given up after one bad moment`() {
        run(60, kbps = 50)
        assertEquals(Step.NONE, run(5, kbps = 50, rtt = 1_500.0).last())
        assertEquals(Step.ONE, run(5, kbps = 50).last())
    }

    @Test
    fun `a jam that passes by itself costs no picture`() {
        run(10, kbps = 50)
        assertEquals(Step.ONE, run(4, kbps = 50, rtt = 1_500.0).last())
        assertEquals(Step.ONE, run(10, kbps = 50).last())
    }

    @Test
    fun `the line that the speed check makes does not count`() {
        run(10, kbps = 50)
        assertEquals(Step.ONE, run(3, kbps = 50, rtt = 1_500.0, busy = true).last())
    }

    @Test
    fun `heavy loss is trouble too`() {
        run(10, kbps = 50)
        repeat(5) { budget.onDownlink(metrics(loss = 0.3), shown = 1, downBps = 50_000) }
        assertEquals(Step.NONE, budget.step)
    }
}
