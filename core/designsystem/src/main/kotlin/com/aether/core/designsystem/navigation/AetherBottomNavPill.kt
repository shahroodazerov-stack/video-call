package com.aether.core.designsystem.navigation

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.R
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIconSize
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** Top-level destinations of the home hub. */
enum class AetherNavDestination(val icon: AetherIcon, @StringRes val labelRes: Int) {
    Chats(AetherIcon.Chats, R.string.aether_nav_chats),
    Stories(AetherIcon.Stories, R.string.aether_nav_stories),
    Calls(AetherIcon.Calls, R.string.aether_nav_calls),
    Communities(AetherIcon.Communities, R.string.aether_nav_communities),
}

@Immutable
data class AetherNavItem(val destination: AetherNavDestination, val unreadCount: Int = 0)

/** Default item set in canonical order. */
val DefaultAetherNavItems: ImmutableList<AetherNavItem> = persistentListOf(
    AetherNavItem(AetherNavDestination.Chats),
    AetherNavItem(AetherNavDestination.Stories),
    AetherNavItem(AetherNavDestination.Calls),
    AetherNavItem(AetherNavDestination.Communities),
)

private val ItemWidth = 76.dp
private val PillHeight = 64.dp
private val PillPadding = 6.dp

/**
 * Floating frosted pill navigation: spring-sliding selection capsule, spring-popping unread badges, and
 * slide-away visibility (drive [visible] from [NavPillAutoHideState]).
 */
@Composable
fun AetherBottomNavPill(
    items: ImmutableList<AetherNavItem>,
    selected: AetherNavDestination,
    onSelect: (AetherNavDestination) -> Unit,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
) {
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(motion.swipeSnap()) { it * 2 } + fadeIn(motion.fade()),
        exit = slideOutVertically(motion.swipeSnap()) { it * 2 } + fadeOut(motion.fade()),
    ) {
        AetherGlassSurface(
            modifier = Modifier.padding(bottom = 12.dp).height(PillHeight),
            shape = CircleShape,
            shadowElevation = 12.dp,
            border = colors.hairline,
        ) {
            val selectedIndex = items.indexOfFirst { it.destination == selected }.coerceAtLeast(0)
            val indicatorOffset by animateDpAsState(
                targetValue = ItemWidth * selectedIndex,
                animationSpec = motion.swipeSnap(),
                label = "navIndicator",
            )
            Box(Modifier.padding(PillPadding)) {
                Box(
                    Modifier
                        .offset { IntOffset(indicatorOffset.roundToPx(), 0) }
                        .width(ItemWidth)
                        .fillMaxHeight()
                        .background(colors.accent.copy(alpha = INDICATOR_ALPHA), CircleShape),
                )
                Row(Modifier.selectableGroup()) {
                    items.forEach { item ->
                        NavPillItem(item, item.destination == selected) { onSelect(item.destination) }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavPillItem(item: AetherNavItem, selected: Boolean, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    val label = stringResource(item.destination.labelRes)
    val badgeDescription = if (item.unreadCount > 0) {
        pluralStringResource(R.plurals.aether_unread_badge_description, item.unreadCount, item.unreadCount)
    } else {
        null
    }
    Column(
        modifier = Modifier
            .width(ItemWidth)
            .fillMaxHeight()
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.Tab,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            )
            .semantics { contentDescription = listOfNotNull(label, badgeDescription).joinToString(", ") },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box {
            Icon(
                imageVector = AetherIcons.vector(item.destination.icon, AetherIconSize.Compact),
                contentDescription = null,
                tint = if (selected) colors.ink else colors.inkSecondary,
            )
            AetherBadge(
                count = item.unreadCount,
                modifier = Modifier.align(Alignment.TopEnd).offset(x = 10.dp, y = (-6).dp),
            )
        }
        // The pill has a fixed footprint; at very large font scales the labels would truncate to a few letters,
        // so they collapse to icons only while the full label stays available through the item's semantics.
        if (LocalDensity.current.fontScale <= MAX_LABEL_FONT_SCALE) {
            Text(
                text = label,
                style = AetherTheme.typography.labelSmall,
                color = if (selected) colors.ink else colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

/** Above this font scale the nav pill shows icons only (labels remain in accessibility semantics). */
const val MAX_LABEL_FONT_SCALE = 1.5f

/** Badge counters stop growing past this font scale. */
const val MAX_BADGE_FONT_SCALE = 1.3f

/** Unread counter that springs in/out and pops on every change. */
@Composable
fun AetherBadge(count: Int, modifier: Modifier = Modifier) {
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val pop = remember { Animatable(1f) }
    LaunchedEffect(count) {
        if (count > 0 && !motion.reducedMotion) {
            pop.snapTo(BADGE_POP_SCALE)
            pop.animateTo(1f, motion.bubblePop())
        }
    }
    AnimatedVisibility(
        visible = count > 0,
        modifier = modifier,
        enter = scaleIn(motion.bubblePop()) + fadeIn(motion.fade()),
        exit = scaleOut(motion.bubblePop()) + fadeOut(motion.fade()),
    ) {
        val overflow = stringResource(R.string.aether_badge_overflow)
        Box(
            modifier = Modifier
                .scale(pop.value)
                .sizeIn(minWidth = 18.dp, minHeight = 18.dp)
                .background(colors.accent, CircleShape)
                .padding(horizontal = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = count,
                transitionSpec = {
                    val direction = if (targetState > initialState) 1 else -1
                    (slideInVertically(motion.bubblePop()) { it * direction } + fadeIn(motion.fade())) togetherWith
                        (slideOutVertically(motion.bubblePop()) { -it * direction } + fadeOut(motion.fade()))
                },
                label = "badgeCount",
            ) { value ->
                // Badges are decorative counters (the count is also announced by the owner's semantics); cap their
                // scaling so they never swallow the icon they annotate at extreme accessibility font sizes.
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(MAX_BADGE_FONT_SCALE)),
                ) {
                    Text(
                        text = if (value > MAX_BADGE) overflow else value.toString(),
                        style = AetherTheme.typography.timestamp,
                        color = colors.onAccent,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private const val INDICATOR_ALPHA = 0.18f
private const val BADGE_POP_SCALE = 1.35f
private const val MAX_BADGE = 99
