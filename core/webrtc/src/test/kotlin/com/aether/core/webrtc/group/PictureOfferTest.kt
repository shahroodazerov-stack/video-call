package com.aether.core.webrtc.group

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PictureOfferTest {
    private val offer = PictureOffer()

    private fun looks(seconds: Int, estimate: Long?, scouted: Long?) = (1..seconds).count {
        offer.onUplink(estimate, scouted)
        offer.look
    }

    @Test
    fun `a slow link stays with the small picture and is never filled to find out`() {
        assertEquals(0, looks(3_000, estimate = 57_000, scouted = 50_000))
        assertEquals(0, looks(3_000, estimate = 57_000, scouted = null))
        assertEquals(0, looks(3_000, estimate = null, scouted = 6_000_000))
        assertTrue(offer.smallOnly)
    }

    @Test
    fun `a fast link gets its large pictures once webrtc agrees`() {
        assertEquals(1, looks(1, estimate = 30_000, scouted = 6_000_000))
        assertTrue(offer.looking)
        looks(3, estimate = 800_000, scouted = 6_000_000)
        assertFalse(offer.looking)
        assertFalse(offer.smallOnly)
    }

    @Test
    fun `it goes back when the link gets slow, and does not try again for minutes`() {
        looks(4, estimate = 800_000, scouted = 6_000_000)
        assertFalse(offer.smallOnly)
        looks(5, estimate = 60_000, scouted = 6_000_000)
        assertTrue(offer.smallOnly)
        assertEquals(0, looks(250, estimate = 60_000, scouted = 6_000_000))
        assertEquals(1, looks(100, estimate = 60_000, scouted = 6_000_000))
        offer.reset()
        assertEquals(1, looks(1, estimate = 60_000, scouted = 6_000_000))
    }
}
