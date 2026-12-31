package com.aether.core.designsystem.matter

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import java.nio.IntBuffer
import java.util.stream.IntStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Everything that shapes a solid surface apart from its size; the software renderer caches by it. */
internal data class PillowKey(
    val width: Int,
    val height: Int,
    val radii: List<Float>,
    val edge: Float,
    val power: Float,
    val density: Float,
    val lightZ: Float,
    val seed: Float,
    /** Stretchable patches keep the film still so their middle can be repeated without streaks. */
    val still: Boolean,
    val matter: Matter,
)

internal data class BubbleKey(
    val size: Int,
    val thickness: Float,
    val seed: Float,
    val lightZ: Float,
    val filled: Boolean,
    val daylight: Boolean,
)

/**
 * The software twin of [MatterShaders] for phones without programmable shaders (API 26–32), Eco mode and emulators.
 * It runs the same optics per pixel on the CPU, for a light at rest, and its results are cached as bitmaps.
 */
internal object MatterRaster {
    fun pillow(key: PillowKey): Bitmap {
        val pixels = IntArray(key.width * key.height)
        val room = Room(key.lightZ, panes = false)
        val hx = key.width / 2f
        val hy = key.height / 2f
        inBands(key.height) { rows ->
            val ink = Ink()
            var flat = 0
            var flatReady = false
            for (y in rows) {
                for (x in 0 until key.width) {
                    val px = x + 0.5f - hx
                    val py = y + 0.5f - hy
                    val r = cornerRadius(key.radii, px, py)
                    val s = ink.pillowNormal(px, py, hx, hy, r, key.power, key.edge)
                    if (ink.mask <= 0f) continue
                    val inFlat = s >= 1f && ink.mask >= 1f && key.still
                    if (inFlat && flatReady) {
                        pixels[y * key.width + x] = flat
                        continue
                    }
                    val turn = if (key.matter.hollow) -HOLLOW_SLOPE else 1f
                    ink.nx *= turn
                    ink.ny *= turn
                    val flow = if (key.still) {
                        STILL_FLOW
                    } else {
                        Optics.flow(px / key.density / FLOW_SCALE, py / key.density / FLOW_SCALE, 0.3f, key.seed)
                    }
                    val color = ink.shade(key.matter, room, s, if (key.still) 0f else py / hy, flow)
                    pixels[y * key.width + x] = color
                    if (inFlat) {
                        flat = color
                        flatReady = true
                    }
                }
            }
        }
        return bitmap(pixels, key.width, key.height)
    }

    fun relief(map: ReliefMap, matter: Matter, density: Float, lightZ: Float, seed: Float): Bitmap {
        val pixels = IntArray(map.width * map.height)
        val room = Room(lightZ, panes = false)
        inBands(map.height) { rows ->
            val ink = Ink()
            for (y in rows) {
                for (x in 0 until map.width) {
                    val packed = map.pixels[y * map.width + x]
                    val coverage = (packed and BYTE) / FULL
                    if (coverage <= COVERAGE_FLOOR) continue
                    ink.mask = coverage
                    ink.setSlope((packed shr RED and BYTE) / FULL * 2f - 1f, (packed shr GREEN and BYTE) / FULL * 2f - 1f)
                    val slope = sqrt(ink.nx * ink.nx + ink.ny * ink.ny)
                    val py = (y - map.height / 2f)
                    val flow = Optics.flow((x - map.width / 2f) / density / FLOW_SCALE, py / density / FLOW_SCALE, 0.3f, seed)
                    pixels[y * map.width + x] = ink.shade(matter, room, 1f - slope, py / (map.height / 2f), flow)
                }
            }
        }
        return bitmap(pixels, map.width, map.height)
    }

    fun bubble(key: BubbleKey): Bitmap {
        val size = key.size
        val pixels = IntArray(size * size)
        val room = Room(key.lightZ, panes = true)
        val radius = size / 2f
        inBands(size) { rows ->
            val ink = Ink()
            for (y in rows) {
                for (x in 0 until size) {
                    val qx = (x + 0.5f - radius) / radius
                    val qy = (y + 0.5f - radius) / radius
                    val r = sqrt(qx * qx + qy * qy)
                    val mask = 1f - smooth(1f - 1.5f / radius, 1f + 0.5f / radius, r)
                    if (mask > 0f) pixels[y * size + x] = ink.bubble(key, room, qx, qy, r, mask)
                }
            }
        }
        return bitmap(pixels, size, size)
    }

    /** A small [SHEET][MatterShaders.SHEET]; it is smooth enough to be drawn many times larger. */
    fun sheet(width: Int, height: Int, thickness: Float, seed: Float, canvas: Color, strength: Float, daylight: Boolean): Bitmap {
        val pixels = IntArray(width * height)
        val film = FloatArray(3)
        val base = floatArrayOf(canvas.red, canvas.green, canvas.blue)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val px = (x + 0.5f - width / 2f) / height * 2f
                val py = (y + 0.5f - height / 2f) / height * 2f
                val broad = Optics.flow(px * 0.95f, py * 0.95f, 0.2f, seed)
                val fine = Optics.flow(px * 2.2f + 3f, py * 2.2f + 3f, 0.7f, seed * 1.7f)
                val drain = py * 0.5f + 0.5f
                Optics.film(thickness * (0.40f + 0.80f * drain + 0.62f * (broad - 0.5f) + 0.16f * (fine - 0.5f)), 1f, film, 0)
                var color = BYTE shl 24
                for (i in 0..2) {
                    val value = if (daylight) base[i] * (1f - strength * (1f - film[i])) else base[i] + film[i] * strength
                    color = color or ((value * FULL + 0.5f).toInt().coerceIn(0, BYTE) shl (i * GREEN))
                }
                pixels[y * width + x] = color
            }
        }
        return bitmap(pixels, width, height)
    }

    /**
     * Shades bands of rows on every core. These renders run while a frame is being drawn, so the main thread waits for
     * them: on one core the first screen of a phone without shaders stalls. [band] must keep its scratch state local.
     */
    private fun inBands(height: Int, band: (IntRange) -> Unit) {
        val count = (Runtime.getRuntime().availableProcessors() * BANDS_PER_CORE).coerceAtMost(height)
        // Rows differ a lot in cost, so there are more bands than cores for idle ones to take.
        IntStream.range(0, count).parallel().forEach { band(height * it / count until height * (it + 1) / count) }
    }

    private fun bitmap(pixels: IntArray, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            isPremultiplied = true
            copyPixelsFromBuffer(IntBuffer.wrap(pixels))
        }

    private fun cornerRadius(radii: List<Float>, x: Float, y: Float): Float = when {
        x < 0f && y < 0f -> radii[0]
        x >= 0f && y < 0f -> radii[1]
        x >= 0f -> radii[2]
        else -> radii[3]
    }
}

private const val BANDS_PER_CORE = 4
private const val HOLLOW_SLOPE = 0.9f
private const val FLOW_SCALE = 150f
private const val STILL_FLOW = 0.5f
private const val COVERAGE_FLOOR = 0.003f
private const val STEEPEST = 0.995f
private const val BYTE = 0xFF
private const val FULL = 255f
private const val RED = 16
private const val GREEN = 8

internal fun smooth(from: Float, to: Float, value: Float): Float {
    val t = ((value - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/** Table-driven optics; the constants mirror the `OPTICS` block of [MatterShaders]. */
internal object Optics {
    private const val SINE_STEPS = 4096
    private const val SINE_SCALE = (SINE_STEPS / (2 * PI)).toFloat()
    private val sine = FloatArray(SINE_STEPS) { sin(it / SINE_SCALE.toDouble()).toFloat() }
    private const val DECAY_STEPS = 4096
    private const val DECAY_REACH = 10f
    private val decay = FloatArray(DECAY_STEPS) { kotlin.math.exp(-it * DECAY_REACH / DECAY_STEPS) }

    fun sin(x: Float): Float = sine[(x * SINE_SCALE).toInt().let { if (x < 0f) it - 1 else it } and (SINE_STEPS - 1)]

    private fun cos(x: Float): Float = sin(x + (PI / 2).toFloat())

    private fun fade(x: Float): Float = decay[min((x * DECAY_STEPS / DECAY_REACH).toInt(), DECAY_STEPS - 1)]

    fun flow(x: Float, y: Float, z: Float, seed: Float): Float {
        var qx = x * 1.35f + seed
        var qy = y * 1.35f + seed * 1.7f
        var qz = z * 1.35f + seed * 0.6f
        var ax = qx + 0.62f * sin(qy * 1.9f)
        var ay = qy + 0.62f * sin(qz * 1.9f)
        var az = qz + 0.62f * sin(qx * 1.9f)
        qx = ax + 0.34f * sin(az * 3.3f)
        qy = ay + 0.34f * sin(ax * 3.3f)
        qz = az + 0.34f * sin(ay * 3.3f)
        ax = qx + 0.17f * sin(qy * 6.1f)
        ay = qy + 0.17f * sin(qz * 6.1f)
        az = qz + 0.17f * sin(qx * 6.1f)
        return 0.5f + 0.5f * sin(ax * 1.3f + ay * 2.1f + az * 0.9f)
    }

    /** Writes the film colour into [out] at [at]. */
    fun film(thickness: Float, cosine: Float, out: FloatArray, at: Int) {
        val opd = 2.66f * thickness * sqrt(1f - (1f - cosine * cosine) / 1.7689f)
        val square = opd * opd
        val r = 0.5f - 0.5f * cos(opd * 9.8175f) * fade(square * 0.11f)
        val g = 0.5f - 0.5f * cos(opd * 11.7443f) * fade(square * 0.15f)
        val b = 0.5f - 0.5f * cos(opd * 13.9626f) * fade(square * 0.20f)
        out[at] = r * 0.80f + g * 0.16f + b * 0.04f
        out[at + 1] = r * 0.13f + g * 0.76f + b * 0.11f
        out[at + 2] = r * 0.05f + g * 0.13f + b * 0.82f
    }
}

/** The reflected room for a light at rest; mirrors `studio` in [MatterShaders]. */
private class Room(lightZ: Float, private val panes: Boolean) {
    private val key = frame(-0.52f, -0.60f, lightZ)
    private val strip = frame(0.86f, 0.10f, 0.10f)
    val lx get() = key[0]
    val ly get() = key[1]
    val lz get() = key[2]

    fun reflect(dx: Float, dy: Float, dz: Float, out: FloatArray, at: Int) {
        var r = 0.018f
        var g = 0.018f
        var b = 0.018f
        val k = dx * key[0] + dy * key[1] + dz * key[2]
        if (k > 0.02f) {
            val wx = (dx * key[3] + dy * key[4] + dz * key[5]) / k
            val wy = (dx * key[6] + dy * key[7] + dz * key[8]) / k
            val glass = window(wx, wy)
            r += 1.5f * glass
            g += 1.4775f * glass
            b += 1.44f * glass
        }
        val k2 = dx * strip[0] + dy * strip[1] + dz * strip[2]
        if (k2 > 0.02f) {
            val wx = (dx * strip[3] + dy * strip[4] + dz * strip[5]) / k2
            val wy = (dx * strip[6] + dy * strip[7] + dz * strip[8]) / k2
            val glow = pane(wx, wy, 0.10f, 0.85f, 0.08f)
            r += 0.44f * glow
            g += 0.495f * glow
            b += 0.55f * glow
        }
        val floor = smooth(0f, 1f, dy)
        val ceiling = smooth(0.2f, 1f, -dy)
        out[at] = r + 0.1235f * floor + 0.075f * ceiling
        out[at + 1] = g + 0.1209f * floor + 0.082f * ceiling
        out[at + 2] = b + 0.1196f * floor + 0.095f * ceiling
    }

    private fun window(x: Float, y: Float): Float {
        val sky = mix(1.25f, 0.75f, (y * 0.9f + 0.5f).coerceIn(0f, 1f))
        if (!panes) return pane(x, y + 0.08f, 0.22f, 0.46f, 0.20f) * sky
        if (abs(x) > 0.40f || y < -0.70f || y > 0.56f) return 0f
        val ay = y + 0.30f
        val arch = if (ay <= 0.02f) 1f - smooth(0.32f, 0.36f, sqrt(x * x + ay * ay)) else 0f
        val bars = smooth(0.012f, 0.028f, abs(x)) * smooth(0.012f, 0.028f, abs(y + 0.28f)) * smooth(0.012f, 0.028f, abs(y - 0.12f))
        return max(pane(x, y - 0.10f, 0.34f, 0.42f, 0.02f), arch) * bars * sky
    }

    private fun pane(x: Float, y: Float, halfWidth: Float, halfHeight: Float, soft: Float): Float {
        val qx = abs(x) - halfWidth
        val qy = abs(y) - halfHeight
        val outX = max(qx, 0f)
        val outY = max(qy, 0f)
        return 1f - smooth(-soft, soft, sqrt(outX * outX + outY * outY) + min(max(qx, qy), 0f))
    }

    /** A light direction and the two axes of the pane that faces along it. */
    private fun frame(x: Float, y: Float, z: Float): FloatArray {
        val n = sqrt(x * x + y * y + z * z)
        val lx = x / n
        val ly = y / n
        val lz = z / n
        val t = sqrt(lz * lz + lx * lx)
        val tx = lz / t
        val tz = -lx / t
        return floatArrayOf(lx, ly, lz, tx, 0f, tz, ly * tz, lz * tx - lx * tz, -ly * tx)
    }
}

/** Scratch state for one bitmap: the current normal and the colour buffers, reused for every pixel. */
private class Ink {
    var nx = 0f
    var ny = 0f
    var nz = 1f
    var mask = 1f
    private val film = FloatArray(6)
    private val light = FloatArray(6)
    private val out = FloatArray(3)

    fun setSlope(x: Float, y: Float) {
        val length = sqrt(x * x + y * y)
        val fit = if (length > STEEPEST) STEEPEST / length else 1f
        nx = x * fit
        ny = y * fit
    }

    /** Sets the outward slope and the edge [mask]; returns how far inside the rim the pixel is, 0..1. */
    fun pillowNormal(px: Float, py: Float, hx: Float, hy: Float, r: Float, power: Float, edge: Float): Float {
        val sx = if (px < 0f) -1f else 1f
        val sy = if (py < 0f) -1f else 1f
        val qx = abs(px) - hx + r
        val qy = abs(py) - hy + r
        val d: Float
        var gx = 0f
        var gy = 0f
        if (qx > 0f && qy > 0f) {
            val l = (qx.pow(power) + qy.pow(power)).pow(1f / power)
            gx = (qx / l).pow(power - 1f)
            gy = (qy / l).pow(power - 1f)
            val n = sqrt(gx * gx + gy * gy)
            gx = sx * gx / n
            gy = sy * gy / n
            d = l - r
        } else if (qx > qy) {
            gx = sx
            d = qx - r
        } else {
            gy = sy
            d = qy - r
        }
        mask = 1f - smooth(-0.75f, 0.75f, d)
        val s = (-d / edge).coerceIn(0f, 1f)
        val slope = min((1f - s).pow(1.55f), STEEPEST)
        nx = gx * slope
        ny = gy * slope
        return s
    }

    fun shade(matter: Matter, room: Room, s: Float, localY: Float, flow: Float): Int {
        nz = sqrt(max(1f - nx * nx - ny * ny, 0f))
        room.reflect(2f * nz * nx, 2f * nz * ny, 2f * nz * nz - 1f, light, 0)
        val rim = (1f - nz).pow(2.2f)
        val facing = nx * room.lx + ny * room.ly + nz * room.lz
        Optics.film(matter.thickness * (0.62f + 0.5f * flow + 0.25f * localY), nz, film, 0)
        val albedo = matter.albedo
        val lum = (albedo.red + albedo.green + albedo.blue) / 3f
        var r = 0f
        var g = 0f
        var b = 0f
        when {
            matter.hollow -> {
                val lit = 0.38f + 0.80f * smooth(-0.75f, 1f, facing)
                val shine = (0.03f + 0.30f * rim) * (0.35f + lum)
                r = albedo.red * lit
                g = albedo.green * lit
                b = albedo.blue * lit
                val lip = (1f - nz) * smooth(0.1f, 0.9f, facing) * 0.34f * (1f - lum)
                for (i in 0..2) out[i] = light[i] * shine + lip
            }
            matter.gel -> {
                val flat = sqrt(room.lx * room.lx + room.ly * room.ly)
                val back = (0.5f - 0.5f * (nx * room.lx + ny * room.ly) / flat).coerceIn(0f, 1f)
                val glow = (back.pow(1.4f) * 0.95f + 0.12f * localY).coerceIn(0f, 1f)
                val shine = 0.06f + 0.62f * rim
                r = mix(albedo.red * 0.42f, albedo.red * 1.10f + 0.05f, glow)
                g = mix(albedo.green * 0.34f, albedo.green * 1.10f + 0.02f, glow)
                b = mix(albedo.blue * 0.36f, albedo.blue * 1.10f + 0.02f, glow)
                for (i in 0..2) out[i] = light[i] * shine
            }
            else -> {
                val soft = smooth(-0.7f, 1f, facing)
                val lit = mix(0.62f + 0.62f * soft, 0.70f + 0.34f * soft, lum)
                val nacre = matter.nacre * (0.10f + 0.62f * rim)
                val shine = matter.gloss * (1f - 0.55f * lum) * (0.085f + 0.62f * rim)
                val bloom = rim * 0.20f * (1f - lum)
                val seat = mix(1f, mix(0.80f, 1f, smooth(0f, 0.35f, s + 0.25f * facing)), lum)
                r = albedo.red * lit * mix(1f, 0.62f + 0.62f * film[0], nacre) * seat
                g = albedo.green * lit * mix(1f, 0.62f + 0.62f * film[1], nacre) * seat
                b = albedo.blue * lit * mix(1f, 0.62f + 0.62f * film[2], nacre) * seat
                for (i in 0..2) out[i] = (light[i] * shine + film[i] * bloom) * seat
            }
        }
        val a = min(albedo.alpha + (out[0] + out[1] + out[2]) * 0.33f, 1f)
        return pack(
            r = min(min(r, 1f) * albedo.alpha + out[0], a) * mask,
            g = min(min(g, 1f) * albedo.alpha + out[1], a) * mask,
            b = min(min(b, 1f) * albedo.alpha + out[2], a) * mask,
            a = a * mask,
        )
    }

    fun bubble(key: BubbleKey, room: Room, qx: Float, qy: Float, r: Float, mask: Float): Int {
        val z = sqrt(max(1f - r * r, 0f))
        room.reflect(2f * z * qx, 2f * z * qy, 2f * z * z - 1f, light, 0)
        room.reflect(-2f * z * qx, -2f * z * qy, 2f * z * z - 1f, light, 3)
        val rim = (1f - z).pow(2.6f)
        val drain = qy * 0.5f + 0.5f
        Optics.film(key.thickness * (0.34f + 1.05f * drain + 0.50f * (Optics.flow(qx, qy, z, key.seed) - 0.5f)), z, film, 0)
        Optics.film(key.thickness * (0.40f + 0.95f * drain + 0.44f * (Optics.flow(qx, qy, -z, key.seed + 3.1f) - 0.5f)), z, film, 3)
        var alpha: Float
        var sum = 0f
        if (key.filled) {
            val edge = 0.02f + 0.95f * (1f - z).pow(1.7f)
            val shine = mix(0.42f, 1f, rim) * 0.9f
            for (i in 0..2) out[i] = light[i] * shine * mix(1f, film[i] * 1.7f, 0.6f) + film[i] * edge + light[i + 3] * film[i + 3] * 0.10f
            alpha = 1f - mix(1f, 0.22f, smooth(0.74f, 1.02f, r))
        } else {
            val shine = mix(0.55f, 1f, rim)
            val day = (1f - z).pow(1.5f)
            for (i in 0..2) {
                val mirror = light[i] * shine * mix(1f, film[i] * 1.7f, 0.55f) + light[i + 3] * film[i + 3] * 0.67f
                sum += mirror
                out[i] = if (key.daylight) {
                    (film[i] * 0.62f + 0.30f) * (0.10f + 0.62f * day) + mirror * 0.80f
                } else {
                    mirror + film[i] * (0.055f + 0.95f * rim) + film[i + 3] * (0.03f + 0.35f * rim)
                }
            }
            alpha = if (key.daylight) 0.10f + 0.72f * day + sum * 0.30f else 0.10f + 0.5f * rim + sum * 0.33f
            alpha = alpha.coerceIn(0f, 1f)
        }
        return pack(min(out[0], 1f) * mask, min(out[1], 1f) * mask, min(out[2], 1f) * mask, alpha * mask)
    }

    /** Packs premultiplied channels in the byte order of an `ARGB_8888` bitmap buffer. */
    private fun pack(r: Float, g: Float, b: Float, a: Float): Int {
        val alpha = (a * FULL + 0.5f).toInt().coerceIn(0, BYTE)
        return (alpha shl 24) or (channel(b) shl RED) or (channel(g) shl GREEN) or channel(r)
    }

    private fun channel(value: Float): Int = (value * FULL + 0.5f).toInt().coerceIn(0, BYTE)
}
