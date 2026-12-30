package com.aether.feature.stories.viewer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Visibility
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.glass.aetherGlassSource
import com.aether.core.designsystem.glass.rememberAetherGlassState
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherColors
import com.aether.feature.stories.R
import com.aether.feature.stories.common.StoryCinemaObsidian
import com.aether.feature.stories.common.StoryGlassElevatedTint
import com.aether.feature.stories.common.StoryGlassTint
import com.aether.feature.stories.common.StoryIvory
import com.aether.feature.stories.common.StoryPillGlassSpec
import com.aether.feature.stories.common.StorySheetGlassSpec
import com.aether.feature.stories.common.StorySheetGrabber
import com.aether.feature.stories.common.StoryTextCard
import com.aether.feature.stories.common.ageLabel
import com.aether.feature.stories.common.storyCinemaColors
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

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

/** Floating 3D smoked-glass quick reactions offered beside the private reply pill. */
val QuickReactions: ImmutableList<String> = persistentListOf("🔥", "❤️", "😍")

@Immutable
private data class ReactionBurst(val id: Long, val emoji: String, val slotIndex: Int)

private const val SWIPE_THRESHOLD_PX = 120f
private const val TAP_ZONE_FRACTION = 3
private const val BURST_DURATION_MS = 920
private const val MAX_ACTIVE_BURSTS = 6
private const val COMPACT_HEADER_MAX_FONT_SCALE = 1.35f
private const val CAMERA_DISTANCE_MULTIPLIER = 12f

private val ProgressTrackGlass = Color(0xFF141820).copy(alpha = 0.36f)
private val ProgressTrackMist = Color.White.copy(alpha = 0.22f)
private val ProgressTrackRim = Color.White.copy(alpha = 0.16f)
private val ProgressFillBrush = Brush.horizontalGradient(
    listOf(Color(0xFFDEC596), Color(0xFFFFF8EB), Color(0xFF6CDAD8)),
)
private val ProgressFillGlow = Color(0xFFE5CFA0).copy(alpha = 0.32f)

private val TopVignetteBrush = Brush.verticalGradient(
    0.0f to Color.Black.copy(alpha = 0.48f),
    0.55f to Color.Black.copy(alpha = 0.18f),
    1.0f to Color.Transparent,
)
private val BottomVignetteBrush = Brush.verticalGradient(
    0.0f to Color.Transparent,
    0.45f to Color.Black.copy(alpha = 0.28f),
    1.0f to Color.Black.copy(alpha = 0.66f),
)

private val ReplyPillTactileSpec = TactilePressSpec(
    pressedScale = 0.975f,
    maxTiltDegrees = 3.2f,
    rippleMaxRadiusDp = 128f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private val ViewersSheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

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
    val haze = rememberAetherGlassState()
    val cinemaColors = storyCinemaColors()
    val eco = AetherTheme.ecoMode
    val reducedMotion = AetherTheme.motion.reducedMotion

    var burstSequence by remember { mutableLongStateOf(0L) }
    var activeBursts by remember { mutableStateOf<ImmutableList<ReactionBurst>>(persistentListOf()) }

    val triggerBurst: (String, Int) -> Unit = { emoji, slotIndex ->
        if (!eco && !reducedMotion) {
            burstSequence += 1L
            val next = ReactionBurst(burstSequence, emoji, slotIndex)
            activeBursts = (activeBursts.takeLast(MAX_ACTIVE_BURSTS - 1) + next).toImmutableList()
        }
    }

    CompositionLocalProvider(LocalAetherHazeState provides haze) {
        Box(modifier.fillMaxSize().background(StoryCinemaObsidian).testTag(StoryViewerTestTags.ROOT)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .aetherGlassSource(haze)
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

            // Subtle editorial top and bottom readability vignettes (zero touch interception).
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(152.dp).background(TopVignetteBrush))
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(216.dp).background(BottomVignetteBrush))

            CompositionLocalProvider(LocalAetherColors provides cinemaColors) {
                if (activeBursts.isNotEmpty()) {
                    ReactionBurstLayer(
                        bursts = activeBursts,
                        onFinished = { id -> activeBursts = activeBursts.filterNot { it.id == id }.toImmutableList() },
                    )
                }
                Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    ProgressBars(state, actions)
                    Spacer(Modifier.height(12.dp))
                    Header(state, actions)
                }
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().imePadding()) {
                    if (state.isOwn) {
                        OwnFooter(state, actions)
                    } else {
                        ReplyFooter(state, actions, onTriggerBurst = triggerBurst)
                    }
                }
            }

            if (state.showingViewers) {
                ViewersPanel(state, actions, Modifier.align(Alignment.BottomCenter))
            }
        }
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
        slide.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize(), fallback = StoryCinemaObsidian) }
        slide.imagePath?.let { path ->
            AsyncImage(
                model = File(path),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        slide.text?.takeIf { it.isNotBlank() }?.let { caption ->
            val captionStyle = AetherTheme.typography.titleSmall.copy(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.60f),
                    offset = Offset(0f, 2f),
                    blurRadius = 10f,
                ),
            )
            Text(
                text = caption,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .padding(start = 20.dp, end = 20.dp, bottom = 92.dp),
                style = captionStyle,
                color = StoryIvory,
            )
        }
        if (slide.isPreview || slide.imagePath == null) {
            AetherGlassSurface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .testTag(StoryViewerTestTags.PREVIEW_BADGE),
                shape = CircleShape,
                tint = StoryGlassElevatedTint,
                spec = StoryPillGlassSpec,
                shadowElevation = 8.dp,
            ) {
                Text(
                    text = stringResource(if (slide.isPreview) R.string.stories_loading_hd else R.string.stories_media_pending),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = AetherTheme.typography.labelSmall,
                    color = StoryIvory,
                )
            }
        }
    }
}

@Composable
private fun ProgressBars(state: StoryViewerUiState, actions: StoryViewerActions) {
    val slide = state.current ?: return
    val eco = AetherTheme.ecoMode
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
    ) {
        state.slides.forEachIndexed { i, _ ->
            val fill = when {
                i < state.index -> 1f
                i == state.index -> progress.value
                else -> 0f
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(3.5.dp)
                    .clip(CircleShape)
                    .background(ProgressTrackGlass)
                    .background(ProgressTrackMist)
                    .border(0.5.dp, ProgressTrackRim, CircleShape)
                    .testTag(StoryViewerTestTags.progress(i)),
            ) {
                if (fill > 0f) {
                    Box(
                        Modifier
                            .fillMaxWidth(fill)
                            .height(3.5.dp)
                            .then(
                                if (!eco) {
                                    Modifier.drawBehind { drawRect(ProgressFillGlow) }
                                } else {
                                    Modifier
                                },
                            )
                            .clip(CircleShape)
                            .background(ProgressFillBrush),
                    )
                }
            }
        }
    }
}

@Composable
private fun Header(state: StoryViewerUiState, actions: StoryViewerActions) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        AuthorGlassPill(
            state = state,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(10.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.isOwn) {
                AetherOrbButton(
                    onClick = actions.onDelete,
                    contentDescription = stringResource(R.string.stories_delete),
                    modifier = Modifier.testTag(StoryViewerTestTags.DELETE),
                    size = 40.dp,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            } else {
                AetherOrbButton(
                    onClick = actions.onReport,
                    contentDescription = stringResource(R.string.stories_report),
                    modifier = Modifier.testTag(StoryViewerTestTags.REPORT),
                    size = 40.dp,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(Icons.Rounded.Flag, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
            AetherOrbButton(
                onClick = actions.onClose,
                contentDescription = stringResource(R.string.stories_close),
                modifier = Modifier.testTag(StoryViewerTestTags.CLOSE),
                size = 40.dp,
                style = OrbStyle.SmokedGlass,
                haptic = HapticEvent.CeramicTap,
            ) {
                Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun AuthorGlassPill(state: StoryViewerUiState, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val compactSingleLine = AetherTheme.typography.fontScale < COMPACT_HEADER_MAX_FONT_SCALE
    AetherGlassSurface(
        modifier = modifier,
        shape = CircleShape,
        tint = StoryGlassTint,
        spec = StoryPillGlassSpec,
        shadowElevation = 10.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 5.dp, end = 14.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AetherAvatar(state.author, size = 34.dp, contentDescription = null)
            Spacer(Modifier.width(10.dp))
            if (compactSingleLine) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = state.author.displayName,
                        modifier = Modifier.weight(1f, fill = false),
                        style = AetherTheme.typography.bodyEmphasis,
                        color = StoryIvory,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    state.current?.let { slide ->
                        Text(
                            text = "•",
                            style = AetherTheme.typography.caption,
                            color = colors.specularHighlight.copy(alpha = 0.85f),
                            maxLines = 1,
                        )
                        Text(
                            text = ageLabel(slide.minutesAgo),
                            style = AetherTheme.typography.caption,
                            color = StoryIvory.copy(alpha = 0.80f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Column {
                    Text(
                        text = state.author.displayName,
                        style = AetherTheme.typography.bodyEmphasis,
                        color = StoryIvory,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    state.current?.let { slide ->
                        Text(
                            text = ageLabel(slide.minutesAgo),
                            style = AetherTheme.typography.caption,
                            color = StoryIvory.copy(alpha = 0.80f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReplyFooter(
    state: StoryViewerUiState,
    actions: StoryViewerActions,
    onTriggerBurst: (String, Int) -> Unit,
) {
    var draft by rememberSaveable(state.authorId) { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.replying) {
            ReplyComposerRow(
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
                AetherGlassSurface(
                    modifier = Modifier.align(Alignment.End),
                    shape = CircleShape,
                    tint = StoryGlassElevatedTint,
                    spec = StoryPillGlassSpec,
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(emoji, fontSize = 14.sp)
                        Text(
                            text = stringResource(R.string.stories_reaction_sent),
                            style = AetherTheme.typography.caption,
                            color = StoryIvory,
                        )
                    }
                }
            }
            ReplyAndReactionsRow(
                sentReaction = state.sentReaction,
                onStartReply = actions.onStartReply,
                onReact = { emoji, idx ->
                    onTriggerBurst(emoji, idx)
                    actions.onReact(emoji)
                },
            )
        }
    }
}

@Composable
private fun ReplyAndReactionsRow(
    sentReaction: String?,
    onStartReply: () -> Unit,
    onReact: (String, Int) -> Unit,
) {
    val colors = AetherTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AetherGlassSurface(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .aetherTactilePress(
                    enabled = true,
                    spec = ReplyPillTactileSpec,
                    causticColor = colors.specularHighlight,
                )
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onStartReply,
                )
                .testTag(StoryViewerTestTags.REPLY_OPEN),
            shape = CircleShape,
            tint = StoryGlassTint,
            spec = StoryPillGlassSpec,
            shadowElevation = 12.dp,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = stringResource(R.string.stories_reply_hint),
                    style = AetherTheme.typography.body,
                    color = StoryIvory.copy(alpha = 0.86f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuickReactions.forEachIndexed { index, emoji ->
                val label = stringResource(R.string.stories_react, emoji)
                AetherOrbButton(
                    onClick = { onReact(emoji, index) },
                    contentDescription = label,
                    modifier = Modifier.testTag(StoryViewerTestTags.reaction(emoji)),
                    size = 44.dp,
                    style = OrbStyle.SmokedGlass,
                    active = sentReaction == emoji,
                    haptic = HapticEvent.ReactionPop,
                ) {
                    Text(emoji, fontSize = 20.sp)
                }
            }
        }
    }
}

@Composable
private fun ReplyComposerRow(
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = AetherTheme.colors
    val hint = stringResource(R.string.stories_reply_hint)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AetherGlassSurface(
            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            shape = CircleShape,
            tint = StoryGlassElevatedTint,
            spec = StoryPillGlassSpec,
            shadowElevation = 12.dp,
            border = colors.specularHighlight.copy(alpha = 0.32f),
        ) {
            BasicTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 12.dp)
                    .semantics { contentDescription = hint }
                    .testTag(StoryViewerTestTags.REPLY_FIELD),
                singleLine = true,
                textStyle = AetherTheme.typography.body.copy(color = StoryIvory),
                cursorBrush = SolidColor(colors.causticGlow),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) {
                            Text(
                                text = hint,
                                style = AetherTheme.typography.body,
                                color = StoryIvory.copy(alpha = 0.56f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
        }
        AetherOrbButton(
            onClick = onSend,
            contentDescription = stringResource(R.string.stories_reply_send),
            modifier = Modifier.testTag(StoryViewerTestTags.REPLY_SEND),
            size = 44.dp,
            style = OrbStyle.TurquoiseCrystal,
            enabled = draft.isNotBlank(),
            haptic = HapticEvent.CrystalSendPop,
        ) {
            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        AetherOrbButton(
            onClick = onCancel,
            contentDescription = stringResource(R.string.stories_reply_cancel),
            size = 44.dp,
            style = OrbStyle.SmokedGlass,
            haptic = HapticEvent.CeramicTap,
        ) {
            Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun ReactionBurstLayer(
    bursts: ImmutableList<ReactionBurst>,
    onFinished: (Long) -> Unit,
) {
    Box(Modifier.fillMaxSize().navigationBarsPadding()) {
        bursts.forEach { burst ->
            key(burst.id) {
                RisingReactionParticleGroup(burst = burst, onFinished = { onFinished(burst.id) })
            }
        }
    }
}

@Composable
private fun RisingReactionParticleGroup(burst: ReactionBurst, onFinished: () -> Unit) {
    val progress = remember { Animatable(0f) }
    val glow = AetherTheme.colors.specularHighlight
    val turquoise = AetherTheme.colors.causticGlow
    val currentOnFinished by rememberUpdatedState(onFinished)

    LaunchedEffect(burst.id) {
        progress.animateTo(1f, tween(BURST_DURATION_MS, easing = FastOutSlowInEasing))
        currentOnFinished()
    }

    val t = progress.value
    val baseEndOffset = (2 - burst.slotIndex).coerceIn(0, 2) * 52f + 16f

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
        // Primary sculpted hero reaction rising along a gentle 3D arc with subtle specular bloom.
        ReactionBurstOrb(
            emoji = burst.emoji,
            progress = t,
            endOffsetDp = baseEndOffset,
            riseHeightDp = 230f,
            swayDp = 18f,
            phaseShift = 0f,
            baseSizeSp = 28f,
            auraColor = glow,
        )
        // Two delicate trailing crystal echoes for physical upward burst depth.
        ReactionBurstOrb(
            emoji = burst.emoji,
            progress = ((t - 0.08f) / 0.92f).coerceIn(0f, 1f),
            endOffsetDp = baseEndOffset + 18f,
            riseHeightDp = 175f,
            swayDp = -14f,
            phaseShift = 1.4f,
            baseSizeSp = 19f,
            auraColor = turquoise,
        )
        ReactionBurstOrb(
            emoji = burst.emoji,
            progress = ((t - 0.16f) / 0.84f).coerceIn(0f, 1f),
            endOffsetDp = (baseEndOffset - 12f).coerceAtLeast(8f),
            riseHeightDp = 140f,
            swayDp = 12f,
            phaseShift = 2.6f,
            baseSizeSp = 15f,
            auraColor = glow,
        )
    }
}

@Composable
private fun ReactionBurstOrb(
    emoji: String,
    progress: Float,
    endOffsetDp: Float,
    riseHeightDp: Float,
    swayDp: Float,
    phaseShift: Float,
    baseSizeSp: Float,
    auraColor: Color,
) {
    if (progress <= 0f || progress >= 1f) return
    val scale = when {
        progress < 0.22f -> 0.55f + (progress / 0.22f) * 0.72f
        progress < 0.55f -> 1.27f - ((progress - 0.22f) / 0.33f) * 0.22f
        else -> 1.05f - ((progress - 0.55f) / 0.45f) * 0.30f
    }
    val alpha = when {
        progress < 0.15f -> progress / 0.15f
        progress < 0.65f -> 1f
        else -> ((1f - progress) / 0.35f).coerceIn(0f, 1f)
    }
    val sway = sin((progress * 2.0 * PI) + phaseShift).toFloat() * swayDp
    val tiltY = sin((progress * 3.0 * PI) + phaseShift).toFloat() * 18f

    Box(
        modifier = Modifier
            .offset(x = (-endOffsetDp + sway).dp, y = (-72f - riseHeightDp * progress).dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                rotationY = tiltY
                cameraDistance = CAMERA_DISTANCE_MULTIPLIER * density
                this.alpha = alpha
            }
            .drawBehind {
                val radius = (size.minDimension * 0.85f).coerceAtLeast(1f)
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to auraColor.copy(alpha = 0.42f * alpha),
                        1.0f to Color.Transparent,
                        center = Offset(size.width * 0.5f, size.height * 0.5f),
                        radius = radius,
                    ),
                    radius = radius,
                )
            }
            .padding(6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(emoji, fontSize = baseSizeSp.sp)
    }
}

@Composable
private fun OwnFooter(state: StoryViewerUiState, actions: StoryViewerActions) {
    val colors = AetherTheme.colors
    val count = state.current?.viewCount ?: 0
    val interactionSource = remember { MutableInteractionSource() }
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), contentAlignment = Alignment.Center) {
        AetherGlassSurface(
            modifier = Modifier
                .aetherTactilePress(
                    enabled = true,
                    spec = ReplyPillTactileSpec,
                    causticColor = colors.specularHighlight,
                )
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = { actions.onShowViewers(true) },
                )
                .testTag(StoryViewerTestTags.VIEWERS),
            shape = CircleShape,
            tint = StoryGlassTint,
            spec = StoryPillGlassSpec,
            shadowElevation = 10.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Visibility,
                    contentDescription = null,
                    tint = colors.specularHighlight,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = pluralStringResource(R.plurals.stories_seen_by, count, count),
                    style = AetherTheme.typography.label,
                    color = StoryIvory,
                )
            }
        }
    }
}

@Composable
private fun ViewersPanel(state: StoryViewerUiState, actions: StoryViewerActions, modifier: Modifier) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 440.dp)
            .testTag(StoryViewerTestTags.VIEWERS_SHEET),
        shape = ViewersSheetShape,
        tint = colors.surfaceGlass,
        spec = StorySheetGlassSpec,
        shadowElevation = 18.dp,
        border = colors.hairline,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            StorySheetGrabber()
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.stories_viewers_title),
                    modifier = Modifier.weight(1f),
                    style = AetherTheme.typography.title,
                    color = colors.ink,
                )
                AetherOrbButton(
                    onClick = { actions.onShowViewers(false) },
                    contentDescription = stringResource(R.string.stories_viewers_close),
                    size = 38.dp,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
            if (state.viewers.isEmpty()) {
                Text(
                    text = stringResource(R.string.stories_viewers_empty),
                    modifier = Modifier.padding(vertical = 16.dp),
                    style = AetherTheme.typography.body,
                    color = colors.inkSecondary,
                )
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.viewers, key = { it.userId }) { row ->
                    AetherCeramicCard(shape = RoundedCornerShape(18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AetherAvatar(row.avatar, size = 40.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(row.name, style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
                                Text(ageLabel(row.minutesAgo), style = AetherTheme.typography.caption, color = colors.inkSecondary)
                            }
                            row.reaction?.let { emoji ->
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(colors.surfaceElevated),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(emoji, style = AetherTheme.typography.title)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
