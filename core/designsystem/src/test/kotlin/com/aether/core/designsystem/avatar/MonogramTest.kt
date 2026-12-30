package com.aether.core.designsystem.avatar

import com.aether.core.designsystem.theme.ContrastMath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.hypot
import java.util.Locale

class MonogramTest {

    @Test
    fun `initials take first and last words`() {
        assertEquals("AL", Monogram.initials("ada lovelace", Locale.ROOT))
        assertEquals("GH", Monogram.initials("  Grace  Brewster   Hopper ", Locale.ROOT))
        assertEquals("L", Monogram.initials("Linus", Locale.ROOT))
    }

    @Test
    fun `punctuation is skipped and empty names fall back`() {
        assertEquals("JD", Monogram.initials("(John) \"Doe\"", Locale.ROOT))
        assertEquals("?", Monogram.initials("   ", Locale.ROOT))
    }

    @Test
    fun `emoji and combining graphemes stay intact`() {
        assertEquals("👩‍💻", Monogram.initials("👩‍💻", Locale.ROOT))
        val combined = Monogram.initials("e\u0301lodie", Locale.ROOT)
        assertEquals(2, combined.length, "base letter plus combining accent")
    }

    @Test
    fun `arabic initials are kept isolated with a zero width non joiner`() {
        assertEquals("م\u200Cع", Monogram.initials("محمد علي", Locale.ROOT))
    }

    @Test
    fun `letter is the first meaningful character of the first name`() {
        assertEquals("س", Monogram.letter("سارا رضایی", Locale.ROOT))
        assertEquals("A", Monogram.letter("  ada lovelace", Locale.ROOT))
        assertEquals("?", Monogram.letter("   ", Locale.ROOT))
    }

    @Test
    fun `pigment is deterministic and varies by seed`() {
        assertEquals(Monogram.pigmentFor("user-1"), Monogram.pigmentFor("user-1"))
        assertTrue((0 until 60).map { Monogram.pigmentFor("user-$it").ground }.toSet().size > 6)
        assertEquals(Monogram.stableHash("aether"), Monogram.stableHash("aether"))
    }

    @Test
    fun `letters meet AA on every pigment`() {
        Monogram.pigments.forEach { pigment ->
            listOf(pigment.ground, pigment.lit).forEach { stop ->
                val ratio = ContrastMath.contrastRatio(Monogram.Ink, stop)
                assertTrue(ratio >= 4.5, "$pigment: ${"%.2f".format(ratio)}")
            }
        }
    }

    @Test
    fun `bubbles of a group touch at most and stay inside the avatar`() {
        (1..6).forEach { n ->
            val bubbles = GroupCluster.bubbles(n)
            assertEquals(minOf(n, GroupCluster.MAX_BUBBLES), bubbles.size)
            bubbles.forEachIndexed { index, a ->
                val radius = a.diameter / 2f
                assertTrue(a.x - radius >= -0.001f && a.x + radius <= 1.001f && a.y - radius >= -0.001f && a.y + radius <= 1.001f)
                bubbles.drop(index + 1).forEach { b ->
                    assertTrue(hypot(a.x - b.x, a.y - b.y) >= (a.diameter + b.diameter) / 2f * 0.96f, "$n: $a $b")
                }
            }
        }
        assertTrue(GroupCluster.bubbles(0).isEmpty())
    }
}
