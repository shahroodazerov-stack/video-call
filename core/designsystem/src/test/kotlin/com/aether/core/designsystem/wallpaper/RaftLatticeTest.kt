package com.aether.core.designsystem.wallpaper

import androidx.compose.ui.geometry.Offset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RaftLatticeTest {
    private val pitch = 40f

    @Test
    fun `a touch finds the bubble it is over`() {
        for (row in 0..6) {
            for (column in 0..6) {
                val cell = RaftLattice.Cell(row, column)
                val middle = RaftLattice.center(cell, pitch)
                assertEquals(cell, RaftLattice.cellAt(middle, pitch))
                assertEquals(cell, RaftLattice.cellAt(middle + Offset(pitch * 0.35f, pitch * 0.25f), pitch))
            }
        }
    }

    @Test
    fun `there is nothing between three bubbles`() {
        val a = RaftLattice.center(RaftLattice.Cell(0, 0), pitch)
        val b = RaftLattice.center(RaftLattice.Cell(0, 1), pitch)
        val c = RaftLattice.center(RaftLattice.Cell(1, 0), pitch)
        assertNull(RaftLattice.cellAt((a + b + c) / 3f, pitch))
    }

    @Test
    fun `the raft reaches past the edges of the screen`() {
        val last = RaftLattice.Cell(RaftLattice.rows(800f, pitch) - 1, RaftLattice.columns(400f, pitch) - 1)
        val end = RaftLattice.center(last, pitch)
        assertTrue(end.x >= 400f && end.y >= 800f)
    }
}
