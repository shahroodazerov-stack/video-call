package com.aether.feature.home.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.physics.BubblePool
import com.aether.core.designsystem.physics.PoolBubble
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.StoryChipUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * Everyone with a story, afloat. New stories make a big bubble and seen ones a small one, so the size says where to
 * look; the user's own bubble carries a "+" until there is something in it.
 */
@Composable
internal fun StoryPool(
    self: AvatarUiModel?,
    stories: ImmutableList<StoryChipUi>,
    onMyStory: () -> Unit,
    onOpenStory: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val own = stories.firstOrNull { it.isSelf }
    val others = remember(stories) { stories.filterNot { it.isSelf } }
    val people = remember(stories) { others.associateBy { it.authorId } }
    val bubbles = remember(stories) {
        (listOf(PoolBubble(OWN, OWN_WEIGHT)) + others.map { PoolBubble(it.authorId, weightOf(it.unseen)) }).toImmutableList()
    }
    val yourStory = stringResource(R.string.home_your_story)
    BubblePool(
        bubbles = bubbles,
        onClick = { id ->
            when {
                id != OWN -> onOpenStory(id)
                own != null -> onOpenStory(own.authorId)
                else -> onMyStory()
            }
        },
        modifier = modifier.fillMaxWidth().height(if (others.isEmpty()) SMALL_POOL else POOL).testTag(HomeTestTags.STORIES),
        bubbleModifier = { id -> Modifier.testTag(if (id == OWN) HomeTestTags.MY_STORY else HomeTestTags.story(id)) },
    ) { id, diameter, press ->
        val person = people[id]
        val avatar = person?.avatar ?: own?.avatar ?: self ?: AvatarUiModel(id = OWN, displayName = yourStory)
        StoryBubble(
            avatar = avatar,
            label = person?.name ?: yourStory,
            diameter = diameter,
            press = press,
            offersNew = person == null && own == null,
        )
    }
}

/** A person in the pool; the name fits inside once the bubble is large enough to read it. */
@Composable
private fun StoryBubble(avatar: AvatarUiModel, label: String, diameter: Dp, press: PressState, offersNew: Boolean) {
    val ring = if (avatar.story == StoryRingState.CloseFriends) avatar.story else StoryRingState.None
    Box(Modifier.size(diameter)) {
        AetherAvatar(avatar.copy(story = ring, isOnline = false), size = diameter, contentDescription = label, press = press)
        if (offersNew) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size((diameter * 0.32f).coerceIn(22.dp, 34.dp))
                    .matter(AetherTheme.matter.mine, MatterShape.Capsule),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    AetherIcon.Add.image,
                    contentDescription = null,
                    tint = AetherTheme.colors.onOutgoingBubble,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** Each unseen story makes the bubble bigger, up to a point. */
internal fun weightOf(unseen: Int): Float = if (unseen <= 0) SEEN_WEIGHT else (NEW_WEIGHT + unseen * STEP).coerceAtMost(1f)

private const val OWN = "self"
private const val OWN_WEIGHT = 0.5f
private const val SEEN_WEIGHT = 0.12f
private const val NEW_WEIGHT = 0.62f
private const val STEP = 0.12f
private val POOL = 172.dp
private val SMALL_POOL = 124.dp
