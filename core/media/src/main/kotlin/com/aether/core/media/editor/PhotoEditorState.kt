package com.aether.core.media.editor

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.hypot
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

enum class EditorTool { CROP, PEN, HIGHLIGHTER, BLUR, PIXELATE, TEXT, STAMP }

/** Compose-side editor state: history of immutable documents plus the in-progress gesture. */
@Stable
class PhotoEditorState(val imageWidth: Int, val imageHeight: Int) {
    var history by mutableStateOf(EditorHistory())
        private set
    var tool by mutableStateOf(EditorTool.PEN)
    var color by mutableLongStateOf(PALETTE.first())
    var widthFraction by mutableFloatStateOf(DEFAULT_WIDTH)
    var liveStroke by mutableStateOf<List<NPoint>>(emptyList())
        private set

    /** Index of the text/stamp layer being dragged, or -1. */
    private var dragging = -1
    private var dragStart: EditorDocument? = null

    val document: EditorDocument get() = history.current

    /** Image size after the document's rotation (crop math works in rotated space). */
    val rotatedSize: Pair<Int, Int>
        get() = if (document.rotationQuarterTurns % 2 == 0) imageWidth to imageHeight else imageHeight to imageWidth

    fun commit(next: EditorDocument) {
        history = history.push(next)
    }

    fun undo() {
        history = history.undo()
    }

    fun redo() {
        history = history.redo()
    }

    fun rotate() = commit(document.rotateClockwise())

    fun setAspect(aspect: AspectPreset) {
        val (w, h) = rotatedSize
        commit(document.copy(aspect = aspect, crop = EditorGeometry.applyAspect(document.crop, aspect, w, h)))
    }

    fun dragCrop(handle: Int, dx: Float, dy: Float) {
        val (w, h) = rotatedSize
        val ratio = when (document.aspect) {
            AspectPreset.FREE -> null
            AspectPreset.ORIGINAL -> w.toFloat() / h
            else -> document.aspect.ratio
        }
        // Crop drags update live without flooding the undo stack; [endGesture] records one step.
        if (dragStart == null) dragStart = document
        history = history.copy(current = document.copy(crop = EditorGeometry.dragCrop(document.crop, handle, dx, dy, ratio, w, h)))
    }

    fun strokeStart(p: NPoint) {
        liveStroke = listOf(p)
    }

    fun strokeMove(p: NPoint) {
        liveStroke = liveStroke + p
    }

    fun strokeEnd() {
        val kind = when (tool) {
            EditorTool.HIGHLIGHTER -> BrushKind.HIGHLIGHTER
            EditorTool.BLUR -> BrushKind.BLUR
            EditorTool.PIXELATE -> BrushKind.PIXELATE
            else -> BrushKind.PEN
        }
        val points = EditorGeometry.decimate(liveStroke, MIN_POINT_DISTANCE)
        liveStroke = emptyList()
        if (points.isEmpty()) return
        val width = if (kind.isPrivacy) widthFraction * PRIVACY_WIDTH_MULTIPLIER else widthFraction
        commit(document.withLayer(EditorLayer.Stroke(kind, points.toImmutableList(), color, width)))
    }

    fun addText(text: String, style: TextStyleKind = TextStyleKind.FILLED_BACKGROUND) {
        if (text.isBlank()) return
        commit(document.withLayer(EditorLayer.Text(text.trim(), centerOfCrop(), color, style)))
    }

    fun addStamp(emoji: String) = commit(document.withLayer(EditorLayer.Stamp(emoji, centerOfCrop())))

    /** Starts dragging the topmost text/stamp under [p]; returns false if none is hit. */
    fun pickLayer(p: NPoint): Boolean {
        dragging = hitTest(document, p)
        if (dragging >= 0) dragStart = document
        return dragging >= 0
    }

    fun moveLayer(dx: Float, dy: Float) {
        val i = dragging.takeIf { it >= 0 } ?: return
        val moved = when (val layer = document.layers[i]) {
            is EditorLayer.Text -> layer.copy(center = layer.center.offset(dx, dy))
            is EditorLayer.Stamp -> layer.copy(center = layer.center.offset(dx, dy))
            is EditorLayer.Stroke -> layer
        }
        history = history.copy(current = document.replaceLayer(i, moved))
    }

    /** Ends a crop/layer drag, recording it as one undo step. */
    fun endGesture() {
        val start = dragStart ?: return
        val end = document
        dragStart = null
        dragging = -1
        history = history.copy(current = start).push(end)
    }

    private fun centerOfCrop(): NPoint {
        val c = document.crop
        return NPoint((c.left + c.right) / 2, (c.top + c.bottom) / 2)
    }

    private fun NPoint.offset(dx: Float, dy: Float) = NPoint((x + dx).coerceIn(0f, 1f), (y + dy).coerceIn(0f, 1f))

    companion object {
        const val DEFAULT_WIDTH = 0.012f
        const val PRIVACY_WIDTH_MULTIPLIER = 5f
        const val MIN_POINT_DISTANCE = 0.002f
        private const val HIT_RADIUS = 0.08f

        val PALETTE: List<Long> = persistentListOf(
            0xFFFFFFFF,
            0xFF000000,
            0xFFFF3B30,
            0xFFFF9500,
            0xFFFFCC00,
            0xFF34C759,
            0xFF0A84FF,
            0xFFAF52DE,
        )

        val STAMPS: List<String> = persistentListOf(
            "😀",
            "😂",
            "😍",
            "😎",
            "🥳",
            "👍",
            "🔥",
            "❤️",
            "✨",
            "🎉",
            "💯",
            "🙈",
        )

        /** Topmost text/stamp layer whose center is within the hit radius of [p], or -1. */
        fun hitTest(document: EditorDocument, p: NPoint): Int {
            for (i in document.layers.indices.reversed()) {
                val c = when (val l = document.layers[i]) {
                    is EditorLayer.Text -> l.center
                    is EditorLayer.Stamp -> l.center
                    is EditorLayer.Stroke -> null
                } ?: continue
                if (hypot(c.x - p.x, c.y - p.y) <= HIT_RADIUS) return i
            }
            return -1
        }
    }
}
