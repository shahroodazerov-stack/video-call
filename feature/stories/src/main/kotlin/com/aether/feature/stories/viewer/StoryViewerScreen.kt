package com.aether.feature.stories.viewer

import androidx.compose.ui.graphics.Outline
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.DarkStudio
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.OverlayNote
import com.aether.core.designsystem.controls.OverlayPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.sheet.AetherSheet
import com.aether.core.designsystem.sheet.SheetTitle
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherColors
import com.aether.feature.stories.R
import com.aether.feature.stories.common.CardInk
import com.aether.feature.stories.common.StoryTextCard
import com.aether.feature.stories.common.ageLabel
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch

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

/** Reactions offered beside the private reply. */
val QuickReactions: ImmutableList<String> = persistentListOf("🔥", "❤️", "😍")

/**
 * A story fills the screen: press the leading third to go back and the rest to go on (mirrored in RTL), hold to
 * pause, swipe up to answer privately. Pulling it down rolls it up into a bubble that can be let go of. Media show
 * their ThumbHash first, then the micro-preview, then the full picture as the prefetcher lands it.
 */
@Composable
fun StoryViewerScreen(state: StoryViewerUiState, actions: StoryViewerActions, modifier: Modifier = Modifier) {
    val reactions = remember { RisingReactions() }
    val scope = rememberCoroutineScope()
    val pull = remember { Animatable(0f) }
    val back = AetherTheme.motion.swipeSnap<Float>()
    val calm = AetherTheme.motion.reducedMotion
    DarkStudio {
        Box(modifier.fillMaxSize().background(Color.Black).testTag(StoryViewerTestTags.ROOT)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val away = pull.value
                        if (away <= 0f) return@graphicsLayer
                        translationY = away * size.height * FALL
                        scaleX = 1f - away * SHRINK
                        scaleY = scaleX
                        clip = true
                        shape = RollingUp(away)
                    }
                    .testTag(StoryViewerTestTags.SURFACE)
                    .storyTouches(
                        isOwn = state.isOwn,
                        actions = actions,
                        onPull = { pixels, height ->
                            if (!calm) scope.launch { pull.snapTo((pull.value + pixels / (height * PULL_LENGTH)).coerceIn(0f, 1f)) }
                        },
                        onLetGo = { scope.launch { pull.animateTo(0f, back) } },
                    ),
            ) {
                state.current?.let { SlideContent(it) }
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = (pull.value * FILM_RISE).coerceIn(0f, 1f) }
                        .soapBubble(filled = true, flowing = true),
                )
            }
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - (pull.value * CONTROLS_FADE).coerceIn(0f, 1f) }) {
                Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(168.dp).background(TopShade))
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(200.dp).background(BottomShade))
                RisingReactionLayer(reactions)
                Column(
                    Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ProgressTubes(state, actions)
                    Header(state, actions)
                }
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().imePadding()) {
                    if (state.isOwn) OwnFooter(state, actions) else ReplyFooter(state, actions, onLetGo = { if (!calm) reactions.letGo(it) })
                }
            }
        }
    }
    AetherSheet(
        visible = state.showingViewers,
        onDismiss = { actions.onShowViewers(false) },
        modifier = Modifier.testTag(StoryViewerTestTags.VIEWERS_SHEET),
    ) { Viewers(state) }
}

private fun Modifier.storyTouches(
    isOwn: Boolean,
    actions: StoryViewerActions,
    onPull: (pixels: Float, height: Int) -> Unit,
    onLetGo: () -> Unit,
): Modifier = composed {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val currentActions by rememberUpdatedState(actions)
    val currentPull by rememberUpdatedState(onPull)
    val currentLetGo by rememberUpdatedState(onLetGo)
    pointerInput(rtl) {
        detectTapGestures(
            onPress = {
                currentActions.onHold(true)
                tryAwaitRelease()
                currentActions.onHold(false)
            },
            onTap = { offset ->
                val zone = size.width / TAP_ZONE_FRACTION
                val goBack = if (rtl) offset.x > size.width - zone else offset.x < zone
                if (goBack) currentActions.onPrevious() else currentActions.onNext()
            },
        )
    }.pointerInput(isOwn) {
        var total = 0f
        detectVerticalDragGestures(
            onDragStart = { total = 0f },
            onDragCancel = { currentLetGo() },
            onDragEnd = {
                when {
                    total > SWIPE_AWAY.toPx() -> currentActions.onClose()
                    total < -SWIPE_AWAY.toPx() && !isOwn -> currentActions.onStartReply()
                }
                currentLetGo()
            },
        ) { _, drag ->
            total += drag
            currentPull(drag, size.height)
        }
    }
}

/** The outline of a page on its way to becoming a ball: the corners round off while its height falls to its width. */
private class RollingUp(private val away: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val round = smoothstep(away)
        val height = size.height + (size.width - size.height) * round
        val top = (size.height - height) / 2f
        return Outline.Rounded(RoundRect(0f, top, size.width, top + height, CornerRadius(size.width / 2f * round)))
    }

    private fun smoothstep(x: Float): Float = x * x * (3f - 2f * x)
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
        slide.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize(), fallback = Color.Black) }
        slide.imagePath?.let { path ->
            AsyncImage(
                model = File(path),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        slide.text?.takeIf { it.isNotBlank() }?.let { caption ->
            Text(
                text = caption,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .padding(start = 22.dp, end = 22.dp, bottom = 96.dp),
                style = AetherTheme.typography.title,
                color = CardInk,
            )
        }
        if (slide.isPreview || slide.imagePath == null) {
            Column(
                Modifier.align(Alignment.Center).testTag(StoryViewerTestTags.PREVIEW_BADGE),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                BubbleLoader(width = 72.dp)
                OverlayNote(stringResource(if (slide.isPreview) R.string.stories_loading_hd else R.string.stories_media_pending))
            }
        }
    }
}

/** One thin tube per story, filling up with time; the one that is playing is thicker. */
@Composable
private fun ProgressTubes(state: StoryViewerUiState, actions: StoryViewerActions) {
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
    Row(
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        state.slides.forEachIndexed { i, _ ->
            val thickness by animateDpAsState(if (i == state.index) 6.dp else 3.dp, AetherTheme.motion.swipeSnap(), label = "tube")
            Spacer(
                Modifier
                    .weight(1f)
                    .height(6.dp)
                    .drawBehind {
                        val fill = when {
                            i < state.index -> 1f
                            i == state.index -> progress.value
                            else -> 0f
                        }
                        val high = thickness.toPx()
                        val top = (size.height - high) / 2f
                        val round = CornerRadius(high / 2f)
                        drawRoundRect(CardInk.copy(alpha = TUBE), Offset(0f, top), Size(size.width, high), round)
                        val full = size.width * fill
                        if (full > 0f) {
                            val left = if (layoutDirection == LayoutDirection.Rtl) size.width - full else 0f
                            drawRoundRect(CardInk, Offset(left, top), Size(full, high), round)
                        }
                    }
                    .testTag(StoryViewerTestTags.progress(i)),
            )
        }
    }
}

@Composable
private fun Header(state: StoryViewerUiState, actions: StoryViewerActions) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AetherAvatar(state.author, size = 46.dp, contentDescription = null)
        Column(Modifier.weight(1f)) {
            Text(
                text = state.author.displayName,
                style = AetherTheme.typography.bodyEmphasis,
                color = CardInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            state.current?.let { slide ->
                Text(ageLabel(slide.minutesAgo), style = AetherTheme.typography.labelSmall, color = CardInk.copy(alpha = QUIET), maxLines = 1)
            }
        }
        if (state.isOwn) {
            OverlayPebble(
                icon = AetherIcon.Delete,
                label = stringResource(R.string.stories_delete),
                onClick = actions.onDelete,
                size = CONTROL,
                modifier = Modifier.testTag(StoryViewerTestTags.DELETE),
            )
        } else {
            OverlayPebble(
                icon = AetherIcon.Flag,
                label = stringResource(R.string.stories_report),
                onClick = actions.onReport,
                size = CONTROL,
                modifier = Modifier.testTag(StoryViewerTestTags.REPORT),
            )
        }
        OverlayPebble(
            icon = AetherIcon.Close,
            label = stringResource(R.string.stories_close),
            onClick = actions.onClose,
            size = CONTROL,
            modifier = Modifier.testTag(StoryViewerTestTags.CLOSE),
        )
    }
}

@Composable
private fun ReplyFooter(state: StoryViewerUiState, actions: StoryViewerActions, onLetGo: (String) -> Unit) {
    var draft by rememberSaveable(state.authorId) { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.replying) {
            ReplyComposer(
                draft = draft,
                onDraftChange = { draft = it },
                onSend = {
                    actions.onSendReply(draft)
                    draft = ""
                },
                onCancel = actions.onCancelReply,
            )
        } else {
            state.sentReaction?.let { emoji ->
                OverlayNote("$emoji  ${stringResource(R.string.stories_reaction_sent)}", Modifier.align(Alignment.End))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AetherTray(
                    onClick = actions.onStartReply,
                    shape = MatterShape.Capsule,
                    matter = AetherTheme.matter.glass,
                    modifier = Modifier.weight(1f).testTag(StoryViewerTestTags.REPLY_OPEN),
                ) {
                    Text(
                        text = stringResource(R.string.stories_reply_hint),
                        style = AetherTheme.typography.body,
                        color = CardInk.copy(alpha = QUIET),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    )
                }
                QuickReactions.forEachIndexed { index, emoji ->
                    AetherPebble(
                        onClick = {
                            onLetGo(emoji)
                            actions.onReact(emoji)
                        },
                        contentDescription = stringResource(R.string.stories_react, emoji),
                        modifier = Modifier.testTag(StoryViewerTestTags.reaction(emoji)),
                        size = 52.dp,
                        style = if (state.sentReaction == emoji) PebbleStyle.Mine else PebbleStyle.Film,
                        seed = index * 1.9f,
                        haptic = HapticEvent.ReactionPop,
                    ) {
                        Text(emoji, fontSize = 23.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReplyComposer(draft: String, onDraftChange: (String) -> Unit, onSend: () -> Unit, onCancel: () -> Unit) {
    val hint = stringResource(R.string.stories_reply_hint)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AetherTextField(
            value = draft,
            onValueChange = onDraftChange,
            placeholder = hint,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() }),
            modifier = Modifier.weight(1f).semantics { contentDescription = hint }.testTag(StoryViewerTestTags.REPLY_FIELD),
        )
        AetherPebble(
            onClick = onSend,
            contentDescription = stringResource(R.string.stories_reply_send),
            modifier = Modifier.testTag(StoryViewerTestTags.REPLY_SEND),
            size = 52.dp,
            style = PebbleStyle.Mine,
            enabled = draft.isNotBlank(),
            haptic = HapticEvent.PrimaryTap,
        ) {
            Icon(AetherIcon.Send.image, contentDescription = null, modifier = Modifier.size(22.dp))
        }
        OverlayPebble(AetherIcon.Close, stringResource(R.string.stories_reply_cancel), size = CONTROL, onClick = onCancel)
    }
}

@Composable
private fun OwnFooter(state: StoryViewerUiState, actions: StoryViewerActions) {
    val count = state.current?.viewCount ?: 0
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), contentAlignment = Alignment.Center) {
        AetherTray(
            onClick = { actions.onShowViewers(true) },
            shape = MatterShape.Capsule,
            matter = AetherTheme.matter.glass,
            modifier = Modifier.testTag(StoryViewerTestTags.VIEWERS),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(AetherIcon.Eye.image, contentDescription = null, tint = CardInk, modifier = Modifier.size(20.dp))
                Text(
                    text = pluralStringResource(R.plurals.stories_seen_by, count, count),
                    style = AetherTheme.typography.label,
                    color = CardInk,
                )
            }
        }
    }
}

@Composable
private fun Viewers(state: StoryViewerUiState) {
    SheetTitle(stringResource(R.string.stories_viewers_title))
    if (state.viewers.isEmpty()) {
        EmptyState(icon = AetherIcon.Eye.image, title = stringResource(R.string.stories_viewers_empty))
    }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        items(state.viewers, key = { it.userId }) { row ->
            AetherRow(
                title = row.name,
                subtitle = ageLabel(row.minutesAgo),
                leading = { AetherAvatar(row.avatar, size = 46.dp, contentDescription = null) },
                trailing = row.reaction?.let { emoji ->
                    {
                        Box(Modifier.size(42.dp).soapBubble(seed = row.minutesAgo.toFloat()), contentAlignment = Alignment.Center) {
                            Text(emoji, fontSize = 20.sp)
                        }
                    }
                },
            )
        }
    }
}

private val TopShade = Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.5f), 1f to Color.Transparent)
private val BottomShade = Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.6f))
private val CONTROL = 46.dp
private val SWIPE_AWAY = 72.dp
private const val TAP_ZONE_FRACTION = 3
private const val PULL_LENGTH = 0.55f
private const val FALL = 0.12f
private const val SHRINK = 0.48f
private const val FILM_RISE = 1.6f
private const val CONTROLS_FADE = 3.5f
private const val TUBE = 0.3f
private const val QUIET = 0.8f
