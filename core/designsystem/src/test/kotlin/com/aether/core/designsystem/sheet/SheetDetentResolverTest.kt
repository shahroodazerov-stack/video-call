package com.aether.core.designsystem.sheet

import com.aether.core.designsystem.sheet.SheetDetent.Expanded
import com.aether.core.designsystem.sheet.SheetDetent.Half
import com.aether.core.designsystem.sheet.SheetDetent.Hidden
import com.aether.core.designsystem.sheet.SheetDetent.Peek
import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SheetDetentResolverTest {
    private val all = listOf(Hidden, Peek, Half, Expanded)

    @Test
    fun `slow release snaps to nearest`() {
        assertEquals(Half, SheetDetentResolver.settle(0.5f, 0f, all))
        assertEquals(Peek, SheetDetentResolver.settle(0.36f, 0.5f, all))
        assertEquals(Hidden, SheetDetentResolver.settle(0.1f, -0.5f, all))
    }

    @Test
    fun `fast fling advances one detent in its direction`() {
        assertEquals(Expanded, SheetDetentResolver.settle(0.6f, 3f, all))
        assertEquals(Half, SheetDetentResolver.settle(0.4f, 3f, all))
        assertEquals(Peek, SheetDetentResolver.settle(0.5f, -3f, all))
    }

    @Test
    fun `flings saturate at the ends`() {
        assertEquals(Expanded, SheetDetentResolver.settle(0.92f, 5f, all))
        assertEquals(Hidden, SheetDetentResolver.settle(0f, -5f, all))
    }

    @Test
    fun `state requires a hidden detent and cycles visible detents`() {
        assertThrows<IllegalArgumentException> { AetherSheetState(Half, persistentListOf(Half, Expanded)) }
        val state = AetherSheetState(Half, persistentListOf(Hidden, Peek, Half, Expanded))
        assertEquals(Expanded, state.nextDetent())
        assertEquals(0.92f, state.maxFraction)
        assertEquals(Peek, state.minVisibleDetent)
    }

    @Test
    fun `raw deltas clamp to the sheet range`() {
        val state = AetherSheetState(Half, persistentListOf(Hidden, Half, Expanded))
        assertEquals(0.36f, state.dispatchRawDelta(1f), 1e-5f)
        assertEquals(0.92f, state.currentFraction, 1e-5f)
        state.dispatchRawDelta(-2f)
        assertEquals(0f, state.currentFraction)
    }

    @Test
    fun `a sheet opens no further than its content and moves with the finger from there`() {
        val state = AetherSheetState(Expanded, persistentListOf(Hidden, Half, Expanded))
        state.contentFraction = 0.4f
        assertEquals(0.4f, state.shownFraction)
        assertEquals(0f, state.dispatchRawDelta(0.2f), 1e-5f)
        assertEquals(-0.1f, state.dispatchRawDelta(-0.1f), 1e-5f)
        assertEquals(0.3f, state.shownFraction, 1e-5f)
    }
}
