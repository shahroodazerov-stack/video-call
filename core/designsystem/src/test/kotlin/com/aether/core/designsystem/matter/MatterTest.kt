package com.aether.core.designsystem.matter

import android.os.Build
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MatterTest {
    private val density = Density(2f)

    private fun pixels(shape: MatterShape, size: Size, direction: LayoutDirection = LayoutDirection.Ltr) =
        MatterShape.Pixels().also { shape.resolve(size, density, direction, it) }

    @Test
    fun `corners change sides in persian`() {
        val shape = MatterShape(topStart = 10.dp, topEnd = 20.dp, bottomEnd = 5.dp, bottomStart = 8.dp, edge = 6.dp)
        val size = Size(400f, 400f)
        assertArrayEquals(floatArrayOf(20f, 40f, 10f, 16f), pixels(shape, size).radii)
        assertArrayEquals(floatArrayOf(40f, 20f, 16f, 10f), pixels(shape, size, LayoutDirection.Rtl).radii)
        assertEquals(12f, pixels(shape, size).edge)
    }

    @Test
    fun `a shape never outgrows a small surface`() {
        val small = pixels(MatterShape.Capsule, Size(120f, 40f))
        assertTrue(small.radii.all { it == 20f })
        assertEquals(20f, small.edge)
        assertEquals(1f, pixels(MatterShape.Capsule, Size(1f, 1f)).edge)
    }

    @Test
    fun `an inflated bar is steep at its rim and level along its middle`() {
        val width = 40
        val height = 20
        val coverage = IntArray(width * height) { i -> if (i / width in 4..15 && i % width in 4..35) 255 else 0 }
        val map = Inflater.inflate(coverage, width, height)
        fun slope(x: Int, y: Int): Pair<Float, Float> {
            val pixel = map.pixels[y * width + x]
            fun unpack(shift: Int) = ((pixel shr shift) and 0xFF) / 255f * 2f - 1f
            return unpack(16) to unpack(8)
        }
        assertTrue(slope(20, 5).second < -0.2f, "the upper rim looks up")
        assertTrue(slope(20, 14).second > 0.2f, "the lower rim looks down")
        assertTrue(abs(slope(20, 10).first) < 0.05f, "the middle runs level")
        assertEquals(0, map.pixels[0] and 0xFF, "outside there is nothing")
    }

    @Test
    fun `big letters use persian digits and leave everything else alone`() {
        assertEquals("۴:۱۲", PersianDigits.of("4:12"))
        assertEquals("داستان‌ها", PersianDigits.of("داستان‌ها"))
        assertEquals("۱۲۳", PersianDigits.of("۱۲۳"))
    }

    @Test
    fun `emulators and eco mode never run gpu programs`() {
        assertTrue(MatterCapabilities.isEmulatedGpu(hardware = "ranchu", fingerprint = null, product = null))
        assertTrue(MatterCapabilities.isEmulatedGpu(hardware = "", fingerprint = "google/sdk_gphone64_x86_64", product = ""))
        assertFalse(MatterCapabilities.isEmulatedGpu(hardware = "qcom", fingerprint = "samsung/dm3q", product = "dm3qxxx"))
        assertTrue(MatterCapabilities.shadersAllowed(eco = false, sdk = Build.VERSION_CODES.TIRAMISU, emulated = false))
        assertFalse(MatterCapabilities.shadersAllowed(eco = true, sdk = Build.VERSION_CODES.TIRAMISU, emulated = false))
        assertFalse(MatterCapabilities.shadersAllowed(eco = false, sdk = Build.VERSION_CODES.S, emulated = false))
        assertTrue(MatterCapabilities.blurAllowed(eco = false, sdk = Build.VERSION_CODES.S, emulated = false))
        assertFalse(MatterCapabilities.blurAllowed(eco = true, sdk = Build.VERSION_CODES.S, emulated = false))
        assertFalse(MatterCapabilities.blurAllowed(eco = false, sdk = Build.VERSION_CODES.TIRAMISU, emulated = true))
    }

    @Test
    fun `the light answers a movement and then comes to rest wherever the phone is held`() {
        val tracker = TiltTracker()
        var x = 0f
        fun hold(gravityX: Float, samples: Int) = repeat(samples) { tracker.sample(gravityX, 6f) { nextX, _ -> x = nextX } }
        hold(0f, 50)
        assertEquals(0f, x, 1e-4f)
        hold(4f, 10)
        assertTrue(abs(x) > 0.15f)
        hold(4f, 1_500)
        assertEquals(0f, x, 0.01f)
        tracker.sample(Float.NaN, 0f) { _, _ -> error("a broken sample must be ignored") }
    }
}
