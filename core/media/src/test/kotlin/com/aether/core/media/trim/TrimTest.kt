package com.aether.core.media.trim

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.aether.core.media.video.AnimatedWebpWriter
import com.aether.core.media.video.GifEncoder
import com.aether.core.media.video.VideoPreset
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrimTest {
    @Test
    fun rangeSnapsToFramesAndKeepsMinimumLength() {
        val r = TrimRange.full(10_000, 25f)
        val s = r.withStart(0.1234f)
        assertEquals(0L, s.startMs % 40)
        assertEquals(1240L, s.startMs)
        val tight = s.withEnd(0.0f)
        assertEquals(s.startMs + TrimRange.MIN_LENGTH_MS, tight.endMs)
        val capped = r.withEnd(1f).withStart(0f, maxLengthMs = 3_000)
        assertEquals(7_000L, capped.startMs)
        assertEquals(10_000L, r.withEnd(2f).endMs)
    }

    @Test
    fun estimatesAndBadges() {
        val r = TrimRange(0, 10_000, 10_000)
        assertEquals((500_000L + 48_000) * 10 / 8, TrimEstimator.estimate(TrimOutput.VIDEO, r, VideoPreset.DATA_SAVER, false, 1920, 1080))
        assertEquals(500_000L * 10 / 8, TrimEstimator.estimate(TrimOutput.VIDEO, r, VideoPreset.DATA_SAVER, true, 1920, 1080))
        assertEquals(120, TrimEstimator.frameCount(r))
        assertEquals(320 to 180, TrimEstimator.animatedSize(1920, 1080, 320))
        assertTrue(
            TrimEstimator.estimate(TrimOutput.WEBP, r, VideoPreset.HD, false, 1920, 1080) <
                TrimEstimator.estimate(TrimOutput.GIF, r, VideoPreset.HD, false, 1920, 1080),
        )
        assertEquals("حدود 42 کیلوبایت", formatApproxBytes(42 * 1024))
        assertEquals("حدود 1.8 مگابایت", formatApproxBytes(1_887_437))
        assertEquals("حدود 900 بایت", formatApproxBytes(900))
    }

    @Test
    fun gifLzwRoundTrips() {
        val random = java.util.Random(7)
        val data = ByteArray(40_000) { (if (it % 97 < 50) it / 300 else random.nextInt(256)).toByte() }
        assertArrayEquals(data, lzwDecode(GifEncoder.lzw(data)))
        val flat = ByteArray(100_000) { 3 }
        assertArrayEquals(flat, lzwDecode(GifEncoder.lzw(flat)))
    }

    @Test
    fun gifIsDecodableAndQuantizesPrimaries() {
        assertEquals(GifEncoder.quantize(Color.RED, 0, 0).let { GifEncoder.PALETTE[it * 3].toInt() and 0xFF }, 255)
        val bmp = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val out = ByteArrayOutputStream()
        GifEncoder(32, 16, out).apply {
            addFrame(bmp, 100)
            addFrame(bmp, 100)
            finish()
        }
        val bytes = out.toByteArray()
        assertEquals("GIF89a", String(bytes, 0, 6))
        assertEquals(0x3B, bytes.last().toInt())
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertNotNull(decoded)
        assertEquals(32, decoded.width)
        assertEquals(Color.GREEN, decoded.getPixel(5, 5))
    }

    @Test
    fun animatedWebpHasAnimationChunks() {
        val w = AnimatedWebpWriter(24, 24)
        listOf(Color.RED, Color.BLUE, Color.WHITE).forEach { c ->
            w.addFrame(Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(c) }, 80)
        }
        val out = ByteArrayOutputStream()
        w.writeTo(out)
        val b = out.toByteArray()
        assertEquals("RIFF", String(b, 0, 4))
        assertEquals(b.size - 8, AnimatedWebpWriter.u32(b, 4))
        assertEquals("WEBP", String(b, 8, 4))
        assertEquals("VP8X", String(b, 12, 4))
        assertTrue(b[20].toInt() and 0x02 != 0)
        val text = String(b, Charsets.ISO_8859_1)
        assertEquals(3, Regex("ANMF").findAll(text).count())
        assertTrue(text.contains("ANIM"))
        assertTrue(text.contains("VP8 ") || text.contains("VP8L"))
    }

    /** Reference GIF LZW decoder (min code size 8). */
    private fun lzwDecode(data: ByteArray): ByteArray {
        val clear = 256
        val eoi = 257
        var width = 9
        var bitPos = 0
        fun read(): Int {
            var v = 0
            for (i in 0 until width) {
                val byte = data[(bitPos + i) / 8].toInt() and 0xFF
                v = v or (((byte shr ((bitPos + i) % 8)) and 1) shl i)
            }
            bitPos += width
            return v
        }
        val out = ByteArrayOutputStream()
        var dict = ArrayList<ByteArray>()
        fun reset() {
            dict = ArrayList((0 until 258).map { byteArrayOf(it.toByte()) })
            width = 9
        }
        reset()
        var prev: ByteArray? = null
        while (true) {
            val code = read()
            if (code == clear) {
                reset()
                prev = null
                continue
            }
            if (code == eoi) break
            val entry = when {
                code < dict.size -> dict[code]
                prev != null -> prev + prev[0]
                else -> error("bad code")
            }
            out.write(entry)
            if (prev != null && dict.size < 4096) dict.add(prev + entry[0])
            if (dict.size == (1 shl width) && width < 12) width++
            prev = entry
        }
        return out.toByteArray()
    }
}
