package com.aether.feature.calls.group

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.PersonBubble
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.DarkStudio
import com.aether.core.designsystem.controls.IconBead
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.PressState
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.group.CallInteraction
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.layout.GroupLayoutMode
import com.aether.feature.calls.R
import com.aether.feature.calls.active.CallTool
import com.aether.feature.calls.active.CallTools
import com.aether.feature.calls.active.CaptionsOverlay
import com.aether.feature.calls.active.MoreButton
import com.aether.feature.calls.active.ScreenShareNotice
import com.aether.feature.calls.active.StopSharingPill
import com.aether.feature.calls.active.VideoShade
import com.aether.feature.calls.active.routeGlyph
import com.aether.feature.calls.active.routeLabel
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallControlRow
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.CallIdentityPill
import com.aether.feature.calls.ui.HangUpButton
import com.aether.feature.calls.ui.LocalOverVideo
import com.aether.feature.calls.ui.rememberLevelMotion
import com.aether.feature.calls.ui.vector
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay

/** User intents of the group call screen. */
@Immutable
data class GroupCallActions(
    val onToggleMic: () -> Unit = {},
    val onToggleCamera: () -> Unit = {},
    val onShareScreen: () -> Unit = {},
    val onStopSharing: () -> Unit = {},
    val onSelectRoute: (AudioRoute) -> Unit = {},
    val onFlipCamera: () -> Unit = {},
    val onLeave: () -> Unit = {},
    val onMode: (GroupLayoutMode) -> Unit = {},
    val onTogglePin: (String) -> Unit = {},
    val onPage: (Int) -> Unit = {},
    val onToggleSpatial: () -> Unit = {},
    val onToggleHand: () -> Unit = {},
    val onReact: (String) -> Unit = {},
    val onToggleCaptions: () -> Unit = {},
    val onInstallCaptionModel: () -> Unit = {},
    val onToggleSaver: () -> Unit = {},
    val onAddPerson: () -> Unit = {},
    /** Reports the call surface size and the filmstrip tile size (px) to the layout planner. */
    val onSurfaceSize: (width: Int, height: Int, filmstripTile: Int) -> Unit = { _, _, _ -> },
)

object GroupCallTestTags {
    const val SURFACE = "group-surface"
    const val FILMSTRIP = "group-filmstrip"
    const val LAYOUT = "group-layout"
    const val SPATIAL = "group-spatial"
    const val HAND = "group-hand"
    const val REACT = "group-react"
    const val CAPTIONS = "group-captions"
    const val MIC = "group-mic"
    const val LEAVE = "group-leave"
    const val SHARE = "group-share"
    const val ADD = "group-add"
    const val MORE = "group-more"
    const val SAVER = "group-saver"
    const val NEXT_PAGE = "group-next-page"

    fun tile(id: String) = "group-tile-$id"
    fun reaction(emoji: String) = "group-reaction-$emoji"
}

/**
 * A call with several people. Everyone without a camera is a bubble adrift in the room that swells and shakes while
 * they speak; a camera or a shared screen becomes a window. Pressing someone pins them.
 */
@Composable
fun GroupCallScreen(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    modifier: Modifier = Modifier,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)? = null,
    inPip: Boolean = false,
) {
    DarkStudio {
        GroupCallContent(model = model, actions = actions, modifier = modifier, tileVideo = tileVideo, inPip = inPip)
    }
}

@Composable
private fun GroupCallContent(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    modifier: Modifier,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)?,
    inPip: Boolean,
) {
    // The floating window is too small for anything but the people.
    if (inPip) {
        CallSurface(model, actions, tileVideo, modifier.fillMaxSize().background(Color.Black))
        return
    }
    var reactionsOpen by rememberSaveable { mutableStateOf(false) }
    var toolsOpen by rememberSaveable { mutableStateOf(false) }
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    val fullScreenSpotlight = model.mode == GroupLayoutMode.SPOTLIGHT && model.tiles.size == 1
    val spotlightTile = if (fullScreenSpotlight) model.tiles.first() else null
    val hasSpotlightVideo = spotlightTile != null && (spotlightTile.cameraOn || spotlightTile.screenShare) && tileVideo != null
    val canAutoHide = hasSpotlightVideo && !reactionsOpen && !toolsOpen

    LaunchedEffect(canAutoHide) {
        if (!canAutoHide) chromeVisible = true
    }
    LaunchedEffect(chromeVisible, interactionTick, canAutoHide) {
        if (chromeVisible && canAutoHide) {
            delay(GROUP_CHROME_AUTO_HIDE_MS)
            chromeVisible = false
        }
    }

    val chrome = chromeVisible || !fullScreenSpotlight
    CompositionLocalProvider(LocalOverVideo provides hasSpotlightVideo) {
        Box(modifier.fillMaxSize().background(AetherTheme.colors.canvas)) {
            if (spotlightTile != null) {
                SpotlightStage(
                    tile = spotlightTile,
                    actions = actions,
                    tileVideo = tileVideo,
                    shaded = chromeVisible,
                    onTapVideo = if (hasSpotlightVideo) {
                        {
                            chromeVisible = !chromeVisible
                            interactionTick++
                        }
                    } else {
                        null
                    },
                )
            }
            Column(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AnimatedVisibility(
                    visible = chrome,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 },
                ) {
                    GroupTopBar(model)
                }
                if (spotlightTile != null) {
                    Spacer(Modifier.weight(1f))
                } else {
                    CallSurface(model, actions, tileVideo, Modifier.weight(1f).fillMaxWidth().padding(horizontal = 6.dp))
                }
                if (model.filmstrip.isNotEmpty()) {
                    Filmstrip(model, actions, tileVideo)
                }
                if (model.pageCount > 1) Pager(model, actions)
                CaptionsOverlay(model.captions, actions.onInstallCaptionModel, Modifier.padding(top = 8.dp))
                AnimatedVisibility(
                    visible = chrome,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                ) {
                    BottomChrome(
                        model = model,
                        actions = actions,
                        reactionsOpen = reactionsOpen,
                        toolsOpen = toolsOpen,
                        onReactionsOpen = { reactionsOpen = it },
                        onToolsOpen = { toolsOpen = it },
                        onInteract = { interactionTick++ },
                    )
                }
            }
            FloatingReactions(model, Modifier.align(Alignment.CenterStart).padding(start = 18.dp))
            if (model.screenSharing) {
                StopSharingPill(actions.onStopSharing, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 68.dp))
            }
            model.screenShareProblem?.let {
                ScreenShareNotice(it, model.title, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 68.dp))
            }
        }
    }
}

/** Everything a thumb reaches for: reactions, the tray of tools, the controls and the way out. */
@Composable
private fun BottomChrome(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    reactionsOpen: Boolean,
    toolsOpen: Boolean,
    onReactionsOpen: (Boolean) -> Unit,
    onToolsOpen: (Boolean) -> Unit,
    onInteract: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(14.dp))
        if (reactionsOpen) {
            ReactionPicker(
                onReact = {
                    onInteract()
                    actions.onReact(it)
                    onReactionsOpen(false)
                },
            )
            Spacer(Modifier.height(16.dp))
        }
        AnimatedVisibility(
            visible = toolsOpen,
            enter = fadeIn(AetherTheme.motion.fade()) + expandVertically(AetherTheme.motion.sheetDetent()),
            exit = fadeOut(AetherTheme.motion.fade()) + shrinkVertically(AetherTheme.motion.sheetDetent()),
        ) {
            Box(Modifier.padding(bottom = 18.dp)) {
                GroupTools(
                    model = model,
                    actions = actions,
                    onReactions = {
                        onInteract()
                        onReactionsOpen(true)
                        onToolsOpen(false)
                    },
                    onInteract = onInteract,
                )
            }
        }
        GroupControls(
            model,
            actions,
            toolsOpen,
            onTools = {
                onInteract()
                onToolsOpen(!toolsOpen)
                onReactionsOpen(false)
            },
            onInteract = onInteract,
        )
        Spacer(Modifier.height(20.dp))
        HangUpButton(
            label = stringResource(R.string.group_call_leave),
            onClick = actions.onLeave,
            modifier = Modifier.testTag(GroupCallTestTags.LEAVE),
        )
        Spacer(Modifier.height(22.dp))
    }
}

/** One person has the whole screen. */
@Composable
private fun SpotlightStage(
    tile: GroupTileUi,
    actions: GroupCallActions,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)?,
    shaded: Boolean,
    onTapVideo: (() -> Unit)?,
) {
    val filmstripPx = with(LocalDensity.current) { FilmstripTileWidth.roundToPx() }
    val name = if (tile.isLocal) stringResource(R.string.group_call_you) else tile.name
    val pinLabel = stringResource(if (tile.pinned) R.string.group_call_unpin else R.string.group_call_pin, name)
    val description = buildTileDescription(tile, name)
    val showsVideo = (tile.cameraOn || tile.screenShare) && tileVideo != null
    val tapMod = if (onTapVideo != null) {
        Modifier.pointerInput(onTapVideo) { detectTapGestures { onTapVideo() } }
    } else {
        Modifier
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { actions.onSurfaceSize(it.width, it.height, filmstripPx) }
            .testTag(GroupCallTestTags.SURFACE)
            .then(tapMod),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = pinLabel,
                ) { actions.onTogglePin(tile.id) }
                .semantics(mergeDescendants = true) {
                    contentDescription = description
                    customActions = listOf(CustomAccessibilityAction(pinLabel) { actions.onTogglePin(tile.id); true })
                }
                .testTag(GroupCallTestTags.tile(tile.id)),
            contentAlignment = Alignment.Center,
        ) {
            if (showsVideo) {
                tileVideo?.invoke(tile, Modifier.fillMaxSize())
                if (shaded) Box(Modifier.fillMaxSize().background(VideoShade))
            } else {
                Column(
                    Modifier.padding(bottom = 180.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    val loud = rememberLoudness(tile.glow)
                    val motion = rememberLevelMotion(loud)
                    Box(contentAlignment = Alignment.Center) {
                        BubbleSatellites(around = SPOTLIGHT_BUBBLE)
                        PersonBubble(AvatarUiModel(id = tile.id, displayName = tile.name), size = SPOTLIGHT_BUBBLE, motion = motion)
                    }
                    PersonName(tile, name, AetherTheme.typography.title)
                }
            }
        }
    }
}

/** Follows a speaker's loudness with some give, so a bubble swells and settles instead of jumping. */
@Composable
private fun rememberLoudness(glow: Float): State<Float> =
    animateFloatAsState(glow.coerceIn(0f, 1f), AetherTheme.motion.swipeSnap(), label = "loudness")

@Composable
private fun PersonName(tile: GroupTileUi, name: String, style: TextStyle, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (!tile.micOn) {
            Icon(AetherIcon.MicOff.image, contentDescription = null, tint = colors.inkSecondary, modifier = Modifier.size(15.dp))
        }
        Text(
            text = name,
            style = style,
            color = if (tile.micOn) colors.ink else colors.inkSecondary,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GroupTopBar(model: GroupCallUiModel) {
    val title = model.title.ifEmpty { stringResource(R.string.group_call_title) }
    val status = when (model.phase) {
        GroupCallPhase.CONNECTING -> stringResource(R.string.group_call_connecting)
        GroupCallPhase.RECONNECTING -> stringResource(R.string.group_call_reconnecting)
        GroupCallPhase.ENDED -> stringResource(if (model.failed) R.string.group_call_failed else R.string.group_call_ended)
        GroupCallPhase.CONNECTED -> model.presenter?.let { stringResource(R.string.group_call_presenting, it) }
            ?: stringResource(R.string.group_call_member_count, model.participantCount)
    }
    Box(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp), contentAlignment = Alignment.Center) {
        CallIdentityPill(title = title, subtitle = status)
    }
}

@Composable
private fun CallSurface(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)?,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    val filmstripPx = with(density) { FilmstripTileWidth.roundToPx() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(
        modifier
            .clipToBounds()
            .onSizeChanged { actions.onSurfaceSize(it.width, it.height, filmstripPx) }
            .testTag(GroupCallTestTags.SURFACE),
        contentAlignment = AbsoluteAlignment.TopLeft,
    ) {
        val surfaceWidth = constraints.maxWidth
        model.tiles.forEach { tile ->
            val x = if (rtl) surfaceWidth - tile.x - tile.width else tile.x
            ParticipantTile(
                tile = tile,
                onTogglePin = actions.onTogglePin,
                tileVideo = tileVideo,
                modifier = Modifier
                    .absoluteOffset { IntOffset(x, tile.y) }
                    .size(with(density) { tile.width.toDp() }, with(density) { tile.height.toDp() }),
            )
        }
    }
}

@Composable
private fun Filmstrip(model: GroupCallUiModel, actions: GroupCallActions, tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)?) {
    LazyRow(
        Modifier.fillMaxWidth().padding(top = 8.dp).testTag(GroupCallTestTags.FILMSTRIP),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        items(model.filmstrip, key = { it.id }) { tile ->
            ParticipantTile(
                tile = tile,
                onTogglePin = actions.onTogglePin,
                tileVideo = tileVideo,
                modifier = Modifier.size(width = FilmstripTileWidth, height = FilmstripTileHeight),
                compact = true,
            )
        }
    }
}

@Composable
private fun ParticipantTile(
    tile: GroupTileUi,
    onTogglePin: (String) -> Unit,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val loud = rememberLoudness(tile.glow)
    val name = if (tile.isLocal) stringResource(R.string.group_call_you) else tile.name
    val pinLabel = stringResource(if (tile.pinned) R.string.group_call_unpin else R.string.group_call_pin, name)
    val description = buildTileDescription(tile, name)
    val press = rememberPress()
    Box(
        modifier
            .padding(3.dp)
            .squish(press, give = Give.Soft)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = pinLabel,
            ) { onTogglePin(tile.id) }
            .semantics(mergeDescendants = true) {
                contentDescription = description
                customActions = listOf(CustomAccessibilityAction(pinLabel) { onTogglePin(tile.id); true })
            }
            .testTag(GroupCallTestTags.tile(tile.id)),
        contentAlignment = Alignment.Center,
    ) {
        if ((tile.cameraOn || tile.screenShare) && tileVideo != null) {
            WindowTile(tile, name, loud, compact, tileVideo)
        } else {
            BubbleTile(tile, name, loud, press, compact)
        }
    }
}

/** Someone with a camera: a window with rounded corners, and a white frame while they speak. */
@Composable
private fun WindowTile(
    tile: GroupTileUi,
    name: String,
    loud: State<Float>,
    compact: Boolean,
    tileVideo: @Composable (GroupTileUi, Modifier) -> Unit,
) {
    val corner = if (compact) 20.dp else 28.dp
    val frame = AetherTheme.colors.ink
    Box(
        Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(corner))
            .background(AetherTheme.colors.surfaceElevated)
            .drawWithContent {
                drawContent()
                val width = 3.dp.toPx() * loud.value.coerceIn(0f, 1f)
                if (width < 0.5f) return@drawWithContent
                val radius = CornerRadius(corner.toPx() - width / 2)
                drawRoundRect(frame, Offset(width / 2, width / 2), Size(size.width - width, size.height - width), radius, Stroke(width))
            },
    ) {
        tileVideo(tile, Modifier.fillMaxSize())
        AetherTray(
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
            shape = MatterShape.Capsule,
            matter = AetherTheme.matter.glass,
        ) {
            PersonName(tile, name, AetherTheme.typography.labelSmall, Modifier.padding(horizontal = 11.dp, vertical = 5.dp))
        }
        if (tile.handRaised) RaisedHand(Modifier.align(Alignment.TopEnd).padding(8.dp))
    }
}

/** Someone without a camera: their bubble, adrift, swelling and shaking while they speak. */
@Composable
private fun BubbleTile(tile: GroupTileUi, name: String, loud: State<Float>, press: PressState, compact: Boolean) {
    val light = rememberStudioLight()
    val phase = remember(tile.id) { tile.id.hashCode() % PHASES * 0.7f }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val label = if (compact) 22.dp else 34.dp
        val diameter = minOf(maxWidth * 0.72f, (maxHeight - label) * 0.84f).coerceIn(36.dp, 176.dp)
        Column(
            Modifier.graphicsLayer {
                translationX = sin(light.time * DRIFT_SPEED + phase) * DRIFT.toPx()
                translationY = cos(light.time * DRIFT_SPEED * 0.8f + phase * 1.6f) * DRIFT.toPx()
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 10.dp),
        ) {
            Box {
                AetherAvatar(
                    AvatarUiModel(id = tile.id, displayName = tile.name),
                    size = diameter,
                    contentDescription = null,
                    press = press,
                    motion = rememberLevelMotion(loud),
                    modifier = Modifier.graphicsLayer {
                        scaleX = 1f + SWELL * loud.value
                        scaleY = scaleX
                    },
                )
                if (tile.handRaised) RaisedHand(Modifier.align(Alignment.TopEnd))
            }
            PersonName(tile, name, if (compact) AetherTheme.typography.labelSmall else AetherTheme.typography.label)
        }
    }
}

@Composable
private fun RaisedHand(modifier: Modifier = Modifier) {
    Box(
        modifier.riseIn().size(34.dp).matter(AetherTheme.matter.mine, MatterShape.Bead),
        contentAlignment = Alignment.Center,
    ) {
        Icon(AetherIcon.Hand.image, contentDescription = null, tint = AetherTheme.colors.onOutgoingBubble, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun buildTileDescription(tile: GroupTileUi, name: String): String = buildString {
    append(if (tile.micOn) name else stringResource(R.string.group_call_muted, name))
    if (tile.handRaised) append(", ").append(stringResource(R.string.group_call_hand_raised, name))
}

@Composable
private fun Pager(model: GroupCallUiModel, actions: GroupCallActions) {
    Row(
        Modifier.padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AetherPebble(
            onClick = { actions.onPage(model.page - 1) },
            contentDescription = stringResource(R.string.group_call_previous_page),
            size = 44.dp,
            enabled = model.page > 0,
        ) { Icon(AetherIcon.Back.image, contentDescription = null, modifier = Modifier.size(20.dp)) }
        Text(
            stringResource(R.string.group_call_page, model.page + 1, model.pageCount),
            style = AetherTheme.typography.label,
            color = AetherTheme.colors.inkSecondary,
        )
        AetherPebble(
            onClick = { actions.onPage(model.page + 1) },
            contentDescription = stringResource(R.string.group_call_next_page),
            size = 44.dp,
            enabled = model.page < model.pageCount - 1,
            modifier = Modifier.testTag(GroupCallTestTags.NEXT_PAGE),
        ) { Icon(AetherIcon.Next.image, contentDescription = null, modifier = Modifier.size(20.dp)) }
    }
}

/** Emoji waiting in their bubbles. Picking one sends it floating through everybody's room. */
@Composable
private fun ReactionPicker(onReact: (String) -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CallInteraction.ALLOWED.forEachIndexed { index, emoji ->
            AetherPebble(
                onClick = { onReact(emoji) },
                contentDescription = emoji,
                size = 52.dp,
                style = PebbleStyle.Film,
                haptic = HapticEvent.ReactionPop,
                seed = index * 1.4f,
                modifier = Modifier.riseIn().testTag(GroupCallTestTags.reaction(emoji)),
            ) {
                Text(emoji, style = AetherTheme.typography.title)
            }
        }
    }
}

@Composable
private fun FloatingReactions(model: GroupCallUiModel, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        model.reactions.takeLast(MAX_VISIBLE_REACTIONS).forEach { reaction ->
            key(reaction.id) { FloatingReaction(reaction) }
        }
    }
}

@Composable
private fun FloatingReaction(reaction: ReactionUi) {
    val label = stringResource(R.string.group_call_reaction_from, reaction.name, reaction.emoji)
    val light = rememberStudioLight()
    val phase = remember(reaction) { reaction.name.length * 1.1f }
    Column(
        Modifier
            .graphicsLayer { translationX = sin(light.time * 1.4f + phase) * DRIFT.toPx() }
            .riseIn()
            .semantics(mergeDescendants = true) { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(Modifier.size(58.dp).soapBubble(flowing = true, hero = false, seed = phase), contentAlignment = Alignment.Center) {
            Text(reaction.emoji, style = AetherTheme.typography.headline)
        }
        if (reaction.name.isNotBlank()) {
            Text(reaction.name, style = AetherTheme.typography.labelSmall, color = AetherTheme.colors.ink, maxLines = 1)
        }
    }
}

@Composable
private fun GroupTools(model: GroupCallUiModel, actions: GroupCallActions, onReactions: () -> Unit, onInteract: () -> Unit) {
    fun then(action: () -> Unit): () -> Unit = {
        onInteract()
        action()
    }
    val spotlight = model.mode == GroupLayoutMode.SPOTLIGHT
    CallTools {
        CallTool(AetherIcon.Smile, stringResource(R.string.group_call_react), onReactions, GroupCallTestTags.REACT)
        CallTool(
            icon = AetherIcon.Hand,
            label = stringResource(R.string.group_call_hand),
            active = model.handRaised,
            onClick = then(actions.onToggleHand),
            tag = GroupCallTestTags.HAND,
        )
        CallTool(
            icon = AetherIcon.ScreenShare,
            label = stringResource(R.string.call_action_share_screen),
            active = model.screenSharing,
            enabled = model.phase == GroupCallPhase.CONNECTED,
            onClick = then { if (model.screenSharing) actions.onStopSharing() else actions.onShareScreen() },
            tag = GroupCallTestTags.SHARE,
        )
        CallTool(
            icon = if (spotlight) AetherIcon.Person else AetherIcon.Grid,
            label = stringResource(if (spotlight) R.string.group_call_layout_spotlight else R.string.group_call_layout_grid),
            active = spotlight,
            onClick = then { actions.onMode(if (spotlight) GroupLayoutMode.GRID else GroupLayoutMode.SPOTLIGHT) },
            tag = GroupCallTestTags.LAYOUT,
        )
        CallTool(
            icon = AetherIcon.Caption,
            label = stringResource(R.string.call_action_captions),
            active = model.captions.enabled,
            onClick = then(actions.onToggleCaptions),
            tag = GroupCallTestTags.CAPTIONS,
        )
        CallTool(
            icon = AetherIcon.Drop,
            label = stringResource(R.string.call_action_saver),
            description = stringResource(R.string.call_saver_description),
            active = model.audioOnlySaver,
            onClick = then(actions.onToggleSaver),
            tag = GroupCallTestTags.SAVER,
        )
        if (model.canInvite) {
            CallTool(
                icon = AetherIcon.PersonAdd,
                label = stringResource(R.string.call_action_add),
                description = stringResource(R.string.call_add_title),
                onClick = then(actions.onAddPerson),
                tag = GroupCallTestTags.ADD,
            )
        }
        if (model.spatialAvailable) {
            CallTool(
                icon = AetherIcon.Headphones,
                label = stringResource(R.string.group_call_spatial),
                description = stringResource(R.string.group_call_spatial_description),
                active = model.spatialAudio,
                onClick = then(actions.onToggleSpatial),
                tag = GroupCallTestTags.SPATIAL,
            )
        }
    }
}

@Composable
private fun GroupControls(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    toolsOpen: Boolean,
    onTools: () -> Unit,
    onInteract: () -> Unit,
) {
    fun then(action: () -> Unit): () -> Unit = {
        onInteract()
        action()
    }
    CallControlRow {
        GroupRouteButton(model, actions, onInteract)
        CallControlButton(
            glyph = CallGlyph.Aether(if (model.cameraOn) AetherIcon.VideoOn else AetherIcon.VideoOff),
            label = stringResource(R.string.group_call_camera),
            checked = model.cameraOn,
            enabled = !model.audioOnlySaver,
            onClick = then(actions.onToggleCamera),
        )
        if (model.cameraOn) {
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.FlipCamera),
                label = stringResource(R.string.call_action_flip_camera),
                onClick = then(actions.onFlipCamera),
            )
        }
        CallControlButton(
            glyph = CallGlyph.Aether(if (model.micMuted) AetherIcon.MicOff else AetherIcon.Mic),
            label = stringResource(R.string.call_action_mute),
            checked = model.micMuted,
            onClick = then(actions.onToggleMic),
            modifier = Modifier.testTag(GroupCallTestTags.MIC),
        )
        MoreButton(toolsOpen, onTools, enabled = true, Modifier.testTag(GroupCallTestTags.MORE))
    }
}

/** Speaker on and off; with a headset connected, the choice of every output, as on the 1:1 screen. */
@Composable
private fun GroupRouteButton(model: GroupCallUiModel, actions: GroupCallActions, onInteract: () -> Unit) {
    val routes = model.audioRoutes
    if (routes.isEmpty()) return
    if (routes.none { it == AudioRoute.BLUETOOTH || it == AudioRoute.WIRED_HEADSET }) {
        val speaker = model.audioRoute == AudioRoute.SPEAKER
        CallControlButton(
            glyph = CallGlyph.Aether(AetherIcon.Speaker),
            label = stringResource(R.string.call_action_speaker),
            checked = speaker,
            onClick = {
                onInteract()
                actions.onSelectRoute(if (speaker) AudioRoute.EARPIECE else AudioRoute.SPEAKER)
            },
        )
        return
    }
    var open by remember { mutableStateOf(false) }
    CallControlButton(
        glyph = routeGlyph(model.audioRoute ?: AudioRoute.EARPIECE),
        label = stringResource(R.string.call_action_audio_route),
        onClick = {
            onInteract()
            open = true
        },
    )
    if (open) {
        AetherDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.call_route_title)) },
            text = {
                Column {
                    routes.forEach { route ->
                        AetherRow(
                            title = stringResource(routeLabel(route)),
                            leading = { IconBead(routeGlyph(route).vector) },
                            trailing = { SelectionBead(route == model.audioRoute) },
                            checked = route == model.audioRoute,
                            role = Role.RadioButton,
                            onClick = {
                                open = false
                                actions.onSelectRoute(route)
                            },
                        )
                    }
                }
            },
            confirmButton = { AetherTextButton(onClick = { open = false }) { Text(stringResource(R.string.call_cancel)) } },
        )
    }
}

private val SPOTLIGHT_BUBBLE = 270.dp
private val DRIFT = 4.dp
private const val DRIFT_SPEED = 0.6f
private const val PHASES = 9
private const val SWELL = 0.09f
private val FilmstripTileWidth: Dp = 96.dp
private val FilmstripTileHeight: Dp = 112.dp
private const val MAX_VISIBLE_REACTIONS = 5
private const val GROUP_CHROME_AUTO_HIDE_MS = 4_000L
