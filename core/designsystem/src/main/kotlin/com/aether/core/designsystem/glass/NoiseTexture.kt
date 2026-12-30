package com.aether.core.designsystem.glass

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap

/**
 * Deterministic monochrome grain tile used by frosted surfaces. The tile is tiny (64×64) and generated once per
 * process, then drawn with a single shared repeating `ImageShader`, so frames allocate nothing.
 */
object NoiseTexture {
    const val TILE_SIZE = 64
    private const val DEFAULT_SEED = 0x2545F491L
    private const val MAX_ALPHA = 255

    /** ARGB pixels of white/black grain with pseudo-random alpha (xorshift64*). */
    fun generatePixels(size: Int = TILE_SIZE, seed: Long = DEFAULT_SEED): IntArray {
        require(size > 0) { "size must be positive" }
        var state = if (seed == 0L) DEFAULT_SEED else seed
        return IntArray(size * size) {
            state = state xor (state ushr 12)
            state = state xor (state shl 25)
            state = state xor (state ushr 27)
            val random = (state * 0x2545F4914F6CDD1DL ushr 32).toInt()
            val alpha = (random and 0xFF) % (MAX_ALPHA + 1)
            val white = (random ushr 8) and 1 == 1
            val channel = if (white) 0xFF else 0x00
            (alpha shl 24) or (channel shl 16) or (channel shl 8) or channel
        }
    }

    val tile: ImageBitmap by lazy {
        Bitmap.createBitmap(generatePixels(), TILE_SIZE, TILE_SIZE, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    val brush: ShaderBrush by lazy {
        ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
    }
}
