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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AnimatedMessageTick
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.icon.tickTint
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherPalette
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

private const val MAX_WIDTH_FRACTION = 0.8f
private const val BUBBLE_CAUSTIC_ALPHA = 0.24f

private val BubbleTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 3.2f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/**
 * Chat bubble: adaptive crystal-chamfered to pillow-rounded radii with an organic tail on the final bubble only,
 * 3D optical-crystal outgoing and carved-ceramic incoming surfaces, subtle tactile tilt on interactive bubbles,
 * reply-quote strip and a timestamp/tick overlay that tucks inline after the last text line when it fits.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AetherMessageBubble(
    model: MessageBubbleUiModel,
    modifier: Modifier = Modifier,
    geometry: BubbleGeometry = LocalAetherBubbleGeometry.current,
    onLongPress: (() -> Unit)? = null,
    onReplyQuoteClick: (() -> Unit)? = null,
    media: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = geometry.spacingAbove(model.position)),
        contentAlignment = if (model.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        val interaction = if (onLongPress != null) {
            Modifier
                .aetherTactilePress(
                    enabled = true,
                    spec = BubbleTactileSpec,
                    causticColor = if (model.isOutgoing) colors.causticGlow else colors.specularHighlight,
                )
                .combinedClickable(onClick = {}, onLongClick = onLongPress)
        } else {
            Modifier
        }
        AetherBubbleSurface(
            position = model.position,
            isOutgoing = model.isOutgoing,
            geometry = geometry,
            modifier = Modifier
                .layout { measurable, constraints ->
                    val max = (constraints.maxWidth * MAX_WIDTH_FRACTION).toInt()
                    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = max))
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                }
                .then(interaction),
        ) {
            Column(Modifier.width(IntrinsicSize.Max)) {
                model.replyQuote?.let { ReplyQuoteStrip(it, model.isOutgoing, onReplyQuoteClick) }
                media?.invoke()
                BubbleTextWithMeta(model)
            }
        }
    }
}

/** 3D bubble surface: optical crystal for outgoing messages, carved basalt/porcelain ceramic for incoming ones. */
@Composable
fun AetherBubbleSurface(
    position: ClusterPosition,
    isOutgoing: Boolean,
    modifier: Modifier = Modifier,
    geometry: BubbleGeometry = LocalAetherBubbleGeometry.current,
    content: @Composable () -> Unit,
) {
    val colors = AetherTheme.colors
    val light = LocalSpatialLight.current
    val eco = AetherTheme.ecoMode
    val highContrast = LocalAetherHighContrast.current
    val shape = remember(position, isOutgoing, geometry) { BubbleShape(position, isOutgoing, geometry) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val tailOnRight = isOutgoing != rtl
    val gutter = geometry.tailWidth
    val highContrastBorder = when {
        highContrast -> colors.ink
        colors.palette == AetherPalette.AmoledPitch -> colors.hairline
        !colors.isDark && !isOutgoing -> colors.hairline
        else -> null
    }
    val surfaceModifier = if (isOutgoing) {
        Modifier.opticalCrystalSurface(
            shape = shape,
            startColor = colors.outgoingBubbleStart,
            endColor = colors.outgoingBubbleEnd,
            specularColor = colors.specularHighlight,
            causticColor = colors.causticGlow,
            light = light,
            eco = eco,
            highContrastBorder = highContrastBorder,
            elevationGlowAlpha = BUBBLE_CAUSTIC_ALPHA,
        )
    } else {
        Modifier.carvedCeramicSurface(
            shape = shape,
            surfaceColor = colors.incomingBubble,
            elevatedTint = colors.surfaceElevated,
            bevelLightColor = colors.ceramicBevelLight,
            bevelShadowColor = colors.ceramicBevelShadow,
            light = light,
            eco = eco,
            highContrastBorder = highContrastBorder,
        )
    }
    Box(
        modifier = modifier
            .then(surfaceModifier)
            .clip(shape)
            .padding(
                start = if (tailOnRight) 0.dp else gutter,
                end = if (tailOnRight) gutter else 0.dp,
            ),
    ) {
        content()
    }
}

@Composable
private fun ReplyQuoteStrip(quote: ReplyQuote, isOutgoing: Boolean, onClick: (() -> Unit)?) {
    val colors = AetherTheme.colors
    val ink = if (isOutgoing) colors.onOutgoingBubble else colors.onIncomingBubble
    val accent = if (isOutgoing) colors.onOutgoingBubble else colors.accent
    val barColor = if (isOutgoing) colors.specularHighlight else colors.accent
    Row(
        modifier = Modifier
            .padding(start = 6.dp, end = 6.dp, top = 6.dp)
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(12.dp))
            .background(ink.copy(alpha = QUOTE_TINT))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(barColor))
        Column(Modifier.padding(vertical = 6.dp).padding(end = 10.dp)) {
            Text(quote.author, style = AetherTheme.typography.labelSmall, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                quote.snippet,
                style = AetherTheme.typography.bodySmall,
                color = ink.copy(alpha = QUOTE_TEXT_ALPHA),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val QUOTE_TINT = 0.10f
private const val QUOTE_TEXT_ALPHA = 0.86f

@Composable
private fun BubbleTextWithMeta(model: MessageBubbleUiModel) {
    val colors = AetherTheme.colors
    val textColor = if (model.isOutgoing) colors.onOutgoingBubble else colors.onIncomingBubble
    val metaColor = if (model.isOutgoing) colors.onOutgoingBubbleSecondary else colors.onIncomingBubbleSecondary
    val layoutHolder = remember { arrayOfNulls<TextLayoutResult>(1) }
    val baseStyle = AetherTheme.typography.body
    val scale = AetherTheme.chatTextScale
    val bodyStyle = remember(baseStyle, scale) {
        if (scale == 1f) baseStyle else baseStyle.copy(fontSize = baseStyle.fontSize * scale, lineHeight = baseStyle.lineHeight * scale)
    }
    InlineMetaLayout(
        lastLayout = { layoutHolder[0] },
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp),
        text = {
            Text(
                text = model.text,
                style = bodyStyle,
                color = textColor,
                onTextLayout = { layoutHolder[0] = it },
            )
        },
        meta = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (model.edited && model.editedLabel != null) {
                    Text(model.editedLabel, style = AetherTheme.typography.timestamp, color = metaColor)
                }
                Text(model.timestamp, style = AetherTheme.typography.timestamp, color = metaColor)
                if (model.isOutgoing && model.tickStatus != null) {
                    AnimatedMessageTick(model.tickStatus, tint = tickTint(model.tickStatus))
                }
            }
        },
    )
}

/** Pure placement rule for the timestamp overlay, unit-tested. */
object InlineMeta {
    /** Returns true when [metaWidth] fits after a last line of [lastLineWidth] within [maxWidth]. */
    fun fitsInline(lastLineWidth: Int, metaWidth: Int, gap: Int, maxWidth: Int): Boolean = lastLineWidth + gap + metaWidth <= maxWidth
}

@Composable
private fun InlineMetaLayout(
    lastLayout: () -> TextLayoutResult?,
    modifier: Modifier,
    text: @Composable () -> Unit,
    meta: @Composable () -> Unit,
) {
    Layout(contents = listOf(text, meta), modifier = modifier) { (textMeasurables, metaMeasurables), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val textPlaceable = textMeasurables.first().measure(loose)
        val metaPlaceable = metaMeasurables.first().measure(loose)
        val gap = META_GAP.roundToPx()
        val layoutResult = lastLayout()
        val lastLineWidth = layoutResult?.let {
            val last = it.lineCount - 1
            (it.getLineRight(last) - it.getLineLeft(last)).toInt()
        } ?: textPlaceable.width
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
