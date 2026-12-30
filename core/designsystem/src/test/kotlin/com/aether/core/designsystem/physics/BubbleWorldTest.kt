package com.aether.core.designsystem.physics

import kotlin.math.hypot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleWorldTest {
    private val width = 1000f
    private val height = 300f

    private fun pool(vararg radii: Float): BubbleWorld = BubbleWorld(width, height, gap = 4f).apply {
        val homes = PoolLayout.homes(radii.toList(), width, rtl = false)
        radii.forEachIndexed { index, radius -> add(radius, homes[index], height * if (index % 2 == 0) 0.4f else 0.6f) }
    }

    private fun BubbleWorld.assertTidy() {
        all.forEachIndexed { i, a ->
            assertTrue(a.x in a.radius - 1f..width - a.radius + 1f && a.y in a.radius - 1f..height - a.radius + 1f, "inside the pool")
            all.drop(i + 1).forEach { b -> assertTrue(hypot(a.x - b.x, a.y - b.y) > (a.radius + b.radius) * 0.94f, "side by side") }
        }
    }

    @Test
    fun `a settled pool is still and nobody covers anybody`() {
        val world = pool(110f, 90f, 80f, 70f, 60f)
        world.settle()
        assertTrue(world.isStill())
        world.assertTidy()
    }

    @Test
    fun `a gust moves everyone, light bubbles more, and then the pool calms down`() {
        val world = pool(120f, 50f)
        world.settle()
        val (heavy, light) = world.all
        val before = heavy.x to light.x
        world.gust(-300f, 0f)
        world.advance(0.05f, 0f, 0f)
        assertTrue(before.second - light.x > before.first - heavy.x)
        assertFalse(world.isStill())
        repeat(600) { world.advance(1f / 60f, 0f, 0f) }
        assertTrue(world.isStill())
        world.assertTidy()
    }

    @Test
    fun `a thrown bubble bumps its neighbour, which feels it`() {
        val world = pool(90f, 90f)
        world.settle()
        val (thrown, hit) = world.all
        var felt = 0f
        world.onBump = { felt = maxOf(felt, it) }
        val start = hit.x
        world.grab(thrown)
        world.letGo(thrown, 3_000f, 0f)
        repeat(30) { world.advance(1f / 60f, 0f, 0f) }
        assertTrue(felt > 0f)
        assertTrue(hit.x > start)
    }

    @Test
    fun `a held bubble follows the finger but stays in the water`() {
        val world = pool(80f)
        world.settle()
        val body = world.all.single()
        world.grab(body)
        world.pull(body, 5_000f, -5_000f)
        repeat(120) { world.advance(1f / 60f, 0f, 0f) }
        assertEquals(width - 80f, body.x, 6f)
        assertEquals(80f, body.y, 6f)
        assertFalse(world.isStill())
    }

    @Test
    fun `radii fill a fixed share of the pool however many people there are`() {
        assertEquals(emptyList<Float>(), PoolLayout.radii(emptyList(), width, height, 20f))
        val three = PoolLayout.radii(listOf(1f, 0.6f, 0.2f), width, height, 20f)
        val twelve = PoolLayout.radii(List(12) { it / 11f }, width, height, 20f)
        assertTrue(three.zipWithNext().all { (a, b) -> a > b })
        assertTrue(twelve.max() < three.max())
        assertTrue((three + twelve).all { it in 20f..height / 2f })
    }

    @Test
    fun `homes start at the leading edge`() {
        val radii = listOf(100f, 60f, 40f)
        val ltr = PoolLayout.homes(radii, width, rtl = false)
        val rtl = PoolLayout.homes(radii, width, rtl = true)
        assertEquals(ltr.sorted(), ltr)
        ltr.zip(rtl).forEach { (a, b) -> assertEquals(width, a + b, 1e-2f) }
    }
}
