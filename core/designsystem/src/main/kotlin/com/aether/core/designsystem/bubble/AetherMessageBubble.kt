package com.aether.core.designsystem.bubble

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.contrastOutline
import com.aether.core.designsystem.icon.AnimatedMessageTick
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.icon.tickTint
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterRenderer
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.StudioLight
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.max

val LocalAetherBubbleGeometry = staticCompositionLocalOf { BubbleGeometry() }

/** Quoted message shown in the reply header strip. */
@Immutable
data class ReplyQuote(val author: String, val snippet: String)

/** Everything a bubble renders; built by the chat feature from Room rows. */
@Immutable
data class MessageBubbleUiModel(
    val id: String,
    val text: String,
    val isOutgoing: Boolean,
    val timestamp: String,
    val position: ClusterPosition,
    val tickStatus: MessageTickStatus? = null,
    val replyQuote: ReplyQuote? = null,
    val edited: Boolean = false,
    val editedLabel: String? = null,
)

/** Ink colours of the bubble that holds the current content. */
@Immutable
data class BubbleInk(val primary: Color, val secondary: Color)

/** Ink of the enclosing bubble; content placed in a bubble reads it instead of asking who sent the message. */
val LocalBubbleInk = staticCompositionLocalOf<BubbleInk?> { null }

@Composable
fun bubbleInk(isOutgoing: Boolean): BubbleInk {
    val colors = AetherTheme.colors
    return remember(colors, isOutgoing) {
        if (isOutgoing) {
            BubbleInk(colors.onOutgoingBubble, colors.onOutgoingBubbleSecondary)
        } else {
            BubbleInk(colors.onIncomingBubble, colors.onIncomingBubbleSecondary)
        }
    }
}

private const val MAX_WIDTH_FRACTION = 0.8f

/**
 * A message as an inflated pillow. The last one of a cluster sheds two drops towards its sender. The body gives
 * under the finger, and the timestamp tucks in after the last line when it fits.
 *
 * @param words draws the text instead of [MessageBubbleUiModel.text] and reports how wide its last line is, or
 * [InlineMeta.NO_ROOM] when it ends in something the timestamp has to stay clear of
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AetherMessageBubble(
    model: MessageBubbleUiModel,
    modifier: Modifier = Modifier,
    geometry: BubbleGeometry = LocalAetherBubbleGeometry.current,
    onLongPress: (() -> Unit)? = null,
    onReplyQuoteClick: (() -> Unit)? = null,
    press: PressState = rememberPress(),
    media: (@Composable () -> Unit)? = null,
    words: (@Composable (onLastLine: (widthPx: Int) -> Unit) -> Unit)? = null,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = geometry.spacingAbove(model.position)),
        contentAlignment = if (model.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        AetherBubbleSurface(
            position = model.position,
            isOutgoing = model.isOutgoing,
            geometry = geometry,
            press = press,
            modifier = Modifier
                .maxWidthFraction(MAX_WIDTH_FRACTION)
                .then(if (onLongPress != null) Modifier.combinedClickable(onClick = {}, onLongClick = onLongPress) else Modifier),
        ) {
            Column(Modifier.width(IntrinsicSize.Max)) {
                model.replyQuote?.let { ReplyQuoteStrip(it, model.isOutgoing, onReplyQuoteClick) }
                media?.invoke()
                BubbleTextWithMeta(model, words)
            }
        }
    }
}

/** Caps the width at [fraction] of what is available and otherwise wraps the content. */
fun Modifier.maxWidthFraction(fraction: Float): Modifier = layout { measurable, constraints ->
    val max = (constraints.maxWidth * fraction).toInt()
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = max))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** The pillow under a message, with its ink provided to the content. */
@Composable
fun AetherBubbleSurface(
    position: ClusterPosition,
    isOutgoing: Boolean,
    modifier: Modifier = Modifier,
    geometry: BubbleGeometry = LocalAetherBubbleGeometry.current,
    press: PressState = rememberPress(),
    content: @Composable () -> Unit,
) {
    val matter = if (isOutgoing) AetherTheme.matter.mine else AetherTheme.matter.theirs
    val shape = remember(position, isOutgoing, geometry) { geometry.shape(position, isOutgoing) }
    val ink = bubbleInk(isOutgoing)
    val light = rememberStudioLight()
    Box(
        modifier = modifier
            .squish(press, give = Give.Firm, haptic = null, sound = null)
            .then(if (position.hasTail) Modifier.drawBehind { drops(matter, light, atEnd = isOutgoing) } else Modifier)
            .matter(matter, shape, press)
            .contrastOutline(shape)
            .clip(shape),
    ) {
        CompositionLocalProvider(LocalBubbleInk provides ink, LocalContentColor provides ink.primary, content = content)
    }
}

/** Two drops that came off the lower sender-side corner, like the puffs that lead to a thought. */
private fun DrawScope.drops(matter: Matter, light: StudioLight, atEnd: Boolean) {
    val right = atEnd == (layoutDirection == LayoutDirection.Ltr)
    fun drop(diameter: Float, outwards: Float, below: Float) {
        val x = if (right) size.width + outwards - diameter else -outwards
        with(MatterRenderer) { body(matter, MatterShape.Bead, light, Offset(x, size.height + below), Size(diameter, diameter)) }
    }
    drop(diameter = 9.dp.toPx(), outwards = 1.dp.toPx(), below = (-1).dp.toPx())
    drop(diameter = 4.5.dp.toPx(), outwards = 7.dp.toPx(), below = 7.dp.toPx())
}

@Composable
private fun ReplyQuoteStrip(quote: ReplyQuote, isOutgoing: Boolean, onClick: (() -> Unit)?) {
    AetherReplyQuote(
        author = quote.author,
        snippet = quote.snippet,
        ink = bubbleInk(isOutgoing),
        modifier = Modifier.padding(start = 7.dp, end = 7.dp, top = 7.dp).fillMaxWidth(),
        onClick = onClick,
    )
}

/** The quoted message pressed into the pillow that answers it. */
@Composable
fun AetherReplyQuote(
    author: String,
    snippet: String,
    ink: BubbleInk,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier
            .bubbleInset(ink)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 13.dp, vertical = 8.dp),
    ) {
        Text(author, style = AetherTheme.typography.labelSmall, color = ink.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(snippet, style = AetherTheme.typography.bodySmall, color = ink.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun BubbleTextWithMeta(model: MessageBubbleUiModel, words: (@Composable ((Int) -> Unit) -> Unit)?) {
    val ink = bubbleInk(model.isOutgoing)
    val lastLine = remember { intArrayOf(InlineMeta.NO_ROOM) }
    val baseStyle = AetherTheme.typography.body
    val scale = AetherTheme.chatTextScale
    val bodyStyle = remember(baseStyle, scale) {
        if (scale == 1f) baseStyle else baseStyle.copy(fontSize = baseStyle.fontSize * scale, lineHeight = baseStyle.lineHeight * scale)
    }
    InlineMetaLayout(
        lastLine = { lastLine[0] },
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 9.dp),
        text = {
            when {
                words != null -> Box { words { lastLine[0] = it } }
                model.text.isEmpty() -> Spacer(Modifier)
                else -> Text(text = model.text, style = bodyStyle, color = ink.primary, onTextLayout = { lastLine[0] = it.lastLineWidth() })
            }
        },
        meta = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (model.edited && model.editedLabel != null) {
                    Text(model.editedLabel, style = AetherTheme.typography.timestamp, color = ink.secondary)
                }
                Text(model.timestamp, style = AetherTheme.typography.timestamp, color = ink.secondary)
                if (model.isOutgoing && model.tickStatus != null) {
                    AnimatedMessageTick(model.tickStatus, tint = tickTint(model.tickStatus))
                }
            }
        },
    )
}

/** Pure placement rule for the timestamp overlay, unit-tested. */
object InlineMeta {
    /** The text ends in a block of its own; the timestamp goes below it. */
    const val NO_ROOM = Int.MAX_VALUE

    /** Returns true when [metaWidth] fits after a last line of [lastLineWidth] within [maxWidth]. */
    fun fitsInline(lastLineWidth: Int, metaWidth: Int, gap: Int, maxWidth: Int): Boolean = lastLineWidth + gap + metaWidth <= maxWidth
}

/** How much of the bubble the closing line of a text takes. */
fun TextLayoutResult.lastLineWidth(): Int = (lineCount - 1).let { (getLineRight(it) - getLineLeft(it)).toInt() }

@Composable
private fun InlineMetaLayout(
    lastLine: () -> Int,
    modifier: Modifier,
    text: @Composable () -> Unit,
    meta: @Composable () -> Unit,
) {
    Layout(contents = listOf(text, meta), modifier = modifier) { (textMeasurables, metaMeasurables), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val textPlaceable = textMeasurables.first().measure(loose)
        val metaPlaceable = metaMeasurables.first().measure(loose)
        val gap = META_GAP.roundToPx()
        val lastLineWidth = if (textPlaceable.height == 0) 0 else lastLine().coerceAtMost(constraints.maxWidth)
        val inline = InlineMeta.fitsInline(lastLineWidth, metaPlaceable.width, gap, constraints.maxWidth)
        val width = if (inline) {
            max(textPlaceable.width, lastLineWidth + gap + metaPlaceable.width)
        } else {
            max(textPlaceable.width, metaPlaceable.width)
        }.coerceIn(constraints.minWidth, constraints.maxWidth)
        val height = if (inline) {
            max(textPlaceable.height, metaPlaceable.height)
        } else {
            textPlaceable.height + metaPlaceable.height
        }
        layout(width, height) {
            textPlaceable.placeRelative(0, 0)
            metaPlaceable.placeRelative(width - metaPlaceable.width, height - metaPlaceable.height)
        }
    }
}

private val META_GAP = 8.dp
