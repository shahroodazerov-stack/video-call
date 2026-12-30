package com.aether.core.designsystem.controls

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterRenderer
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme

/** A dimple that a bead drops into once it is chosen. It only shows the state; the row around it takes the touch. */
@Composable
fun SelectionBead(selected: Boolean, modifier: Modifier = Modifier) {
    val matter = AetherTheme.matter
    val colors = AetherTheme.colors
    val light = rememberStudioLight()
    val fill by animateFloatAsState(if (selected) 1f else 0f, AetherTheme.motion.orbBloom(), label = "selectionBead")
    Spacer(
        modifier
            .size(28.dp)
            .matter(matter.well, DimpleShape)
            .contrastOutline(MatterShape.Capsule)
            .drawBehind {
                if (fill <= 0.02f) return@drawBehind
                val side = size.minDimension * (0.88f * fill)
                val at = Offset((size.width - side) / 2f, (size.height - side) / 2f)
                with(MatterRenderer) { body(matter.mine, MatterShape.Capsule, light, at, Size(side, side)) }
                val check = Path().apply {
                    moveTo(size.width * 0.33f, size.height * 0.52f)
                    lineTo(size.width * 0.45f, size.height * 0.64f)
                    lineTo(size.width * 0.68f, size.height * 0.38f)
                }
                val stroke = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                drawPath(check, colors.onOutgoingBubble.copy(alpha = fill.coerceIn(0f, 1f)), style = stroke)
            },
    )
}

/** A groove that fills up. With a null [progress] a drop runs back and forth in it. */
@Composable
fun AetherMeter(progress: Float?, modifier: Modifier = Modifier, danger: Boolean = false) {
    val matter = AetherTheme.matter
    val light = rememberStudioLight()
    val filled by animateFloatAsState(progress?.coerceIn(0f, 1f) ?: 0f, AetherTheme.motion.swipeSnap(), label = "meter")
    val running = progress == null && AetherTheme.motion.ambientAnimationsEnabled && !AetherTheme.ecoMode
    val phase by if (running) {
        rememberInfiniteTransition(label = "meter").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(RUN_MILLIS, easing = LinearEasing), RepeatMode.Reverse),
            label = "meterRun",
        )
    } else {
        remember { mutableFloatStateOf(0.5f) }
    }
    Spacer(
        modifier
            .fillMaxWidth()
            .height(14.dp)
            .semantics {
                progressBarRangeInfo = progress?.let { ProgressBarRangeInfo(it.coerceIn(0f, 1f), 0f..1f) }
                    ?: ProgressBarRangeInfo.Indeterminate
            }
            .matter(matter.well, MatterShape.Capsule)
            .drawBehind {
                val inset = 2.dp.toPx()
                val thickness = size.height - inset * 2f
                val length = size.width - inset * 2f
                val share = if (progress == null) RUNNER else filled
                if (share <= 0f) return@drawBehind
                val width = (length * share).coerceAtLeast(thickness)
                val from = if (progress == null) (length - width) * phase else 0f
                val left = if (layoutDirection == LayoutDirection.Rtl) size.width - inset - from - width else inset + from
                val skin = if (danger) matter.danger else matter.mine
                with(MatterRenderer) { body(skin, MatterShape.Capsule, light, Offset(left, inset), Size(width, thickness)) }
            },
    )
}

/**
 * One of several filters. The chosen one is a capsule of your own matter, the others are plain words, or quiet
 * capsules when [bare] is off.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AetherChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    bare: Boolean = false,
    enabled: Boolean = true,
    role: Role = Role.Tab,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    val press = rememberPress()
    val skin = when {
        selected -> matter.mine
        bare -> null
        else -> matter.control
    }
    val ink: Color = when {
        !enabled -> colors.inkTertiary
        selected -> colors.onOutgoingBubble
        bare -> colors.inkSecondary
        else -> colors.onControl
    }
    Row(
        modifier = modifier
            .heightIn(min = 44.dp)
            .squish(press, enabled = enabled, give = Give.Soft, haptic = HapticEvent.Detent, sound = TactileSound.Detent)
            .then(if (skin == null) Modifier else Modifier.matter(skin, MatterShape.Capsule, press).contrastOutline(MatterShape.Capsule))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = role,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = onLongClickLabel,
            )
            .semantics { if (role != Role.Button) this.selected = selected }
            .padding(horizontal = if (bare && !selected) 14.dp else 18.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
        Text(label, style = AetherTheme.typography.label, color = ink, maxLines = 1)
    }
}

/** Short news at the bottom of the screen, on a capsule. */
@Composable
fun AetherSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(state, modifier) { data ->
        AetherTray(Modifier.padding(16.dp), shape = MatterShape.Tray, matter = AetherTheme.matter.raised) {
            Row(
                Modifier.padding(start = 20.dp, end = 10.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 44.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    data.visuals.message,
                    style = AetherTheme.typography.bodySmall,
                    color = AetherTheme.colors.ink,
                    modifier = Modifier.weight(1f, fill = false).padding(end = 10.dp),
                )
                data.visuals.actionLabel?.let { label ->
                    AetherTextButton(onClick = data::performAction, role = TextButtonRole.Primary) { Text(label) }
                }
            }
        }
    }
}

private val DimpleShape = MatterShape(1000.dp, edge = 8.dp)
private const val RUNNER = 0.24f
private const val RUN_MILLIS = 900
