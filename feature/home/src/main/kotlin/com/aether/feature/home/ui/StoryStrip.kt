package com.aether.feature.home.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.StoryChipUi
import kotlinx.collections.immutable.ImmutableList

/** Story halo strip: "Your story" first, then authors with unseen stories (gradient halo) before seen ones. */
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
            val avatar = own?.avatar ?: self ?: AvatarUiModel(id = "self", displayName = "?")
            StoryChip(avatar, stringResource(R.string.home_your_story), Modifier.testTag(HomeTestTags.MY_STORY)) {
                if (own != null) onOpenStory(own.authorId) else onMyStory()
            }
        }
        items(others, key = { it.authorId }) { story ->
            StoryChip(story.avatar, story.name, Modifier.testTag(HomeTestTags.story(story.authorId))) { onOpenStory(story.authorId) }
        }
        if (onAllStories != null) {
            item(key = "all") { AllStoriesChip(onAllStories) }
        }
    }
}

/** Opens the stories hub: every story, muted authors and the user's own story insights. */
@Composable
private fun AllStoriesChip(onClick: () -> Unit) {
    val label = stringResource(R.string.home_all_stories)
    Column(
        Modifier.width(68.dp).clickable(role = Role.Button, onClickLabel = label, onClick = onClick).testTag(HomeTestTags.ALL_STORIES),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(64.dp).background(AetherTheme.colors.surfaceElevated, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Filled.List, contentDescription = null, tint = AetherTheme.colors.ink)
        }
        Text(label, style = AetherTheme.typography.caption, color = AetherTheme.colors.inkSecondary, maxLines = 1)
    }
}

@Composable
private fun StoryChip(avatar: AvatarUiModel, label: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.width(68.dp).clickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AetherAvatar(avatar, size = 64.dp, contentDescription = label)
        Text(
            label,
            style = AetherTheme.typography.caption,
            color = AetherTheme.colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
