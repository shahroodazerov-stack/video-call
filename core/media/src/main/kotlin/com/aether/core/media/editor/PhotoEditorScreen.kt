package com.aether.core.media.editor

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.delay

/**
 * Photo editor studio: crop with aspect presets and rotation, smooth pen and highlighter, privacy blur / pixelate
 * brushes, text overlays and emoji stamps (drag to move), with undo/redo. The preview is produced by the same
 * [PhotoEditorRenderer] pipeline as the export (WYSIWYG); [onDone] receives the non-destructive document, which the
 * caller flattens with [PhotoEditorRenderer.render].
 */
@Composable
fun PhotoEditorScreen(
    source: Uri,
    renderer: PhotoEditorRenderer,
    onDone: (EditorDocument) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var base by remember(source) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(source) { base = renderer.decodePreview(source) }
    val loaded = base
    if (loaded == null) {
        Box(modifier.fillMaxSize().background(AetherTheme.colors.canvas))
        return
    }
    val state = remember(loaded) { PhotoEditorState(loaded.width, loaded.height) }
    var preview by remember(loaded) { mutableStateOf<ImageBitmap?>(loaded.asImageBitmap()) }
    val document = state.document
    LaunchedEffect(loaded, document.layers, document.rotationQuarterTurns) {
        // Restarting the effect on every change debounces drags; only the settled document is rendered.
        delay(PREVIEW_DEBOUNCE_MS)
        preview = renderer.preview(loaded, document).asImageBitmap()
    }
    var editingText by remember { mutableStateOf<String?>(null) }

    Column(modifier.fillMaxSize().background(AetherTheme.colors.canvas)) {
        EditorTopBar(state, onCancel = onCancel, onDone = { onDone(state.document) })
        Box(Modifier.weight(1f).fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            preview?.let { EditorCanvas(state, it) }
            editingText?.let { text ->
                TextEntry(text, onChange = { editingText = it }, onCommit = {
                    state.addText(text)
                    editingText = null
                })
            }
        }
        ToolOptions(state)
        ToolBar(state, onText = { editingText = "" })
    }
}

@Composable
private fun EditorCanvas(state: PhotoEditorState, image: ImageBitmap) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    val fit = fitRect(image.width, image.height, size)
    val tool = state.tool
    Canvas(
        Modifier
            .fillMaxSize()
            .pointerInput(tool, fit) {
                size = this.size
                detectDragGestures(
                    onDragStart = { o ->
                        val p = fit.normalize(o)
                        when (tool) {
                            EditorTool.CROP -> Unit
                            EditorTool.TEXT, EditorTool.STAMP -> state.pickLayer(p)
                            else -> if (!state.pickLayer(p)) state.strokeStart(p)
                        }
                    },
                    onDrag = { change, delta ->
                        change.consume()
                        val dx = delta.x / fit.width
                        val dy = delta.y / fit.height
                        when {
                            tool == EditorTool.CROP -> state.dragCrop(cropHandle(state.document.crop, fit, change.position), dx, dy)
                            state.liveStroke.isNotEmpty() -> state.strokeMove(fit.normalize(change.position))
                            else -> state.moveLayer(dx, dy)
                        }
                    },
                    onDragEnd = {
                        if (state.liveStroke.isNotEmpty()) state.strokeEnd() else state.endGesture()
                    },
                    onDragCancel = {
                        if (state.liveStroke.isNotEmpty()) state.strokeEnd() else state.endGesture()
                    },
                )
            },
    ) {
        size = IntSize(this.size.width.toInt(), this.size.height.toInt())
        val r = fitRect(image.width, image.height, size)
        drawImage(
            image,
            dstOffset = IntOffset(r.left.toInt(), r.top.toInt()),
            dstSize = IntSize(r.width.toInt(), r.height.toInt()),
        )
        drawLiveStroke(state, r)
        drawCropFrame(state.document.crop, r, highlight = tool == EditorTool.CROP)
    }
}

private fun DrawScope.drawLiveStroke(state: PhotoEditorState, r: Rect) {
    val points = state.liveStroke
    if (points.size < 2) return
    val path = Path().apply {
        moveTo(r.left + points[0].x * r.width, r.top + points[0].y * r.height)
        points.drop(1).forEach { lineTo(r.left + it.x * r.width, r.top + it.y * r.height) }
    }
    val minEdge = min(r.width, r.height)
    val privacy = state.tool == EditorTool.BLUR || state.tool == EditorTool.PIXELATE
    val width = state.widthFraction * minEdge * if (privacy) PhotoEditorState.PRIVACY_WIDTH_MULTIPLIER else 1f
    val color = when (state.tool) {
        EditorTool.HIGHLIGHTER -> Color(state.color).copy(alpha = HIGHLIGHTER_PREVIEW_ALPHA)
        EditorTool.BLUR, EditorTool.PIXELATE -> Color.Gray.copy(alpha = PRIVACY_PREVIEW_ALPHA)
        else -> Color(state.color)
    }
    drawPath(path, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun DrawScope.drawCropFrame(crop: NRect, r: Rect, highlight: Boolean) {
    val c = Rect(r.left + crop.left * r.width, r.top + crop.top * r.height, r.left + crop.right * r.width, r.top + crop.bottom * r.height)
    val scrim = Color.Black.copy(alpha = if (highlight) CROP_SCRIM_ACTIVE else CROP_SCRIM)
    drawRect(scrim, Offset(r.left, r.top), Size(r.width, c.top - r.top))
    drawRect(scrim, Offset(r.left, c.bottom), Size(r.width, r.bottom - c.bottom))
    drawRect(scrim, Offset(r.left, c.top), Size(c.left - r.left, c.height))
    drawRect(scrim, Offset(c.right, c.top), Size(r.right - c.right, c.height))
    if (!highlight) return
    drawRect(Color.White, c.topLeft, c.size, style = Stroke(2.dp.toPx()))
    for (i in 1..2) {
        val x = c.left + c.width * i / THIRDS
        val y = c.top + c.height * i / THIRDS
        drawLine(Color.White.copy(alpha = GRID_ALPHA), Offset(x, c.top), Offset(x, c.bottom))
        drawLine(Color.White.copy(alpha = GRID_ALPHA), Offset(c.left, y), Offset(c.right, y))
    }
}

/** Which crop edges a touch at [pos] grabs: corners/edges within the touch slop, else the whole rect. */
private fun cropHandle(crop: NRect, r: Rect, pos: Offset): Int {
    val slop = HANDLE_SLOP_FRACTION * min(r.width, r.height)
    val left = r.left + crop.left * r.width
    val right = r.left + crop.right * r.width
    val top = r.top + crop.top * r.height
    val bottom = r.top + crop.bottom * r.height
    var h = 0
    if (abs(pos.x - left) < slop) h = h or EditorGeometry.LEFT
    if (abs(pos.x - right) < slop) h = h or EditorGeometry.RIGHT
    if (abs(pos.y - top) < slop) h = h or EditorGeometry.TOP
    if (abs(pos.y - bottom) < slop) h = h or EditorGeometry.BOTTOM
    return if (h == 0) EditorGeometry.ALL else h
}

private fun fitRect(w: Int, h: Int, container: IntSize): Rect {
    if (container.width == 0 || container.height == 0 || w == 0 || h == 0) return Rect(0f, 0f, 1f, 1f)
    val scale = min(container.width.toFloat() / w, container.height.toFloat() / h)
    val dw = w * scale
    val dh = h * scale
    val left = (container.width - dw) / 2
    val top = (container.height - dh) / 2
    return Rect(left, top, left + dw, top + dh)
}

private fun Rect.normalize(o: Offset) = NPoint(((o.x - left) / width).coerceIn(0f, 1f), ((o.y - top) / height).coerceIn(0f, 1f))

@Composable
private fun EditorTopBar(state: PhotoEditorState, onCancel: () -> Unit, onDone: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Chip(stringResource(R.string.media_editor_cancel), selected = false, onClick = onCancel)
        Box(Modifier.weight(1f))
        Chip(stringResource(R.string.media_editor_undo), selected = false, enabled = state.history.canUndo, onClick = state::undo)
        Chip(stringResource(R.string.media_editor_redo), selected = false, enabled = state.history.canRedo, onClick = state::redo)
        Chip(stringResource(R.string.media_editor_done), selected = true, onClick = onDone)
    }
}

@Composable
private fun ToolOptions(state: PhotoEditorState) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state.tool) {
            EditorTool.CROP -> {
                Chip(stringResource(R.string.media_editor_rotate), selected = false, onClick = state::rotate)
                AspectPreset.entries.forEach { preset ->
                    Chip(preset.label(), selected = state.document.aspect == preset, choice = true) { state.setAspect(preset) }
                }
            }
            EditorTool.STAMP -> PhotoEditorState.STAMPS.forEach { emoji ->
                Text(emoji, fontSize = 28.sp, modifier = Modifier.clickable(role = Role.Button) { state.addStamp(emoji) }.padding(4.dp))
            }
            EditorTool.BLUR, EditorTool.PIXELATE -> Unit
            else -> PhotoEditorState.PALETTE.forEachIndexed { index, argb ->
                val name = stringResource(PALETTE_NAMES[index])
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color(argb))
                        .border(if (state.color == argb) 3.dp else 1.dp, AetherTheme.colors.accent, CircleShape)
                        .selectable(selected = state.color == argb, role = Role.RadioButton) { state.color = argb }
                        .semantics { contentDescription = name },
                )
            }
        }
    }
}

@Composable
private fun ToolBar(state: PhotoEditorState, onText: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EditorTool.entries.forEach { tool ->
            Chip(stringResource(tool.label()), selected = state.tool == tool, choice = true) {
                state.tool = tool
                if (tool == EditorTool.TEXT) onText()
            }
        }
    }
}

@Composable
private fun TextEntry(text: String, onChange: (String) -> Unit, onCommit: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = CROP_SCRIM_ACTIVE), RoundedCornerShape(16.dp))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BasicTextField(
            value = text,
            onValueChange = onChange,
            textStyle = TextStyle(color = Color.White, fontSize = 24.sp),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                if (text.isEmpty()) Text(stringResource(R.string.media_editor_text_hint), color = Color.White.copy(alpha = HINT_ALPHA))
                inner()
            },
        )
        Chip(stringResource(R.string.media_editor_done), selected = true, onClick = onCommit)
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, enabled: Boolean = true, choice: Boolean = false, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Text(
        label,
        style = AetherTheme.typography.label,
        color = when {
            !enabled -> colors.inkTertiary
            selected -> colors.onAccent
            else -> colors.ink
        },
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) colors.accent else colors.surfaceGlass)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            // An action such as "Done" is only drawn highlighted; it is not a selected option.
            .semantics { if (choice) this.selected = selected }
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

@Composable
private fun AspectPreset.label(): String = when (this) {
    AspectPreset.FREE -> stringResource(R.string.media_editor_aspect_free)
    AspectPreset.ORIGINAL -> stringResource(R.string.media_editor_aspect_original)
    AspectPreset.SQUARE -> "1:1"
    AspectPreset.FOUR_THREE -> "4:3"
    AspectPreset.THREE_FOUR -> "3:4"
    AspectPreset.SIXTEEN_NINE -> "16:9"
    AspectPreset.NINE_SIXTEEN -> "9:16"
}

/** What a screen reader calls each colour of [PhotoEditorState.PALETTE], in the same order. */
internal val PALETTE_NAMES = listOf(
    R.string.media_color_white,
    R.string.media_color_black,
    R.string.media_color_red,
    R.string.media_color_orange,
    R.string.media_color_yellow,
    R.string.media_color_green,
    R.string.media_color_blue,
    R.string.media_color_purple,
)

private fun EditorTool.label(): Int = when (this) {
    EditorTool.CROP -> R.string.media_editor_crop
    EditorTool.PEN -> R.string.media_editor_pen
    EditorTool.HIGHLIGHTER -> R.string.media_editor_highlighter
    EditorTool.BLUR -> R.string.media_editor_blur
    EditorTool.PIXELATE -> R.string.media_editor_pixelate
    EditorTool.TEXT -> R.string.media_editor_text
    EditorTool.STAMP -> R.string.media_editor_stamp
}

private const val HIGHLIGHTER_PREVIEW_ALPHA = 0.4f
private const val PRIVACY_PREVIEW_ALPHA = 0.6f
private const val CROP_SCRIM = 0.55f
private const val CROP_SCRIM_ACTIVE = 0.65f
private const val GRID_ALPHA = 0.4f
private const val HINT_ALPHA = 0.5f
private const val THIRDS = 3
private const val PREVIEW_DEBOUNCE_MS = 32L
private const val HANDLE_SLOP_FRACTION = 0.08f
