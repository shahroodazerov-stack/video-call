package com.aether.core.designsystem.controls

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.theme.AetherTheme
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.delay

/** One bubble of a [BubbleMenu]; [id] is also its test tag. */
@Immutable
data class BubbleMenuItem(val id: String, val label: String, val icon: ImageVector)

/**
 * A menu whose entries rise one after the other out of the bubble that opened it. Each drifts a little to the side
 * on the way up, as bubbles do, and settles next to its label.
 *
 * Place it right above the opening control; it occupies no space while [expanded] is false. As a [stream] the
 * bubbles climb through the middle of the available width and their labels take turns on both sides.
 */
@Composable
fun BubbleMenu(
    expanded: Boolean,
    items: ImmutableList<BubbleMenuItem>,
    onPick: (BubbleMenuItem) -> Unit,
    modifier: Modifier = Modifier,
    stream: Boolean = false,
) {
    var shown by remember { mutableStateOf(expanded) }
    if (expanded) shown = true
    if (!shown) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (stream) 4.dp else 10.dp)) {
        items.forEachIndexed { index, item ->
            // The entry closest to the opening bubble leaves first and returns last.
            val order = items.lastIndex - index
            val place = MenuPlace(order, side = if (index % 2 == 0) 1f else -1f, stream = stream)
            MenuBubble(item, place, expanded, onPick) { if (order == 0) shown = false }
        }
    }
}

/** Where an entry comes from and to which side it leans. */
private data class MenuPlace(val order: Int, val side: Float, val stream: Boolean)

@Composable
private fun MenuBubble(
    item: BubbleMenuItem,
    place: MenuPlace,
    expanded: Boolean,
    onPick: (BubbleMenuItem) -> Unit,
    onGone: () -> Unit,
) {
    val motion = AetherTheme.motion
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val rise = remember { Animatable(if (motion.reducedMotion) 1f else 0f) }
    val press = rememberPress()
    LaunchedEffect(expanded) {
        if (expanded) {
            delay(place.order * STAGGER_MILLIS)
            rise.animateTo(1f, motion.orbBloom())
        } else {
            rise.animateTo(0f, motion.fade())
            onGone()
        }
    }
    Row(
        modifier = Modifier
            .then(if (place.stream) Modifier.fillMaxWidth() else Modifier)
            .graphicsLayer {
                val t = rise.value
                val sway = sin(t.coerceIn(0f, 1f) * PI).toFloat() * SWAY.toPx() * place.side
                translationX = sway
                translationY = (1f - t) * RISE.toPx() * (place.order + 1)
                scaleX = START + (1f - START) * t
                scaleY = scaleX
                alpha = (t * 1.6f).coerceIn(0f, 1f)
                transformOrigin = TransformOrigin(if (place.stream) 0.5f else if (rtl) 1f else 0f, 1f)
            }
            .squish(press, give = Give.Soft, haptic = HapticEvent.Tap, sound = TactileSound.Pop)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button) { onPick(item) }
            .testTag(item.id),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        val before = place.stream && place.side < 0f
        if (place.stream) MenuLabel(if (before) item.label else null, TextAlign.End, Modifier.weight(1f))
        MenuFilm(item, press, Modifier.graphicsLayer { if (place.stream) translationX = place.side * LEAN.toPx() * if (rtl) 1f else -1f })
        if (place.stream) {
            MenuLabel(if (before) null else item.label, TextAlign.Start, Modifier.weight(1f))
        } else {
            MenuLabel(item.label, TextAlign.Start, Modifier.padding(end = 20.dp))
        }
    }
}

@Composable
private fun MenuFilm(item: BubbleMenuItem, press: PressState, modifier: Modifier) {
    Box(
        modifier.size(56.dp).soapBubble(flowing = true, hero = false, seed = item.id.length * 1.3f, press = press),
        contentAlignment = Alignment.Center,
    ) {
        Icon(item.icon, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(23.dp))
    }
}

@Composable
private fun MenuLabel(text: String?, align: TextAlign, modifier: Modifier) {
    Text(text.orEmpty(), modifier, AetherTheme.colors.ink, style = AetherTheme.typography.titleSmall, textAlign = align)
}

private const val STAGGER_MILLIS = 34L
private const val START = 0.3f
private val SWAY = 10.dp
private val RISE = 40.dp
private val LEAN = 13.dp
