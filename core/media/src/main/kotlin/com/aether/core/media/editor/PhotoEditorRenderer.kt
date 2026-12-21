package com.aether.core.media.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.media.image.BitmapLoader
import com.aether.core.media.storage.MediaWorkspace
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.withContext

/** The flattened edit, written without any metadata (EXIF/GPS never survive an edit). */
class RenderedEdit(val file: File, val width: Int, val height: Int, val mimeType: String)

/**
 * Flattens an [EditorDocument] onto the original photo off the main thread: rotate → privacy brushes (blur /
 * pixelate sampled from the untouched pixels, irreversible at the chosen strengths) → pen/highlighter → text →
 * emoji stamps → crop → downscale to [maxEdge].
 */
@Singleton
class PhotoEditorRenderer internal constructor(
    private val loader: BitmapLoader,
    private val workspace: MediaWorkspace,
    private val dispatchers: AetherDispatchers,
) {
    @Inject
    constructor(@ApplicationContext context: Context, workspace: MediaWorkspace, dispatchers: AetherDispatchers) :
        this(BitmapLoader(context.contentResolver), workspace, dispatchers)

    /**
     * [scratch] writes into the capture scratch area instead of the outgoing area: used when the edit replaces a
     * camera capture that still goes through the send pipeline (which only reads captures from scratch).
     */
    suspend fun render(source: Uri, document: EditorDocument, maxEdge: Int = DEFAULT_MAX_EDGE, scratch: Boolean = false): RenderedEdit =
        withContext(dispatchers.default) {
            val base = loader.decode(source, maxEdge * 2)
            val flattened = flatten(base, document, maxEdge)
            val file = if (scratch) workspace.newScratchFile("jpg") else workspace.newOutgoingFile("jpg")
            try {
                file.outputStream().use { out ->
                    if (!flattened.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) throw IOException("encode failed")
                }
            } catch (e: IOException) {
                file.delete()
                throw e
            }
            RenderedEdit(file, flattened.width, flattened.height, "image/jpeg").also {
                if (flattened !== base) flattened.recycle()
                base.recycle()
            }
        }

    /** Decodes the editing base image (EXIF-oriented) for the live preview. */
    suspend fun decodePreview(source: Uri, maxEdge: Int = PREVIEW_EDGE): Bitmap =
        withContext(dispatchers.io) { loader.decode(source, maxEdge) }

    /** Renders everything but the crop (the editor shows the crop frame over the full image). */
    suspend fun preview(base: Bitmap, document: EditorDocument): Bitmap = withContext(dispatchers.default) {
        flatten(base, document.copy(crop = NRect.FULL), max(base.width, base.height))
    }

    /** Pure bitmap pipeline (unit-tested with Robolectric native graphics). */
    fun flatten(base: Bitmap, document: EditorDocument, maxEdge: Int = DEFAULT_MAX_EDGE): Bitmap {
        val rotated = rotate(base, document.rotationQuarterTurns)
        val canvasBitmap = rotated.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(canvasBitmap)
        val w = canvasBitmap.width
        val h = canvasBitmap.height
        val minEdge = min(w, h).toFloat()
        val effects = PrivacyEffects(rotated)
        for (layer in document.layers) {
            when (layer) {
                is EditorLayer.Stroke -> drawStroke(canvas, layer, w, h, minEdge, effects)
                is EditorLayer.Text -> drawText(canvas, layer, w, h, minEdge)
                is EditorLayer.Stamp -> drawStamp(canvas, layer, w, h, minEdge)
            }
        }
        effects.recycle()
        if (rotated !== base) rotated.recycle()
        val crop = document.crop
        val left = (crop.left * w).roundToInt().coerceIn(0, w - 1)
        val top = (crop.top * h).roundToInt().coerceIn(0, h - 1)
        val cw = (crop.width * w).roundToInt().coerceIn(1, w - left)
        val ch = (crop.height * h).roundToInt().coerceIn(1, h - top)
        val (ow, oh) = EditorGeometry.outputSize(NRect(0f, 0f, cw.toFloat() / w, ch.toFloat() / h), w, h, maxEdge)
        val cropped = Bitmap.createBitmap(canvasBitmap, left, top, cw, ch)
        val out = if (ow == cw && oh == ch) cropped else Bitmap.createScaledBitmap(cropped, ow, oh, true)
        if (cropped !== canvasBitmap && cropped !== out) cropped.recycle()
        if (canvasBitmap !== out && canvasBitmap !== cropped) canvasBitmap.recycle()
        return out
    }

    private fun rotate(bitmap: Bitmap, quarterTurns: Int): Bitmap {
        val turns = ((quarterTurns % EditorDocument.QUARTER_TURNS) + EditorDocument.QUARTER_TURNS) % EditorDocument.QUARTER_TURNS
        if (turns == 0) return bitmap
        val m = Matrix().apply { postRotate(turns * QUARTER_DEGREES) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
    }

    private fun drawStroke(canvas: Canvas, s: EditorLayer.Stroke, w: Int, h: Int, minEdge: Float, effects: PrivacyEffects) {
        if (s.points.isEmpty()) return
        val path = strokePath(s.points, w, h)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = max(1f, s.widthFraction * minEdge)
        }
        when (s.kind) {
            BrushKind.PEN -> paint.color = s.color.toInt()
            BrushKind.HIGHLIGHTER -> {
                paint.color = s.color.toInt()
                paint.alpha = HIGHLIGHTER_ALPHA
                paint.strokeCap = Paint.Cap.SQUARE
            }
            BrushKind.BLUR -> paint.shader = BitmapShader(effects.blurred, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            BrushKind.PIXELATE -> {
                paint.isAntiAlias = false
                paint.shader = BitmapShader(effects.pixelated, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
        }
        if (s.points.size == 1) {
            paint.style = Paint.Style.FILL
            val p = s.points.first()
            canvas.drawCircle(p.x * w, p.y * h, paint.strokeWidth / 2, paint)
        } else {
            canvas.drawPath(path, paint)
        }
    }

    private fun drawText(canvas: Canvas, t: EditorLayer.Text, w: Int, h: Int, minEdge: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = t.sizeFraction * minEdge
            textAlign = Paint.Align.CENTER
            color = t.color.toInt()
        }
        val cx = t.center.x * w
        val cy = t.center.y * h
        val lines = t.text.lines()
        val lineHeight = paint.fontSpacing
        canvas.save()
        canvas.rotate(t.rotationDeg, cx, cy)
        val top = cy - lineHeight * lines.size / 2
        if (t.style == TextStyleKind.FILLED_BACKGROUND) {
            val textWidth = lines.maxOf { paint.measureText(it) }
            val pad = paint.textSize * TEXT_PADDING
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = contrastingBackground(t.color.toInt()) }
            val rect = RectF(cx - textWidth / 2 - pad, top - pad / 2, cx + textWidth / 2 + pad, top + lineHeight * lines.size + pad / 2)
            canvas.drawRoundRect(rect, pad, pad, bg)
        }
        lines.forEachIndexed { i, line ->
            val baseline = top + lineHeight * i - paint.ascent()
            if (t.style == TextStyleKind.OUTLINE) {
                val outline = Paint(paint).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = paint.textSize * OUTLINE_WIDTH
                    color = contrastingBackground(t.color.toInt())
                }
                canvas.drawText(line, cx, baseline, outline)
            }
            canvas.drawText(line, cx, baseline, paint)
        }
        canvas.restore()
    }

    private fun drawStamp(canvas: Canvas, s: EditorLayer.Stamp, w: Int, h: Int, minEdge: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = s.sizeFraction * minEdge
            textAlign = Paint.Align.CENTER
        }
        val cx = s.center.x * w
        val cy = s.center.y * h
        canvas.save()
        canvas.rotate(s.rotationDeg, cx, cy)
        canvas.drawText(s.emoji, cx, cy - (paint.ascent() + paint.descent()) / 2, paint)
        canvas.restore()
    }

    /** Lazily computed whole-image privacy textures sampled by the brush shaders. */
    private class PrivacyEffects(private val source: Bitmap) {
        private var blur: Bitmap? = null
        private var pixel: Bitmap? = null

        val blurred: Bitmap get() = blur ?: heavyBlur(source).also { blur = it }
        val pixelated: Bitmap get() = pixel ?: pixelate(source).also { pixel = it }

        fun recycle() {
            blur?.recycle()
            pixel?.recycle()
        }
    }

    internal companion object {
        const val DEFAULT_MAX_EDGE = 2560
        const val PREVIEW_EDGE = 1440
        private const val JPEG_QUALITY = 90
        private const val HIGHLIGHTER_ALPHA = 0x66
        private const val QUARTER_DEGREES = 90f
        private const val TEXT_PADDING = 0.35f
        private const val OUTLINE_WIDTH = 0.12f

        /** Mosaic cells ≈ 1/32 of the short edge (≥ 8 px): faces/text become unreadable blocks. */
        private const val PIXEL_CELLS = 32
        private const val MIN_CELL = 8

        /** Blur by down-sampling to ~1/24 and back up twice (box-filter cascade ≈ Gaussian, irreversible). */
        private const val BLUR_FACTOR = 24
        private const val BLUR_PASSES = 2
        private const val LUMA_THRESHOLD = 140

        fun pixelate(source: Bitmap): Bitmap {
            val cell = max(MIN_CELL, min(source.width, source.height) / PIXEL_CELLS)
            val small = Bitmap.createScaledBitmap(source, max(1, source.width / cell), max(1, source.height / cell), true)
            return Bitmap.createScaledBitmap(small, source.width, source.height, false).also { if (it !== small) small.recycle() }
        }

        fun heavyBlur(source: Bitmap): Bitmap {
            var current = source
            repeat(BLUR_PASSES) {
                val small = Bitmap.createScaledBitmap(
                    current,
                    max(1, source.width / BLUR_FACTOR),
                    max(1, source.height / BLUR_FACTOR),
                    true,
                )
                val up = Bitmap.createScaledBitmap(small, source.width, source.height, true)
                if (small !== up) small.recycle()
                if (current !== source) current.recycle()
                current = up
            }
            return current
        }

        /** Smoothed path through normalized points using quadratic curves through segment midpoints. */
        fun strokePath(points: List<NPoint>, w: Int, h: Int): Path {
            val path = Path()
            val first = points.first()
            path.moveTo(first.x * w, first.y * h)
            if (points.size == 2) {
                path.lineTo(points[1].x * w, points[1].y * h)
                return path
            }
            for (i in 1 until points.lastIndex) {
                val p = points[i]
                val n = points[i + 1]
                path.quadTo(p.x * w, p.y * h, (p.x + n.x) / 2 * w, (p.y + n.y) / 2 * h)
            }
            val last = points.last()
            path.lineTo(last.x * w, last.y * h)
            return path
        }

        /** Black or white text-chip background, whichever contrasts with [color]. */
        fun contrastingBackground(color: Int): Int {
            val r = color shr 16 and 0xFF
            val g = color shr 8 and 0xFF
            val b = color and 0xFF
            val luma = (r * 299 + g * 587 + b * 114) / 1000
            return if (luma > LUMA_THRESHOLD) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
    }
}
