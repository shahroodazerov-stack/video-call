package com.aether.feature.home.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.NoOpAetherHaptics
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.model.SwipeDetents
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch

/**
 * Phase 087 — carved-ceramic chat slab with magnetic spring swipe detents. Dragging towards the end edge passes
 * "read/unread" (Nishapur turquoise) then "pin" (brushed champagne gold); towards the start edge "mute" (smoked gold)
 * then "archive" (sculpted ruby). Each detent crossing fires [AetherHaptics.onSwipeReplyThreshold], reveals a 3D
 * sculpted action pill, and springs back via `AetherTheme.motion.swipeSnap()`. Every action is also exposed as an
 * accessibility custom action.
 */
@Composable
internal fun SwipeableChatRow(
    row: ChatRowUi,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onAction: (ChatSwipeAction) -> Unit,
    modifier: Modifier = Modifier,
    haptics: AetherHaptics = NoOpAetherHaptics,
) {
    val density = LocalDensity.current
    val motion = AetherTheme.motion
    val detent = with(density) { DETENT.toPx() }
    val maxDetent = detent * SwipeDetents.COUNT
    val max = detent * (SwipeDetents.COUNT + OVERSHOOT)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val offset = remember { Animatable(0f) }
    var level by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val labels = ChatSwipeAction.entries.associateWith { actionLabel(row, it) }
    // Remembered so a recomposition of the list does not hand every ChatRow a fresh (unequal) action list.
    val actions = remember(labels, onAction) {
        ChatSwipeAction.entries.map { action ->
            CustomAccessibilityAction(labels.getValue(action)) {
                onAction(action)
                true
            }
        }.toImmutableList()
    }
    val dragState = rememberDraggableState { delta ->
        scope.launch {
            // Offset is kept in "towards the end edge" terms so the detents mean the same thing in RTL.
            val directed = if (rtl) -delta else delta
            val pastMaxDetent = abs(offset.value) >= maxDetent && offset.value * directed > 0f
            val applied = if (pastMaxDetent) directed * OVERSHOOT_RESISTANCE else directed
            val next = (offset.value + applied).coerceIn(-max, max)
            offset.snapTo(next)
            val reached = SwipeDetents.level(next, detent)
            if (reached != level) {
                level = reached
                haptics.onSwipeReplyThreshold()
            }
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(ChatSlabShape)
            .testTag(HomeTestTags.swipe(row.id)),
    ) {
        val action = SwipeDetents.actionAt(level)
        if (offset.value != 0f) {
            SwipeBackground(
                towardsEnd = offset.value > 0f,
                action = action,
                label = action?.let(labels::getValue),
            )
        }
        ChatRow(
            row = row,
            onClick = onClick,
            onLongClick = onLongClick,
            customActions = actions,
            modifier = Modifier
                .offset { IntOffset(((if (rtl) -offset.value else offset.value)).roundToInt(), 0) }
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStopped = {
                        SwipeDetents.actionAt(level)?.let(onAction)
                        level = 0
                        offset.animateTo(0f, motion.swipeSnap())
                    },
                ),
        )
    }
}

@Composable
private fun BoxScope.SwipeBackground(
    towardsEnd: Boolean,
    action: ChatSwipeAction?,
    label: String?,
) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val pillScale by animateFloatAsState(
        targetValue = if (action != null) 1f else 0.88f,
        animationSpec = motion.orbBloom(),
        label = "swipePillScale",
    )
    Row(
        modifier = Modifier
            .matchParentSize()
            .background(colors.surface, ChatSlabShape)
            .padding(horizontal = 16.dp),
        horizontalArrangement = if (towardsEnd) Arrangement.Start else Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (action != null && label != null) {
            SwipeActionPill(
                action = action,
                label = label,
                light = light,
                eco = eco,
                modifier = Modifier.graphicsLayer {
                    scaleX = pillScale
                    scaleY = pillScale
                },
            )
        } else {
            AetherGlassSurface(
                modifier = Modifier.graphicsLayer {
                    scaleX = pillScale
                    scaleY = pillScale
                },
                shape = CircleShape,
                tint = colors.surfaceElevated,
                hazeState = null,
                spec = SwipeTrackGlassSpec,
                border = colors.hairline,
            ) {
                Box(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Icon(
                        imageVector = if (towardsEnd) {
                            AetherIcons.vector(AetherIcon.TickRead, AetherIconSize.Compact)
                        } else {
                            Icons.Filled.Notifications
                        },
                        contentDescription = null,
                        tint = colors.inkSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SwipeActionPill(
    action: ChatSwipeAction,
    label: String,
    light: SpatialLightState,
    eco: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = AetherTheme.colors
    val (startColor, endColor, glowColor, inkColor) = when (action) {
        ChatSwipeAction.ToggleRead -> SwipePillPalette(
            start = colors.outgoingBubbleStart,
            end = colors.outgoingBubbleEnd,
            glow = colors.causticGlow,
            ink = colors.onOutgoingBubble,
        )
        ChatSwipeAction.TogglePin -> SwipePillPalette(
            start = lerp(colors.specularHighlight, Color.White, 0.14f),
            end = lerp(colors.alert, GoldDeepShadow, 0.24f),
            glow = colors.specularHighlight,
            ink = colors.onAlert,
        )
        ChatSwipeAction.ToggleMute -> SwipePillPalette(
            start = lerp(colors.alert, colors.surfaceElevated, 0.18f),
            end = lerp(colors.alert, GoldDeepShadow, 0.34f),
            glow = colors.specularHighlight,
            ink = colors.onAlert,
        )
        ChatSwipeAction.ToggleArchive -> SwipePillPalette(
            start = lerp(colors.rubyDanger, Color.White, 0.10f),
            end = lerp(colors.rubyDanger, RubyDeepShadow, 0.40f),
            glow = colors.rubyDanger,
            ink = Color.White,
        )
    }
    Row(
        modifier = modifier
            .opticalCrystalSurface(
                shape = CircleShape,
                startColor = startColor,
                endColor = endColor,
                specularColor = colors.specularHighlight,
                causticColor = glowColor,
                light = light,
                eco = eco,
                highContrastBorder = colors.specularHighlight.copy(alpha = 0.42f),
                elevationGlowAlpha = SWIPE_PILL_GLOW_ALPHA,
            )
            .clip(CircleShape)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = actionIcon(action),
            contentDescription = null,
            tint = inkColor,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = AetherTheme.typography.labelSmall,
            color = inkColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class SwipePillPalette(
    val start: Color,
    val end: Color,
    val glow: Color,
    val ink: Color,
)

private fun actionIcon(action: ChatSwipeAction): ImageVector = when (action) {
    ChatSwipeAction.ToggleRead -> AetherIcons.vector(AetherIcon.TickRead, AetherIconSize.Compact)
    ChatSwipeAction.TogglePin -> AetherIcons.vector(AetherIcon.Pin, AetherIconSize.Compact)
    ChatSwipeAction.ToggleMute -> Icons.Filled.Notifications
    ChatSwipeAction.ToggleArchive -> ArchiveTrayIcon
}

private val ArchiveTrayIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "Aether.Home.ArchiveTray",
        defaultWidth = 20.dp,
        defaultHeight = 20.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        val paths = listOf(
            "M4 5.5h16a1 1 0 0 1 1 1v2.5a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V6.5a1 1 0 0 1 1-1z",
            "M5.5 10v8.5a1.5 1.5 0 0 0 1.5 1.5h10a1.5 1.5 0 0 0 1.5-1.5V10",
            "M9.75 14h4.5",
        )
        paths.forEach { data ->
            addPath(
                pathData = addPathNodes(data),
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.92f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()
}

@Composable
private fun actionLabel(row: ChatRowUi, action: ChatSwipeAction): String = stringResource(
    when (action) {
        ChatSwipeAction.ToggleRead -> if (row.hasUnread) R.string.home_action_mark_read else R.string.home_action_mark_unread
        ChatSwipeAction.TogglePin -> if (row.pinned) R.string.home_action_unpin else R.string.home_action_pin
        ChatSwipeAction.ToggleMute -> if (row.muted) R.string.home_action_unmute else R.string.home_action_mute
        ChatSwipeAction.ToggleArchive -> if (row.archived) R.string.home_action_unarchive else R.string.home_action_archive
    },
)

private val DETENT = 88.dp
private const val OVERSHOOT = 0.4f
private const val OVERSHOOT_RESISTANCE = 0.45f
private const val SWIPE_PILL_GLOW_ALPHA = 0.22f
private val GoldDeepShadow = Color(0xFF4A381C)
private val RubyDeepShadow = Color(0xFF4A0A0D)

private val SwipeTrackGlassSpec = GlassSpec(
    blurRadius = 14.dp,
    noiseAlpha = 0.025f,
    highlightAlpha = 0.16f,
    hairlineWidth = 0.75.dp,
)
