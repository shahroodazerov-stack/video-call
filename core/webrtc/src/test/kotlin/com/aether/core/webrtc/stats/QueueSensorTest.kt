package com.aether.core.webrtc.stats

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QueueSensorTest {
    @Test
    fun `a round trip longer than the shortest one means a line`() {
        val sensor = QueueSensor()
        assertEquals(0.0, sensor.update(null))
        assertEquals(0.0, sensor.update(200.0))
        assertEquals(0.0, sensor.update(290.0), "it varies")
        assertTrue(sensor.update(1_200.0) > 800)
        assertTrue(sensor.update(null) > 800, "nothing new was measured")
    }

    @Test
    fun `a longer route is no line for ever`() {
        val sensor = QueueSensor()
        sensor.update(50.0)
        assertTrue(sensor.update(400.0) > 300)
        repeat(1_000) { sensor.update(400.0) }
        assertEquals(0.0, sensor.waitMs)
        sensor.reset()
        assertEquals(0.0, sensor.update(900.0))
    }
}
