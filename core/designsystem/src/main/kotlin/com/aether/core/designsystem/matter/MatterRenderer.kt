package com.aether.core.designsystem.matter

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import com.aether.core.common.memory.MemoryTrimLevel
import com.aether.core.common.memory.MemoryTrimRegistry
import com.aether.core.common.memory.MemoryTrimmable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** How a [soapBubble][Modifier.soapBubble] looks and moves this frame. */
internal class BubbleLook {
    var thickness = 0.42f
    var seed = 0f
    var time = 0f
    var lightZ = HERO_LIGHT
    var filled = false
    var daylight = false
    val wobble = FloatArray(4)
    var popX = 0f
    var popY = 0f
    var pop = 0f

    companion object {
        /** The window stands in front of large bubbles and off to the side of small ones that carry a face. */
        const val HERO_LIGHT = 0.62f
        const val FACE_LIGHT = 0.14f
    }
}

/** Draws matter with the GPU programs where they exist and with cached software renders everywhere else. */
internal object MatterRenderer {
    private const val BLEED = 1f
    private const val PATCH_CORE = 6
    private const val LARGEST_RASTER = 300
    private const val SHEET_WIDTH = 96
    private const val PENDING_ALPHA = 0.25f
    private val stretch = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val source = Rect()
    private val target = RectF()

    /** A view that is drawn into a plain bitmap (a drag shadow, a screenshot for sharing) has no GPU to run programs on. */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
    private fun DrawScope.gpu(light: StudioLight): Boolean = light.shaders &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        drawContext.canvas.nativeCanvas.isHardwareAccelerated

    fun DrawScope.pillow(
        matter: Matter,
        outline: MatterShape.Pixels,
        light: StudioLight,
        dent: Dent = Dent.None,
        seed: Float = 0f,
        time: Float = 0f,
        topLeft: Offset = Offset.Zero,
        extent: Size = size,
    ) {
        if (extent.width < 1f || extent.height < 1f) return
        if (gpu(light)) {
            GpuPrograms.pillow(this, matter, outline, light, dent, seed, time, topLeft, extent)
        } else {
            rasterPillow(matter, outline, seed, topLeft, extent)
        }
    }

    private val scratch = MatterShape.Pixels()

    /** [pillow] for callers that hold a [MatterShape]. Drawing happens on one thread, so the outline is shared. */
    fun DrawScope.body(
        matter: Matter,
        shape: MatterShape,
        light: StudioLight,
        topLeft: Offset = Offset.Zero,
        extent: Size = size,
        dent: Dent = Dent.None,
    ) {
        shape.resolve(extent, this, layoutDirection, scratch)
        pillow(matter, scratch, light, dent, topLeft = topLeft, extent = extent)
    }

    fun DrawScope.bubble(look: BubbleLook, light: StudioLight, dent: Dent, topLeft: Offset, extent: Size) {
        if (min(extent.width, extent.height) < 2f) return
        if (gpu(light)) {
            GpuPrograms.bubble(this, look, light, dent, topLeft, extent)
            return
        }
        if (look.pop > 0f) return
        val diameter = min(extent.width, extent.height)
        val key = BubbleKey(
            size = min(diameter.roundToInt(), LARGEST_RASTER),
            thickness = look.thickness,
            seed = look.seed,
            lightZ = look.lightZ,
            filled = look.filled,
            daylight = look.daylight,
        )
        val image = RasterCache.request(key) { MatterRaster.bubble(key) }
        if (image == null) {
            // Until the film is ready: a plain disc, dark enough under a face to keep its letter readable.
            val tone = if (look.filled) Color.DarkGray else Color.Gray.copy(alpha = PENDING_ALPHA)
            drawCircle(tone, diameter / 2f, topLeft + Offset(extent.width / 2f, extent.height / 2f))
            return
        }
        val left = topLeft.x + (extent.width - diameter) / 2f
        val top = topLeft.y + (extent.height - diameter) / 2f
        blit(image, null, left, top, left + diameter, top + diameter)
    }

    fun DrawScope.relief(map: ReliefMap, matter: Matter, light: StudioLight, dent: Dent, seed: Float) {
        if (gpu(light)) {
            GpuPrograms.relief(this, map, matter, light, dent, seed)
            return
        }
        val key = Triple(map, matter, seed)
        val image = RasterCache.obtain(key) { MatterRaster.relief(map, matter, density, BubbleLook.HERO_LIGHT, seed) }
        blit(image, null, 0f, 0f, size.width, size.height)
    }

    /** Fills the canvas with a wide, dim soap film. */
    fun DrawScope.sheet(light: StudioLight, thickness: Float, seed: Float, canvas: Color, strength: Float, daylight: Boolean) {
        if (gpu(light)) {
            GpuPrograms.sheet(this, thickness, seed, canvas, strength, daylight)
            return
        }
        val width = SHEET_WIDTH
        val height = (width * size.height / size.width.coerceAtLeast(1f)).roundToInt().coerceIn(1, SHEET_WIDTH * 4)
        val key = listOf(width, height, thickness, seed, canvas, strength)
        val image = RasterCache.obtain(key) { MatterRaster.sheet(width, height, thickness, seed, canvas, strength, daylight) }
        blit(image, null, 0f, 0f, size.width, size.height)
    }

    /** Large pillows reuse one small render: corners are copied as they are, the plain middle is stretched. */
    private fun DrawScope.rasterPillow(matter: Matter, outline: MatterShape.Pixels, seed: Float, topLeft: Offset, extent: Size) {
        val width = ceil(extent.width).toInt()
        val height = ceil(extent.height).toInt()
        val corner = ceil(max(outline.edge, outline.radii.max())).toInt() + 1
        val patch = corner * 2 + PATCH_CORE
        val patchWidth = min(width, patch)
        val patchHeight = min(height, patch)
        val still = patchWidth < width || patchHeight < height
        val key = PillowKey(
            width = patchWidth,
            height = patchHeight,
            radii = outline.radii.toList(),
            edge = outline.edge,
            power = outline.power,
            density = density,
            lightZ = BubbleLook.HERO_LIGHT,
            seed = if (still) 0f else seed,
            still = still,
            matter = matter,
        )
        val image = RasterCache.request(key) { MatterRaster.pillow(key) }
        if (image == null) {
            // Until the render is ready: the body's own colour, so what is written on it stays readable.
            val round = CornerRadius(outline.radii.max())
            drawRoundRect(matter.albedo, topLeft, extent, round, alpha = if (matter.hollow) PENDING_ALPHA else 1f)
            return
        }
        val x = topLeft.x
        val y = topLeft.y
        val right = x + width
        val bottom = y + height
        if (!still) {
            blit(image, null, x, y, right, bottom)
            return
        }
        val sx = if (patchWidth < width) intArrayOf(0, corner, patchWidth - corner, patchWidth) else intArrayOf(0, patchWidth)
        val sy = if (patchHeight < height) intArrayOf(0, corner, patchHeight - corner, patchHeight) else intArrayOf(0, patchHeight)
        val tx = if (sx.size == 4) floatArrayOf(x, x + corner, right - corner, right) else floatArrayOf(x, right)
        val ty = if (sy.size == 4) floatArrayOf(y, y + corner, bottom - corner, bottom) else floatArrayOf(y, bottom)
        for (row in 0 until sy.size - 1) {
            for (column in 0 until sx.size - 1) {
                source.set(sx[column], sy[row], sx[column + 1], sy[row + 1])
                blit(image, source, tx[column], ty[row], tx[column + 1], ty[row + 1])
            }
        }
    }

    private fun DrawScope.blit(image: Bitmap, from: Rect?, left: Float, top: Float, right: Float, bottom: Float) {
        target.set(left, top, right, bottom)
        drawContext.canvas.nativeCanvas.drawBitmap(image, from, target, stretch)
    }

    /** One compiled program per material family; a draw call snapshots its uniforms, so sharing them is safe. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private object GpuPrograms {
        private val pillow by lazy(LazyThreadSafetyMode.NONE) { RuntimeShader(MatterShaders.PILLOW) }
        private val relief by lazy(LazyThreadSafetyMode.NONE) { RuntimeShader(MatterShaders.RELIEF) }
        private val bubble by lazy(LazyThreadSafetyMode.NONE) { RuntimeShader(MatterShaders.BUBBLE) }
        private val sheet by lazy(LazyThreadSafetyMode.NONE) { RuntimeShader(MatterShaders.SHEET) }
        private val paint = Paint()

        fun sheet(scope: DrawScope, thickness: Float, seed: Float, canvas: Color, strength: Float, daylight: Boolean) = with(sheet) {
            setFloatUniform("uSize", scope.size.width, scope.size.height)
            setFloatUniform("uThickness", thickness)
            setFloatUniform("uSeed", seed)
            setColorUniform("uCanvas", canvas.toArgb())
            setFloatUniform("uStrength", strength)
            setFloatUniform("uDaylight", if (daylight) 1f else 0f)
            fill(scope, this, Offset.Zero, scope.size)
        }

        fun pillow(
            scope: DrawScope,
            matter: Matter,
            outline: MatterShape.Pixels,
            light: StudioLight,
            dent: Dent,
            seed: Float,
            time: Float,
            at: Offset,
            extent: Size,
        ) = with(pillow) {
            optics(extent, light, BubbleLook.HERO_LIGHT, matter.thickness, seed, time)
            body(matter)
            setFloatUniform("uTouch", dent.x - extent.width / 2f, dent.y - extent.height / 2f, dent.depth)
            setFloatUniform("uRadii", outline.radii)
            setFloatUniform("uEdge", outline.edge)
            setFloatUniform("uPower", outline.power)
            setFloatUniform("uDensity", scope.density)
            setFloatUniform("uOrigin", at.x, at.y)
            fill(scope, this, at, extent)
        }

        fun relief(scope: DrawScope, map: ReliefMap, matter: Matter, light: StudioLight, dent: Dent, seed: Float) = with(relief) {
            val extent = scope.size
            optics(extent, light, BubbleLook.HERO_LIGHT, matter.thickness, seed, 0f)
            body(matter)
            setInputBuffer("uRelief", map.shader)
            setFloatUniform("uTouch", dent.x - extent.width / 2f, dent.y - extent.height / 2f, dent.depth)
            setFloatUniform("uDensity", scope.density)
            setFloatUniform("uOrigin", 0f, 0f)
            setFloatUniform("uReliefScale", map.width / extent.width, map.height / extent.height)
            fill(scope, this, Offset.Zero, extent)
        }

        fun bubble(scope: DrawScope, look: BubbleLook, light: StudioLight, dent: Dent, at: Offset, extent: Size) = with(bubble) {
            optics(extent, light, look.lightZ, look.thickness, look.seed, look.time)
            val radius = min(extent.width, extent.height) / 2f
            setFloatUniform("uTouch", (dent.x - extent.width / 2f) / radius, (dent.y - extent.height / 2f) / radius, dent.depth)
            setFloatUniform("uOrigin", at.x, at.y)
            setFloatUniform("uFilled", if (look.filled) 1f else 0f)
            setFloatUniform("uDaylight", if (look.daylight) 1f else 0f)
            setFloatUniform("uWobble", look.wobble)
            setFloatUniform("uPop", look.popX, look.popY, look.pop)
            fill(scope, this, at, extent)
        }

        private fun RuntimeShader.optics(extent: Size, light: StudioLight, lightZ: Float, thickness: Float, seed: Float, time: Float) {
            setFloatUniform("uSize", extent.width, extent.height)
            setFloatUniform("uTilt", light.tiltX, light.tiltY)
            setFloatUniform("uLightZ", lightZ)
            setFloatUniform("uThickness", thickness)
            setFloatUniform("uSeed", seed)
            setFloatUniform("uTime", time)
        }

        private fun RuntimeShader.body(matter: Matter) {
            setColorUniform("uAlbedo", matter.albedo.toArgb())
            setFloatUniform("uNacre", matter.nacre)
            setFloatUniform("uGloss", matter.gloss)
            setFloatUniform("uGel", if (matter.gel) 1f else 0f)
            setFloatUniform("uHollow", if (matter.hollow) 1f else 0f)
        }

        private fun fill(scope: DrawScope, program: RuntimeShader, at: Offset, extent: Size) {
            paint.shader = program
            scope.drawContext.canvas.nativeCanvas.drawRect(
                at.x - BLEED,
                at.y - BLEED,
                at.x + extent.width + BLEED,
                at.y + extent.height + BLEED,
                paint,
            )
        }
    }
}

/** Glyph relief: one packed pixel per texel, normal in red and green, coverage in blue. */
internal class ReliefMap(val width: Int, val height: Int, val pixels: IntArray) {
    /** Raw normals for the GPU program. */
    val shader: BitmapShader by lazy(LazyThreadSafetyMode.NONE) {
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }
}

/**
 * Software renders, bounded by bytes and dropped when the system asks for memory. A shaded pixel costs enough that a
 * screen of them stalls the main thread on a phone without shaders, so the app renders them [off it][drawInBackground].
 */
internal object RasterCache : MemoryTrimmable {
    private const val CAPACITY_BYTES = 10 * 1024 * 1024
    private val images = object : LruCache<Any, Bitmap>(CAPACITY_BYTES) {
        override fun sizeOf(key: Any, value: Bitmap): Int = value.allocationByteCount
    }
    private val pending = ConcurrentHashMap.newKeySet<Any>()
    private val arrived = mutableIntStateOf(0)
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val renderer by lazy { Executors.newSingleThreadExecutor { Thread(it, "matter-raster") } }

    @Volatile
    var drawInBackground = false

    init {
        MemoryTrimRegistry.register(this)
    }

    fun obtain(key: Any, render: () -> Bitmap): Bitmap = images.get(key) ?: render().also { images.put(key, it) }

    /**
     * The render for [key] if there is one. Otherwise, in the background mode, starts it and returns null; the draw
     * that asked has read [arrived], so it runs again when the bitmap is there.
     */
    fun request(key: Any, render: () -> Bitmap): Bitmap? {
        if (!drawInBackground) return obtain(key, render)
        arrived.intValue
        images.get(key)?.let { return it }
        if (pending.add(key)) {
            renderer.execute {
                images.put(key, render())
                pending.remove(key)
                main.post { arrived.intValue++ }
            }
        }
        return null
    }

    override fun onTrimMemory(level: MemoryTrimLevel) =
        if (level == MemoryTrimLevel.CRITICAL) images.evictAll() else images.trimToSize(CAPACITY_BYTES / 2)
}

/** Turns on background rendering of matter. The app does; snapshot tests keep the first frame complete. */
object MatterRendering {
    fun renderInBackground() {
        RasterCache.drawInBackground = true
    }
}
