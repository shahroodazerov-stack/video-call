package com.aether.feature.settings.storage

import kotlin.math.hypot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubblePackingTest {
    private val shares = listOf(0.34f, 0.22f, 0.16f, 0.12f, 0.08f, 0.05f, 0.03f)

    @Test
    fun `areas are the shares`() {
        val packed = BubblePacking.pack(shares)
        packed.zip(shares).zipWithNext { (a, shareA), (b, shareB) ->
            assertEquals(shareA / shareB, (a.radius * a.radius) / (b.radius * b.radius), 0.01f)
        }
    }

    @Test
    fun `bubbles lie side by side inside the raft`() {
        for (count in 1..shares.size) {
            val packed = BubblePacking.pack(shares.take(count))
            packed.forEachIndexed { i, a ->
                assertTrue(hypot(a.x, a.y) + a.radius <= 1.0001f)
                packed.drop(i + 1).forEach { b -> assertTrue(hypot(a.x - b.x, a.y - b.y) >= a.radius + b.radius) }
            }
        }
    }

    @Test
    fun `nothing to show is an empty raft and a tiny share is still there`() {
        assertEquals(emptyList<PackedBubble>(), BubblePacking.pack(emptyList()))
        assertTrue(BubblePacking.pack(listOf(1f, 0f)).last().radius > 0f)
    }
}
