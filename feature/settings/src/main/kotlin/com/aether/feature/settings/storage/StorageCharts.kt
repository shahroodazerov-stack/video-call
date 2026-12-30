package com.aether.feature.settings.storage

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** Wedge colours drawn from the active palette; the last one is reserved for "other chats". */
@Composable
internal fun sliceColors(): ImmutableList<Color> {
    val c = AetherTheme.colors
    return persistentListOf(c.accent, c.outgoingBubble, c.accent, c.accent, c.closeFriends, c.inkTertiary)
}

internal fun ImmutableList<Color>.forSlice(index: Int, slice: StorageSlice): Color =
    if (slice.chatId == null) last() else this[index % (size - 1)]

/** Donut of storage per chat. Purely visual: the legend next to it carries the accessible text. */
@Composable
internal fun StorageDonut(slices: ImmutableList<StorageSlice>, description: String, modifier: Modifier = Modifier, diameter: Dp = 140.dp) {
    val colors = sliceColors()
    val track = AetherTheme.colors.hairline
    val motion = AetherTheme.motion
    val sweep = remember { Animatable(if (motion.reducedMotion) 1f else 0f) }
    LaunchedEffect(slices) { sweep.animateTo(1f, motion.heroTransition()) }
    val progress = sweep.value
    Canvas(modifier.size(diameter).clearAndSetSemantics { contentDescription = description }) {
        val stroke = size.minDimension * STROKE_FRACTION
        val inset = stroke / 2
        val arcSize = Size(size.width - stroke, size.height - stroke)
        drawArc(track, 0f, FULL_CIRCLE, useCenter = false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke))
        var start = START_ANGLE
        slices.forEachIndexed { index, slice ->
            val angle = slice.fraction * FULL_CIRCLE * progress
            val gap = if (slices.size > 1) GAP_DEGREES.coerceAtMost(angle / 2) else 0f
            drawArc(
                colors.forSlice(index, slice),
                start + gap / 2,
                angle - gap,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(stroke),
            )
            start += angle
        }
    }
}

/** One legend line: colour dot, label and value. */
@Composable
internal fun LegendRow(color: Color, label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).background(color, CircleShape))
        Text(label, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.ink, modifier = Modifier.weight(1f), maxLines = 1)
        Text(value, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary)
    }
}

/**
 * Raw-vs-wire bar for one codec: the full track is the uncompressed size, the filled part is what was actually
 * sent. Bars are scaled against [maxRaw] so codecs are comparable; mirrored in RTL.
 */
@Composable
internal fun SavingsBar(savings: SavingsUi, maxRaw: Long, title: String, detail: String) {
    val colors = AetherTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val description = stringResource(R.string.settings_a11y_pair, title, detail)
    Column(
        Modifier.fillMaxWidth().padding(
            horizontal = 16.dp,
            vertical = 8.dp,
        ).clearAndSetSemantics { contentDescription = description },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = colors.ink, modifier = Modifier.weight(1f))
            Text(detail, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
        }
        Canvas(Modifier.fillMaxWidth().height(14.dp).padding(top = 4.dp)) {
            val radius = CornerRadius(size.height / 2)
            drawRoundRect(colors.hairline, cornerRadius = radius)
            if (maxRaw <= 0) return@Canvas
            val rawWidth = size.width * (savings.rawBytes.toFloat() / maxRaw)
            val wireWidth = size.width * (savings.wireBytes.toFloat() / maxRaw)
            val rawX = if (rtl) size.width - rawWidth else 0f
            val wireX = if (rtl) size.width - wireWidth else 0f
            drawRoundRect(
                colors.accent.copy(alpha = RAW_ALPHA),
                topLeft = Offset(rawX, 0f),
                size = Size(rawWidth, size.height),
                cornerRadius = radius,
            )
            drawRoundRect(colors.accent, topLeft = Offset(wireX, 0f), size = Size(wireWidth, size.height), cornerRadius = radius)
        }
    }
}

private const val STROKE_FRACTION = 0.16f
private const val FULL_CIRCLE = 360f
private const val START_ANGLE = -90f
private const val GAP_DEGREES = 2f
private const val RAW_ALPHA = 0.28f
