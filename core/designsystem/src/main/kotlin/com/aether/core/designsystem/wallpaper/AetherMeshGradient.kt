package com.aether.core.designsystem.wallpaper

import android.graphics.RuntimeShader
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.max
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** How the mesh is produced on this device. */
enum class MeshRenderMode {
    /** AGSL `RuntimeShader` on the GPU (API 33+), animated. */
    Shader,

    /** Radial-gradient Canvas approximation (API 26–32), animated. */
    Canvas,

    /** One cached bitmap frame: low-power devices, battery saver or reduced motion. */
    StaticSnapshot,
}

object MeshRendering {
    /** Target frame interval for the drift (30 fps is visually identical for slow motion and halves GPU work). */
    const val FRAME_INTERVAL_MILLIS = 33L

    /** Snapshots are rendered at reduced resolution; the gradient is smooth so upscaling is lossless to the eye. */
    const val SNAPSHOT_DOWNSCALE = 4

    fun mode(
        sdkInt: Int,
        animate: Boolean,
        lowPower: Boolean,
        reducedMotion: Boolean,
        softwareEmulatedGpu: Boolean = com.aether.core.designsystem.spatial.SpatialLightMath.isSoftwareEmulatedGpu(),
    ): MeshRenderMode = when {
        !animate || lowPower || reducedMotion -> MeshRenderMode.StaticSnapshot
        sdkInt >= Build.VERSION_CODES.TIRAMISU && !softwareEmulatedGpu -> MeshRenderMode.Shader
        else -> MeshRenderMode.Canvas
    }
}

/** Cache key for a rendered static frame. */
@Immutable
data class MeshSnapshotKey(val colors: List<Int>, val width: Int, val height: Int, val timeSeconds: Float)

/** Process-wide LRU of static mesh frames so re-entering a chat never re-renders its wallpaper. */
object MeshSnapshotCache : com.aether.core.common.memory.MemoryTrimmable {
    private const val MAX_ENTRIES = 3
    private val cache = LruCache<MeshSnapshotKey, ImageBitmap>(MAX_ENTRIES)

    init {
        com.aether.core.common.memory.MemoryTrimRegistry.register(this)
    }

    fun get(key: MeshSnapshotKey): ImageBitmap? = cache.get(key)

    fun put(key: MeshSnapshotKey, bitmap: ImageBitmap) {
        cache.put(key, bitmap)
    }

    fun clear() = cache.evictAll()

    override fun onTrimMemory(level: com.aether.core.common.memory.MemoryTrimLevel) {
        clear()
    }

    /** Renders (off the main thread) or returns the cached frame. */
    suspend fun obtain(key: MeshSnapshotKey, colors: List<Color>, dispatcher: CoroutineDispatcher): ImageBitmap =
        get(key) ?: withContext(dispatcher) {
            val bitmap = ImageBitmap(key.width, key.height)
            CanvasDrawScope().draw(
                density = Density(1f),
                layoutDirection = LayoutDirection.Ltr,
                canvas = androidx.compose.ui.graphics.Canvas(bitmap),
                size = Size(key.width.toFloat(), key.height.toFloat()),
            ) { drawMeshFallback(colors, key.timeSeconds) }
            bitmap.prepareToDraw()
            bitmap
        }.also { put(key, it) }
}

/** Canvas approximation: smooth atmospheric base plus silky 4-stop radial blooms per control point. */
fun DrawScope.drawMeshFallback(colors: List<Color>, timeSeconds: Float) {
    require(colors.size == MeshGradientMath.CONTROL_POINTS) { "Mesh needs ${MeshGradientMath.CONTROL_POINTS} colors" }
    drawRect(
        brush = Brush.verticalGradient(
            0.0f to colors[0],
            0.65f to colors[0],
            1.0f to colors[2],
        ),
    )
    val radius = (max(size.width, size.height) * 0.80f).coerceAtLeast(1f)
    MeshGradientMath.controlPoints(timeSeconds).forEachIndexed { index, point ->
        val center = Offset(point.x * size.width, point.y * size.height)
        val tint = colors[index]
        drawCircle(
            brush = Brush.radialGradient(
                0.00f to tint.copy(alpha = tint.alpha * 0.90f),
                0.38f to tint.copy(alpha = tint.alpha * 0.58f),
                0.72f to tint.copy(alpha = tint.alpha * 0.18f),
                1.00f to tint.copy(alpha = 0f),
                center = center,
                radius = radius,
            ),
            radius = radius,
            center = center,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class MeshShader {
    val shader = RuntimeShader(MeshGradientMath.agslSource)
    val brush = ShaderBrush(shader)

    fun update(size: Size, time: Float, colors: List<Color>) {
        shader.setFloatUniform("iResolution", size.width, size.height)
        shader.setFloatUniform("iTime", time)
        colors.forEachIndexed { i, color -> shader.setColorUniform("c$i", color.toArgb()) }
    }
}

/**
 * Procedural animated mesh-gradient wallpaper for chats and call screens. Uses an AGSL shader on API 33+, a Canvas
 * fallback below, a cached static snapshot when [lowPower] is set or the user prefers reduced motion, and a
 * zero-tick / zero-bitmap linear gradient when [AetherTheme.ecoMode] is active.
 */
@Composable
fun AetherMeshGradient(
    modifier: Modifier = Modifier,
    colors: ImmutableList<Color> = AetherTheme.colors.meshColors,
    animate: Boolean = true,
    lowPower: Boolean = false,
    snapshotDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    if (AetherTheme.ecoMode) {
        val brush = remember(colors) {
            val stops = if (colors.size >= 3) {
                listOf(colors.first(), colors[1], colors.last())
            } else {
                listOf(colors.first(), colors.last())
            }
            Brush.linearGradient(stops)
        }
        Canvas(modifier) { drawRect(brush) }
        return
    }
    val mode = MeshRendering.mode(Build.VERSION.SDK_INT, animate, lowPower, AetherTheme.motion.reducedMotion)
    if (mode == MeshRenderMode.StaticSnapshot) {
        StaticMesh(modifier, colors, snapshotDispatcher)
        return
    }
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameMillis { it }
        var last = start
        while (true) {
            withFrameMillis { now ->
                if (now - last >= MeshRendering.FRAME_INTERVAL_MILLIS) {
                    last = now
                    time = (now - start) / MILLIS_PER_SECOND
                }
            }
        }
    }
    if (mode == MeshRenderMode.Shader && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val mesh = remember { MeshShader() }
        Canvas(modifier) {
            mesh.update(size, time, colors)
            drawRect(mesh.brush)
        }
    } else {
        Canvas(modifier) { drawMeshFallback(colors, time) }
    }
}

@Composable
private fun StaticMesh(modifier: Modifier, colors: ImmutableList<Color>, dispatcher: CoroutineDispatcher) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(size, colors) {
        if (size.width <= 0 || size.height <= 0) return@LaunchedEffect
        val key = MeshSnapshotKey(
            colors = colors.map { it.toArgb() },
            width = max(1, size.width / MeshRendering.SNAPSHOT_DOWNSCALE),
            height = max(1, size.height / MeshRendering.SNAPSHOT_DOWNSCALE),
            timeSeconds = MeshGradientMath.STATIC_TIME_SECONDS,
        )
        frame = MeshSnapshotCache.get(key) ?: MeshSnapshotCache.obtain(key, colors, dispatcher)
    }
    Canvas(modifier.onSizeChanged { size = it }) {
        val bitmap = frame
        if (bitmap == null) {
            drawMeshFallback(colors, MeshGradientMath.STATIC_TIME_SECONDS)
        } else {
            drawImage(
                image = bitmap,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(this.size.width.toInt(), this.size.height.toInt()),
                filterQuality = FilterQuality.Low,
            )
        }
    }
}

private const val MILLIS_PER_SECOND = 1000f
