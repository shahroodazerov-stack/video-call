package com.aether.feature.home.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.StoryChipUi
import kotlinx.collections.immutable.ImmutableList

/** 3D Story orb strip: "Your story" with brushed champagne-gold "+" bead first, then unseen and seen story orbs. */
@Composable
fun StoryStrip(
    self: AvatarUiModel?,
    stories: ImmutableList<StoryChipUi>,
    onMyStory: () -> Unit,
    onOpenStory: (String) -> Unit,
    modifier: Modifier = Modifier,
    onAllStories: (() -> Unit)? = null,
) {
    val own = stories.firstOrNull { it.isSelf }
    val others = stories.filterNot { it.isSelf }
    LazyRow(
        modifier.testTag(HomeTestTags.STORIES),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "self") {
            val baseAvatar = own?.avatar ?: self ?: AvatarUiModel(id = "self", displayName = "?")
            val selfAvatar = if (baseAvatar.story == StoryRingState.None) {
                baseAvatar.copy(story = StoryRingState.Seen)
            } else {
                baseAvatar
            }
            StoryChip(
                avatar = selfAvatar,
                label = stringResource(R.string.home_your_story),
                showAddBadge = own == null,
                emphasized = false,
                modifier = Modifier.testTag(HomeTestTags.MY_STORY),
            ) {
                if (own != null) onOpenStory(own.authorId) else onMyStory()
            }
        }
        items(others, key = { it.authorId }) { story ->
            StoryChip(
                avatar = story.avatar,
                label = story.name,
                showAddBadge = false,
                emphasized = story.unseen > 0,
                modifier = Modifier.testTag(HomeTestTags.story(story.authorId)),
            ) { onOpenStory(story.authorId) }
        }
        if (onAllStories != null) {
            item(key = "all") { AllStoriesChip(onAllStories) }
        }
    }
}

/** Opens the stories hub: every story, muted authors and the user's own story insights. */
@Composable
private fun AllStoriesChip(onClick: () -> Unit) {
    val colors = AetherTheme.colors
    val label = stringResource(R.string.home_all_stories)
    Column(
        modifier = Modifier
            .width(STORY_ITEM_WIDTH)
            .aetherTactilePress(
                enabled = true,
                spec = StoryOrbTactileSpec,
                causticColor = colors.specularHighlight,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClickLabel = label,
                onClick = onClick,
            )
            .testTag(HomeTestTags.ALL_STORIES),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AetherGlassSurface(
            modifier = Modifier.size(STORY_ORB_SIZE),
            shape = CircleShape,
            tint = colors.surfaceGlass,
            hazeState = null,
            spec = StoryAllGlassSpec,
            border = if (colors.isDark) null else colors.hairline,
        ) {
            Box(Modifier.size(STORY_ORB_SIZE), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.List,
                    contentDescription = null,
                    tint = orbIconTint(colors),
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Text(
            text = label,
            style = AetherTheme.typography.caption,
            color = colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun StoryChip(
    avatar: AvatarUiModel,
    label: String,
    showAddBadge: Boolean,
    emphasized: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val colors = AetherTheme.colors
    Column(
        modifier = modifier
            .width(STORY_ITEM_WIDTH)
            .aetherTactilePress(
                enabled = true,
                spec = StoryOrbTactileSpec,
                causticColor = if (emphasized) colors.causticGlow else colors.specularHighlight,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClickLabel = label,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.size(STORY_ORB_SIZE), contentAlignment = Alignment.Center) {
            AetherAvatar(avatar, size = STORY_ORB_SIZE, contentDescription = label)
            if (showAddBadge) {
                ChampagneAddBead(
                    gold = colors.specularHighlight,
                    bezel = colors.canvas,
                    ink = colors.onAlert,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(1.dp),
                )
            }
        }
        Text(
            text = label,
            style = AetherTheme.typography.caption,
            color = if (emphasized) colors.ink else colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/** Sculpted brushed champagne-gold "+" badge bead nested on the "Your story" orb. */
@Composable
private fun ChampagneAddBead(
    gold: Color,
    bezel: Color,
    ink: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(ADD_BEAD_SIZE)
            .champagneBeadSurface(gold = gold, bezel = bezel),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Add,
            contentDescription = null,
            tint = ink,
            modifier = Modifier.size(13.dp),
        )
    }
}

private fun Modifier.champagneBeadSurface(gold: Color, bezel: Color): Modifier = drawWithCache {
    val outerRadius = (size.minDimension / 2f).coerceAtLeast(1f)
    val beadRadius = (outerRadius - 1.75.dp.toPx()).coerceAtLeast(1f)
    val center = Offset(size.width / 2f, size.height / 2f)
    val highlightFocus = Offset(center.x - beadRadius * 0.28f, center.y - beadRadius * 0.30f)
    val goldBrush = Brush.radialGradient(
        0.0f to lerp(gold, Color.White, 0.38f),
        0.54f to gold,
        1.0f to lerp(gold, BronzeDeep, 0.42f),
        center = highlightFocus,
        radius = beadRadius * 1.45f,
    )
    val rimStroke = Stroke(width = 0.75.dp.toPx())
    val rimColor = lerp(gold, Color.White, 0.42f).copy(alpha = 0.65f)
    onDrawBehind {
        drawCircle(color = bezel, radius = outerRadius, center = center)
        drawCircle(brush = goldBrush, radius = beadRadius, center = center)
        drawCircle(
            color = rimColor,
            radius = (beadRadius - rimStroke.width / 2f).coerceAtLeast(1f),
            center = center,
            style = rimStroke,
        )
    }
}

private val STORY_ITEM_WIDTH = 70.dp
private val STORY_ORB_SIZE = 66.dp
private val ADD_BEAD_SIZE = 22.dp
private val BronzeDeep = Color(0xFF4A381C)

private val StoryAllGlassSpec = GlassSpec(
    blurRadius = 20.dp,
    noiseAlpha = 0.04f,
    highlightAlpha = 0.24f,
    hairlineWidth = 0.8.dp,
)

private val StoryOrbTactileSpec = TactilePressSpec(
    pressedScale = 0.93f,
    maxTiltDegrees = 6.0f,
    rippleMaxRadiusDp = 64f,
    hapticEvent = HapticEvent.StoryOrbSpin,
    sound = TactileSound.SoftChime,
)
