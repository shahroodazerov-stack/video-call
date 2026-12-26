package com.aether.feature.stories.viewer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.stories.R
import com.aether.feature.stories.common.StoryTextCard
import com.aether.feature.stories.common.ageLabel
import java.io.File
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

object StoryViewerTestTags {
    const val ROOT = "story-viewer"
    const val SURFACE = "story-surface"
    const val REPLY_FIELD = "story-reply-field"
    const val REPLY_OPEN = "story-reply-open"
    const val REPLY_SEND = "story-reply-send"
    const val VIEWERS = "story-viewers"
    const val VIEWERS_SHEET = "story-viewers-sheet"
    const val DELETE = "story-delete"
    const val REPORT = "story-report"
    const val CLOSE = "story-close"
    const val PREVIEW_BADGE = "story-preview-badge"
    fun progress(index: Int) = "story-progress-$index"
    fun reaction(emoji: String) = "story-react-$emoji"
}

/** Quick reactions offered under someone else's story. */
val QuickReactions: ImmutableList<String> = persistentListOf("❤️", "🔥", "😂", "😮", "👏")

private const val SWIPE_THRESHOLD_PX = 120f
private const val TAP_ZONE_FRACTION = 3

/**
 * Full-bleed story viewer (Phase 162): tap the leading third to go back and the rest to advance (mirrored in RTL),
 * hold to pause, swipe down to dismiss, swipe up to reply privately. Media show their ThumbHash instantly, then the
 * micro-preview, then the full image as the prefetcher lands it.
 */
@Composable
fun StoryViewerScreen(state: StoryViewerUiState, actions: StoryViewerActions, modifier: Modifier = Modifier) {
    val slide = state.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val currentActions by rememberUpdatedState(actions)
    Box(modifier.fillMaxSize().background(Color.Black).testTag(StoryViewerTestTags.ROOT)) {
        Box(
            Modifier
                .fillMaxSize()
                .testTag(StoryViewerTestTags.SURFACE)
                .pointerInput(rtl) {
                    detectTapGestures(
                        onPress = {
                            currentActions.onHold(true)
                            tryAwaitRelease()
                            currentActions.onHold(false)
                        },
                        onTap = { offset ->
                            val zone = size.width / TAP_ZONE_FRACTION
                            val back = if (rtl) offset.x > size.width - zone else offset.x < zone
                            if (back) currentActions.onPrevious() else currentActions.onNext()
                        },
                    )
                }
                .pointerInput(state.isOwn) {
                    var total = 0f
                    detectVerticalDragGestures(
                        onDragStart = { total = 0f },
                        onDragEnd = {
                            when {
                                total > SWIPE_THRESHOLD_PX -> currentActions.onClose()
                                total < -SWIPE_THRESHOLD_PX && !state.isOwn -> currentActions.onStartReply()
                            }
                        },
                    ) { _, drag -> total += drag }
                },
        ) {
            if (slide != null) SlideContent(slide)
        }
        Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
            ProgressBars(state, actions)
            Spacer(Modifier.height(10.dp))
            Header(state, actions)
        }
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().imePadding()) {
            if (state.isOwn) OwnFooter(state, actions) else ReplyFooter(state, actions)
        }
        if (state.showingViewers) ViewersPanel(state, actions, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun SlideContent(slide: StorySlideUi) {
    val description = when (slide.kind) {
        SlideKind.TextCard -> stringResource(R.string.stories_text_card, slide.text.orEmpty())
        SlideKind.Image -> stringResource(R.string.stories_photo)
        SlideKind.Video -> stringResource(R.string.stories_video)
    }
    Box(Modifier.fillMaxSize().semantics { contentDescription = description }) {
        if (slide.kind == SlideKind.TextCard) {
            StoryTextCard(slide.text.orEmpty(), slide.style)
            return@Box
        }
        slide.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize(), fallback = Color.DarkGray) }
        slide.imagePath?.let { path ->
            AsyncImage(model = File(path), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
        slide.text?.let { caption ->
            Text(
                caption,
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 120.dp, start = 24.dp, end = 24.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                style = AetherTheme.typography.body,
                color = Color.White,
            )
        }
        if (slide.isPreview || slide.imagePath == null) {
            Text(
                stringResource(if (slide.isPreview) R.string.stories_loading_hd else R.string.stories_media_pending),
                Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag(StoryViewerTestTags.PREVIEW_BADGE),
                style = AetherTheme.typography.labelSmall,
                color = Color.White,
            )
        }
    }
}

@Composable
private fun ProgressBars(state: StoryViewerUiState, actions: StoryViewerActions) {
    val slide = state.current ?: return
    val progress = remember(slide.id) { Animatable(0f) }
    val onNext by rememberUpdatedState(actions.onNext)
    LaunchedEffect(slide.id, state.paused, slide.ready) {
        if (state.paused || !slide.ready) return@LaunchedEffect
        val remaining = ((1f - progress.value) * slide.durationMs).toInt().coerceAtLeast(1)
        progress.animateTo(1f, tween(remaining, easing = LinearEasing))
        onNext()
    }
    val label = stringResource(R.string.stories_progress, state.index + 1, state.slides.size)
    Row(Modifier.fillMaxWidth().semantics { contentDescription = label }, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        state.slides.forEachIndexed { i, _ ->
            val fill = when {
                i < state.index -> 1f
                i == state.index -> progress.value
                else -> 0f
            }
            Box(
                Modifier
                    .weight(1f)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.35f))
                    .testTag(StoryViewerTestTags.progress(i)),
            ) {
                Box(Modifier.fillMaxWidth(fill).height(3.dp).background(Color.White))
            }
        }
    }
}

@Composable
private fun Header(state: StoryViewerUiState, actions: StoryViewerActions) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AetherAvatar(state.author, size = 36.dp)
        Spacer(Modifier.size(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                state.author.displayName,
                style = AetherTheme.typography.bodyEmphasis,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            state.current?.let {
                Text(ageLabel(it.minutesAgo), style = AetherTheme.typography.caption, color = Color.White.copy(alpha = 0.8f))
            }
        }
        if (state.isOwn) {
            IconButton(actions.onDelete, Modifier.testTag(StoryViewerTestTags.DELETE)) {
                Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.stories_delete), tint = Color.White)
            }
        } else {
            IconButton(actions.onReport, Modifier.testTag(StoryViewerTestTags.REPORT)) {
                Icon(Icons.Rounded.Flag, stringResource(R.string.stories_report), tint = Color.White)
            }
        }
        IconButton(actions.onClose, Modifier.testTag(StoryViewerTestTags.CLOSE)) {
            Icon(Icons.Rounded.Close, stringResource(R.string.stories_close), tint = Color.White)
        }
    }
}

@Composable
private fun ReplyFooter(state: StoryViewerUiState, actions: StoryViewerActions) {
    var draft by rememberSaveable(state.authorId) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.replying) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f).testTag(StoryViewerTestTags.REPLY_FIELD),
                    placeholder = { Text(stringResource(R.string.stories_reply_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color.White,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.6f),
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        actions.onSendReply(draft)
                        draft = ""
                    }),
                )
                IconButton(
                    onClick = {
                        actions.onSendReply(draft)
                        draft = ""
                    },
                    enabled = draft.isNotBlank(),
                    modifier = Modifier.testTag(StoryViewerTestTags.REPLY_SEND),
                ) { Icon(Icons.AutoMirrored.Rounded.Send, stringResource(R.string.stories_reply_send), tint = Color.White) }
                IconButton(actions.onCancelReply) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.stories_reply_cancel), tint = Color.White)
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                QuickReactions.forEach { emoji ->
                    val label = stringResource(R.string.stories_react, emoji)
                    Text(
                        emoji,
                        Modifier
                            .clip(CircleShape)
                            .clickable(onClickLabel = label) { actions.onReact(emoji) }
                            .padding(8.dp)
                            .semantics { contentDescription = label }
                            .testTag(StoryViewerTestTags.reaction(emoji)),
                        style = AetherTheme.typography.title,
                    )
                }
                if (state.sentReaction != null) {
                    Text(stringResource(R.string.stories_reaction_sent), style = AetherTheme.typography.caption, color = Color.White)
                }
            }
            Text(
                stringResource(R.string.stories_reply_hint),
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color.White.copy(alpha = 0.16f))
                    .clickable(onClick = actions.onStartReply)
                    .padding(horizontal = 18.dp, vertical = 14.dp)
                    .testTag(StoryViewerTestTags.REPLY_OPEN),
                style = AetherTheme.typography.body,
                color = Color.White,
            )
        }
    }
}

@Composable
private fun OwnFooter(state: StoryViewerUiState, actions: StoryViewerActions) {
    val count = state.current?.viewCount ?: 0
    Row(
        Modifier
            .padding(16.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Color.White.copy(alpha = 0.16f))
            .clickable { actions.onShowViewers(true) }
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag(StoryViewerTestTags.VIEWERS),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Visibility, null, tint = Color.White)
        Spacer(Modifier.size(8.dp))
        Text(pluralStringResource(R.plurals.stories_seen_by, count, count), style = AetherTheme.typography.label, color = Color.White)
    }
}

@Composable
private fun ViewersPanel(state: StoryViewerUiState, actions: StoryViewerActions, modifier: Modifier) {
    val colors = AetherTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp)
            .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
            .background(colors.surfaceElevated)
            .padding(16.dp)
            .testTag(StoryViewerTestTags.VIEWERS_SHEET),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.stories_viewers_title),
                Modifier.weight(1f),
                style = AetherTheme.typography.title,
                color = colors.ink,
            )
            IconButton({ actions.onShowViewers(false) }) {
                Icon(Icons.Rounded.Close, stringResource(R.string.stories_viewers_close), tint = colors.ink)
            }
        }
        if (state.viewers.isEmpty()) {
            Text(stringResource(R.string.stories_viewers_empty), style = AetherTheme.typography.body, color = colors.inkSecondary)
        }
        LazyColumn {
            items(state.viewers, key = { it.userId }) { row ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    AetherAvatar(row.avatar, size = 40.dp)
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(row.name, style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
                        Text(ageLabel(row.minutesAgo), style = AetherTheme.typography.caption, color = colors.inkSecondary)
                    }
                    row.reaction?.let { Text(it, style = AetherTheme.typography.title) }
                }
            }
        }
    }
}
