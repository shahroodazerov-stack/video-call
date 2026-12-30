package com.aether.core.designsystem.bubble

import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.bubble.ClusterPosition.Bottom
import com.aether.core.designsystem.bubble.ClusterPosition.Middle
import com.aether.core.designsystem.bubble.ClusterPosition.Single
import com.aether.core.designsystem.bubble.ClusterPosition.Top
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleClustererTest {

    private fun msg(sender: String, seconds: Long, breakBefore: Boolean = false) = ClusterInput(sender, seconds * 1000, breakBefore)

    @Test
    fun `empty and single inputs`() {
        assertEquals(emptyList<ClusterPosition>(), BubbleClusterer.cluster(emptyList()))
        assertEquals(listOf(Single), BubbleClusterer.cluster(listOf(msg("a", 0))))
    }

    @Test
    fun `same sender within 90 seconds forms top middle bottom`() {
        val positions = BubbleClusterer.cluster(listOf(msg("a", 0), msg("a", 30), msg("a", 100), msg("a", 190)))
        assertEquals(listOf(Top, Middle, Middle, Bottom), positions)
    }

    @Test
    fun `gap of exactly 90 seconds joins and 91 seconds splits`() {
        assertEquals(listOf(Top, Bottom), BubbleClusterer.cluster(listOf(msg("a", 0), msg("a", 90))))
        assertEquals(listOf(Single, Single), BubbleClusterer.cluster(listOf(msg("a", 0), msg("a", 91))))
    }

    @Test
    fun `sender change splits clusters`() {
        val positions = BubbleClusterer.cluster(listOf(msg("a", 0), msg("a", 5), msg("b", 6), msg("a", 7), msg("a", 8)))
        assertEquals(listOf(Top, Bottom, Single, Top, Bottom), positions)
    }

    @Test
    fun `explicit break splits even within the window`() {
        val positions = BubbleClusterer.cluster(listOf(msg("a", 0), msg("a", 5, breakBefore = true)))
        assertEquals(listOf(Single, Single), positions)
    }

    @Test
    fun `small clock skew still clusters`() {
        assertEquals(listOf(Top, Bottom), BubbleClusterer.cluster(listOf(msg("a", 10), msg("a", 8))))
    }

    @Test
    fun `tail only on final bubble`() {
        assertTrue(Single.hasTail)
        assertTrue(Bottom.hasTail)
        assertFalse(Top.hasTail)
        assertFalse(Middle.hasTail)
    }

    @Test
    fun `spacing is tight inside clusters and wider between`() {
        val g = BubbleGeometry()
        assertEquals(3.dp, g.spacingAbove(Middle))
        assertEquals(3.dp, g.spacingAbove(Bottom))
        assertEquals(14.dp, g.spacingAbove(Top))
        assertEquals(14.dp, g.spacingAbove(Single))
    }

    @Test
    fun `corners tighten on the sender side where bubbles meet`() {
        val g = BubbleGeometry(outerRadius = 24.dp, innerRadius = 9.dp)
        val outgoing = g.shape(Middle, isOutgoing = true)
        assertEquals(listOf(24.dp, 9.dp, 9.dp, 24.dp), listOf(outgoing.topStart, outgoing.topEnd, outgoing.bottomEnd, outgoing.bottomStart))
        val incoming = g.shape(Top, isOutgoing = false)
        assertEquals(
            listOf(24.dp, 24.dp, 24.dp, 9.dp),
            listOf(incoming.topStart, incoming.topEnd, incoming.bottomEnd, incoming.bottomStart),
        )
        val lone = g.shape(Single, isOutgoing = true)
        assertEquals(listOf(24.dp, 24.dp, 24.dp, 24.dp), listOf(lone.topStart, lone.topEnd, lone.bottomEnd, lone.bottomStart))
    }

    @Test
    fun `inner radius never exceeds the outer one`() {
        assertEquals(4.dp, BubbleGeometry(outerRadius = 4.dp, innerRadius = 9.dp).shape(Middle, isOutgoing = true).topEnd)
    }
}
