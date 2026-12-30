package com.aether.core.designsystem.controls

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.Matter
import com.aether.core.designsystem.matter.MatterRenderer
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.StudioLight
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme

/**
 * A drop in a groove. Off, a bead rests at the start; switched on, it runs to the other end and leaves the groove
 * filled behind it. The two ends move on different springs, so the drop stretches on the way like a liquid.
 * Without [onCheckedChange] it only shows the state of the row it sits in, which takes the touch.
 */
@Composable
fun AetherSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val matter = AetherTheme.matter
    val colors = AetherTheme.colors
    val idle = if (colors.isDark && enabled) lerp(colors.control, colors.ink, IDLE) else colors.control
    val still = AetherTheme.motion.reducedMotion
    val light = rememberStudioLight()
    val press = rememberPress()
    val head by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (still) AetherTheme.motion.tactilePress() else spring(dampingRatio = 0.62f, stiffness = 700f),
        label = "switchHead",
    )
    val fill by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (still) AetherTheme.motion.tactilePress() else spring(dampingRatio = 0.9f, stiffness = 260f),
        label = "switchFill",
    )
    val touch = if (onCheckedChange == null) {
        Modifier
    } else {
        Modifier.toggleable(
            value = checked,
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        )
    }
    Spacer(
        modifier
            .size(TRACK_WIDTH, TRACK_HEIGHT)
            .squish(
                press,
                enabled = enabled && onCheckedChange != null,
                give = Give.Firm,
                haptic = HapticEvent.Detent,
                sound = TactileSound.Detent,
            )
            .then(touch)
            .matter(matter.well, TrackShape, press)
            .contrastOutline(MatterShape.Capsule)
            .drawBehind {
                val trail = if (enabled) matter.mine else matter.dormant
                val bead = if (enabled) matter.control else matter.dormant
                drop(head.coerceIn(-OVERSHOOT, 1f + OVERSHOOT), fill.coerceIn(0f, 1f), trail, bead, idle, light)
            },
    )
}

private fun DrawScope.drop(head: Float, fill: Float, trail: Matter, bead: Matter, idle: Color, light: StudioLight) {
    val inset = INSET.toPx()
    val side = size.height - inset * 2f
    val travel = size.width - inset * 2f - side
    val at = travel * head
    val rtl = layoutDirection == LayoutDirection.Rtl
    fun place(from: Float, width: Float, matter: Matter, shrink: Float) {
        val x = inset + from
        val extent = Size(width - shrink * 2f, side - shrink * 2f)
        val left = if (rtl) size.width - x - width + shrink else x + shrink
        with(MatterRenderer) { body(matter, MatterShape.Capsule, light, Offset(left, inset + shrink), extent) }
    }
    val tail = at * (1f - fill)
    val skin = trail.copy(albedo = lerp(idle, trail.albedo, fill), gel = trail.gel && fill > HALF)
    place(tail, side + at - tail, skin, 0f)
    if (fill > 0f) place(at, side, bead, side * EYE)
}

private val TRACK_WIDTH = 60.dp
private val TRACK_HEIGHT = 34.dp
private val INSET = 3.5.dp
private val TrackShape = MatterShape(1000.dp, edge = 9.dp)
private const val OVERSHOOT = 0.06f
private const val EYE = 0.17f
private const val HALF = 0.5f

/** How much lighter than other controls a switched-off drop is at night, so that it shows in its hollow. */
private const val IDLE = 0.2f
