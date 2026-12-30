package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.PinnedUi
import com.aether.feature.chat.model.MessageKind
import kotlinx.collections.immutable.ImmutableList

private val PinnedGlassSpec = GlassSpec(
    blurRadius = 24.dp,
    highlightAlpha = 0.24f,
    hairlineWidth = 0.8.dp,
)

private val MicroChipGlassSpec = GlassSpec(
    blurRadius = 18.dp,
    highlightAlpha = 0.22f,
    hairlineWidth = 0.75.dp,
    fallbackMinAlpha = 0.86f,
)

private val PinnedRowTactileSpec = TactilePressSpec(
    pressedScale = 0.98f,
    maxTiltDegrees = 2.4f,
    rippleMaxRadiusDp = 120f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private val UnpinTactileSpec = TactilePressSpec(
    pressedScale = 0.90f,
    maxTiltDegrees = 4.5f,
    rippleMaxRadiusDp = 42f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/** Pure pinned-banner cycling (Phase 109): newest pin first, each tap jumps then advances, wrapping around. */
object PinnedCycler {
    fun current(index: Int, size: Int): Int = if (size == 0) 0 else index.mod(size)

    fun next(index: Int, size: Int): Int = if (size == 0) 0 else (current(index, size) + 1) % size
}

/**
 * Smoked-crystal single-line pinned banner: shows "Pinned message i of n" with luminous turquoise-gold segment
 * indicators; tapping jumps to the shown pin and advances to the next one.
 */
@Composable
fun PinnedBanner(
    pinned: ImmutableList<PinnedUi>,
    onJump: (String) -> Unit,
    onUnpin: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (pinned.isEmpty()) return
    var index by remember { mutableIntStateOf(0) }
    val shown = PinnedCycler.current(index, pinned.size)
    val pin = pinned[shown]
    val colors = AetherTheme.colors
    val activeBarBrush = remember(colors.causticGlow, colors.specularHighlight) {
        Brush.verticalGradient(listOf(colors.causticGlow, colors.specularHighlight))
    }
    AetherGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp),
        shape = RoundedCornerShape(20.dp),
        spec = PinnedGlassSpec,
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .aetherTactilePress(
                    enabled = true,
                    spec = PinnedRowTactileSpec,
                    causticColor = colors.causticGlow,
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                ) {
                    onJump(pin.messageId)
                    index = PinnedCycler.next(shown, pinned.size)
                }
                .padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp)
                .testTag("pinned-banner"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.height(34.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                pinned.indices.forEach { i ->
                    Box(
                        Modifier
                            .width(3.dp)
                            .weight(1f)
                            .then(
                                if (i == shown) {
                                    Modifier.background(activeBarBrush, RoundedCornerShape(2.dp))
                                } else {
                                    Modifier.background(colors.hairline, RoundedCornerShape(2.dp))
                                },
                            ),
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Icon(Icons.Rounded.PushPin, contentDescription = null, tint = colors.accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            AnimatedContent(
                pin,
                transitionSpec = { slideInVertically { it } + fadeIn() togetherWith slideOutVertically { -it } + fadeOut() },
                label = "pin",
                modifier = Modifier.weight(1f),
            ) { p ->
                Column {
                    Text(
                        stringResource(R.string.chat_pinned_label, PinnedCycler.current(pinned.indexOf(p), pinned.size) + 1, pinned.size),
                        style = AetherTheme.typography.labelSmall,
                        color = colors.accent,
                        maxLines = 1,
                    )
                    Text(
                        p.snippet.ifEmpty { stringResource(kindLabel(p.kind)) },
                        style = AetherTheme.typography.bodySmall,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("pinned-snippet"),
                    )
                }
            }
            val unpinLabel = stringResource(R.string.chat_pinned_unpin)
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .aetherTactilePress(enabled = true, spec = UnpinTactileSpec, causticColor = colors.specularHighlight)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClick = { onUnpin(pin.messageId) },
                    )
                    .semantics { contentDescription = unpinLabel },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, contentDescription = null, tint = colors.inkSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

internal fun kindLabel(kind: MessageKind): Int = when (kind) {
    MessageKind.IMAGE -> R.string.chat_photo
    MessageKind.VIDEO -> R.string.chat_video
    MessageKind.GIF -> R.string.chat_gif
    MessageKind.VOICE_NOTE -> R.string.chat_voice_message
    MessageKind.VIDEO_CIRCLE -> R.string.chat_video_message
    MessageKind.DOCUMENT -> R.string.chat_document
    MessageKind.ALBUM -> R.string.chat_album
    MessageKind.STICKER -> R.string.chat_sticker
    MessageKind.LOCATION -> R.string.chat_location
    MessageKind.CONTACT -> R.string.chat_contact
    MessageKind.EVENT -> R.string.chat_event
    MessageKind.POLL -> R.string.chat_poll
    MessageKind.CHECKLIST -> R.string.chat_checklist
    else -> R.string.chat_unsupported
}

/** Quiet smoked-glass micro-capsule for date dividers, floating scroll date pills, and subtle notices. */
@Composable
fun DayChip(label: String, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = modifier.padding(vertical = 2.dp),
        shape = CircleShape,
        hazeState = null,
        spec = MicroChipGlassSpec,
        shadowElevation = 4.dp,
    ) {
        Text(
            text = label,
            style = AetherTheme.typography.labelSmall,
            color = colors.ink.copy(alpha = DAY_CHIP_INK_ALPHA),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun DayDividerRow(label: String) {
    Box(Modifier.fillMaxWidth().testTag("day-divider"), contentAlignment = Alignment.Center) { DayChip(label) }
}

@Composable
fun UnreadDividerRow(count: Int) {
    val colors = AetherTheme.colors
    val startLineBrush = remember(colors.specularHighlight) {
        Brush.horizontalGradient(listOf(Color.Transparent, colors.specularHighlight.copy(alpha = UNREAD_LINE_ALPHA)))
    }
    val endLineBrush = remember(colors.specularHighlight) {
        Brush.horizontalGradient(listOf(colors.specularHighlight.copy(alpha = UNREAD_LINE_ALPHA), Color.Transparent))
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("unread-divider"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.weight(1f).height(0.85.dp).background(startLineBrush))
        AetherGlassSurface(
            shape = CircleShape,
            hazeState = null,
            spec = MicroChipGlassSpec,
            shadowElevation = 3.dp,
        ) {
            Text(
                text = pluralStringResource(R.plurals.chat_unread_divider, count, count),
                style = AetherTheme.typography.labelSmall,
                color = colors.accent,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
        }
        Box(Modifier.weight(1f).height(0.85.dp).background(endLineBrush))
    }
}

/** Tactile 3D smoked-glass jump-to-bottom orb with a glossy Nishapur turquoise unread crystal bead. */
@Composable
fun JumpToBottomFab(visible: Boolean, unread: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val arrowTint = if (colors.isDark) colors.specularHighlight else colors.ink
    val label = if (unread > 0) {
        pluralStringResource(R.plurals.chat_jump_unread, unread, unread)
    } else {
        stringResource(R.string.chat_jump_to_bottom)
    }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = scaleIn(motion.orbBloom()) + fadeIn(motion.fade()),
        exit = scaleOut(motion.swipeSnap()) + fadeOut(motion.fade()),
    ) {
        Box {
            AetherOrbButton(
                onClick = onClick,
                contentDescription = label,
                size = 46.dp,
                style = OrbStyle.SmokedGlass,
                haptic = HapticEvent.CeramicTap,
                modifier = Modifier
                    .padding(top = 8.dp, end = 4.dp)
                    .testTag("jump-fab"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = arrowTint,
                    modifier = Modifier.size(22.dp),
                )
            }
            if (unread > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .defaultMinSize(minWidth = 22.dp, minHeight = 20.dp)
                        .opticalCrystalSurface(
                            shape = CircleShape,
                            startColor = colors.outgoingBubbleStart,
                            endColor = colors.outgoingBubbleEnd,
                            specularColor = colors.specularHighlight,
                            causticColor = colors.causticGlow,
                            light = light,
                            eco = eco,
                            highContrastBorder = highContrastBorder,
                            elevationGlowAlpha = UNREAD_BEAD_GLOW_ALPHA,
                        )
                        .clip(CircleShape)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                        .testTag("jump-fab-badge"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (unread > MAX_BADGE) "$MAX_BADGE+" else unread.toString(),
                        style = AetherTheme.typography.labelSmall,
                        color = colors.onOutgoingBubble,
                    )
                }
            }
        }
    }
}

private const val MAX_BADGE = 99
private const val DAY_CHIP_INK_ALPHA = 0.90f
private const val UNREAD_LINE_ALPHA = 0.34f
private const val UNREAD_BEAD_GLOW_ALPHA = 0.30f
