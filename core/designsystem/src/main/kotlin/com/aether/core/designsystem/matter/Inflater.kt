package com.aether.core.designsystem.matter

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Blows a flat silhouette up like a balloon.
 *
 * The height field solves the membrane equation inside the silhouette with its rim held down, so thick strokes rise
 * more than thin ones and joints swell into each other, which is what separates an inflated letter from a bevelled
 * one. The solve runs at half resolution (heights are smooth); coverage keeps the full one, so outlines stay crisp.
 */
internal object Inflater {
    private const val RELAXATION = 1.9f
    private const val PRESSURE = 4f
    private const val SWEEPS = 64
    private const val INSIDE = 0.5f
    private const val FULL = 255f
    private const val OPAQUE = 0xFF shl 24

    /** [coverage] holds the silhouette's alpha, 0..255, row by row. */
    fun inflate(coverage: IntArray, width: Int, height: Int): ReliefMap {
        val halfWidth = (width + 1) / 2 + 2
        val halfHeight = (height + 1) / 2 + 2
        val heights = membrane(shrink(coverage, width, height, halfWidth, halfHeight), halfWidth, halfHeight)
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cover = coverage[y * width + x]
                if (cover == 0) {
                    pixels[y * width + x] = OPAQUE
                    continue
                }
                val hx = (x + 0.5f) / 2f + 0.5f
                val hy = (y + 0.5f) / 2f + 0.5f
                val slopeX = (sample(heights, halfWidth, halfHeight, hx + 1f, hy) - sample(heights, halfWidth, halfHeight, hx - 1f, hy)) / 2f
                val slopeY = (sample(heights, halfWidth, halfHeight, hx, hy + 1f) - sample(heights, halfWidth, halfHeight, hx, hy - 1f)) / 2f
                val length = sqrt(slopeX * slopeX + slopeY * slopeY + 1f)
                pixels[y * width + x] = OPAQUE or (pack(-slopeX / length) shl 16) or (pack(-slopeY / length) shl 8) or cover
            }
        }
        return ReliefMap(width, height, pixels)
    }

    private fun pack(component: Float): Int = ((component * 0.5f + 0.5f) * FULL + 0.5f).toInt().coerceIn(0, 255)

    /** Averages 2×2 blocks into a grid with a one-cell empty border. */
    private fun shrink(coverage: IntArray, width: Int, height: Int, halfWidth: Int, halfHeight: Int): FloatArray {
        val small = FloatArray(halfWidth * halfHeight)
        for (y in 0 until height) {
            for (x in 0 until width) {
                small[(y / 2 + 1) * halfWidth + x / 2 + 1] += coverage[y * width + x] / (FULL * 4f)
            }
        }
        return small
    }

    private fun membrane(mask: FloatArray, width: Int, height: Int): FloatArray {
        val u = FloatArray(width * height)
        repeat(SWEEPS) {
            for (y in 1 until height - 1) {
                for (x in 1 until width - 1) {
                    val i = y * width + x
                    if (mask[i] < INSIDE) continue
                    val settled = (u[i - 1] + u[i + 1] + u[i - width] + u[i + width] + PRESSURE) / 4f
                    u[i] = max(u[i] + RELAXATION * (settled - u[i]), 0f)
                }
            }
        }
        for (i in u.indices) u[i] = sqrt(u[i])
        return soften(u, width, height)
    }

    /** A small binomial blur removes the grid from the normals. */
    private fun soften(h: FloatArray, width: Int, height: Int): FloatArray {
        val out = FloatArray(h.size)
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val i = y * width + x
                val cross = h[i - 1] + h[i + 1] + h[i - width] + h[i + width]
                val corners = h[i - width - 1] + h[i - width + 1] + h[i + width - 1] + h[i + width + 1]
                out[i] = (h[i] * 4f + cross * 2f + corners) / 16f
            }
        }
        return out
    }

    private fun sample(h: FloatArray, width: Int, height: Int, x: Float, y: Float): Float {
        val fx = (x - 0.5f).coerceIn(0f, width - 1f)
        val fy = (y - 0.5f).coerceIn(0f, height - 1f)
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val tx = fx - x0
        val ty = fy - y0
        val top = h[y0 * width + x0] * (1f - tx) + h[y0 * width + x1] * tx
        val bottom = h[y1 * width + x0] * (1f - tx) + h[y1 * width + x1] * tx
        return top * (1f - ty) + bottom * ty
    }
}
