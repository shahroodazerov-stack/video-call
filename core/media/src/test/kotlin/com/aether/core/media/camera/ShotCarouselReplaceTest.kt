package com.aether.core.media.camera

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** An edited photo takes its original's place without moving the selection. */
@RunWith(RobolectricTestRunner::class)
class ShotCarouselReplaceTest {
    private fun shot(n: Int) = CapturedShot(Uri.parse("file:///scratch/$n.jpg"), isVideo = false)

    @Test
    fun replaceKeepsOrderAndSelection() {
        val carousel = ShotCarousel().add(shot(1)).add(shot(2)).add(shot(3)).select(1)
        val edited = carousel.replace(1, shot(9))
        assertEquals(listOf(shot(1), shot(9), shot(3)), edited.shots)
        assertEquals(1, edited.selected)
        assertEquals(edited, edited.replace(7, shot(5)))
    }
}
