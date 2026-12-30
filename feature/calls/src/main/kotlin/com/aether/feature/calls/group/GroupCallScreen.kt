package com.aether.feature.calls.group

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.DataSaverOn
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.PanTool
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.SpatialAudioOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.spatial.AcousticSculptureOrb
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherMeshGradient
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.group.CallInteraction
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.layout.GroupLayoutMode
import com.aether.feature.calls.R
import com.aether.feature.calls.active.CallMeshColors
import com.aether.feature.calls.active.CaptionsOverlay
import com.aether.feature.calls.active.StopSharingPill
import com.aether.feature.calls.active.ToolChip
import com.aether.feature.calls.active.routeGlyph
import com.aether.feature.calls.active.routeLabel
import com.aether.feature.calls.ui.CallColors
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallControlPill
import com.aether.feature.calls.ui.CallDarkMediaScope
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.CallGlyphIcon
import com.aether.feature.calls.ui.CallIdentityPill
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
    const val NEXT_PAGE = "group-next-page"

    fun tile(id: String) = "group-tile-$id"
    fun reaction(emoji: String) = "group-reaction-$emoji"
}

/**
 * Group call screen («آتلیه فیروزه و بلور»):
 * - 100% edge-to-edge active-speaker spotlight backdrop or gold-beveled planner-driven grid.
 * - Quiet floating smoked-glass top pill (`🔒 groupName · count`), horizontal strip of gold-beveled participant
 *   mini-tiles above the dock, floating 3D reaction orbs ([AetherOrbButton]), and smoked-glass hardware dock.
 */
@Composable
fun GroupCallScreen(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    modifier: Modifier = Modifier,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)? = null,
) {
    CallDarkMediaScope {
        GroupCallContent(model = model, actions = actions, modifier = modifier, tileVideo = tileVideo)
    }
}

@Composable
private fun GroupCallContent(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    modifier: Modifier,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)?,
) {
    var reactionsOpen by rememberSaveable { mutableStateOf(false) }
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    val fullScreenSpotlight = model.mode == GroupLayoutMode.SPOTLIGHT && model.tiles.size == 1
    val spotlightTile = if (fullScreenSpotlight) model.tiles.first() else null
    val hasSpotlightVideo = spotlightTile != null && (spotlightTile.cameraOn || spotlightTile.screenShare) && tileVideo != null
    val canAutoHide = hasSpotlightVideo && !reactionsOpen

    LaunchedEffect(canAutoHide) {
        if (!canAutoHide) chromeVisible = true
    }
    LaunchedEffect(chromeVisible, interactionTick, canAutoHide) {
        if (chromeVisible && canAutoHide) {
            delay(GROUP_CHROME_AUTO_HIDE_MS)
            chromeVisible = false
        }
    }

    Box(modifier.fillMaxSize().background(GroupBasaltVoid)) {
        AetherMeshGradient(Modifier.fillMaxSize(), colors = CallMeshColors)
        if (spotlightTile != null) {
            SpotlightBackdropStage(
                tile = spotlightTile,
                actions = actions,
                tileVideo = tileVideo,
                chromeVisible = chromeVisible,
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
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            AnimatedVisibility(
                visible = chromeVisible || !fullScreenSpotlight,
                enter = fadeIn() + slideInVertically { -it / 2 },
                exit = fadeOut() + slideOutVertically { -it / 2 },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            ) {
                GroupTopBar(model)
            }
            if (spotlightTile != null) {
                Spacer(Modifier.weight(1f))
            } else {
                CallSurface(model, actions, tileVideo, Modifier.weight(1f).fillMaxWidth().padding(horizontal = 4.dp))
            }
            if (model.filmstrip.isNotEmpty()) {
                Filmstrip(model, actions, tileVideo)
            }
            if (model.pageCount > 1) Pager(model, actions)
            CaptionsOverlay(model.captions, actions.onInstallCaptionModel, Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
            AnimatedVisibility(
                visible = chromeVisible || !fullScreenSpotlight,
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 },
            ) {
                Column(Modifier.fillMaxWidth()) {
                    if (reactionsOpen) {
                        Spacer(Modifier.height(8.dp))
                        ReactionPicker(
                            onReact = {
                                interactionTick++
                                actions.onReact(it)
                                reactionsOpen = false
                            },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    GroupTools(
                        model = model,
                        actions = actions,
                        onReactions = {
                            interactionTick++
                            reactionsOpen = !reactionsOpen
                        },
                        onInteract = { interactionTick++ },
                    )
                    Spacer(Modifier.height(12.dp))
                    GroupControls(model, actions, onInteract = { interactionTick++ })
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
        FloatingReactions(model, Modifier.align(Alignment.CenterStart).padding(start = 16.dp))
        if (model.screenSharing) {
            StopSharingPill(actions.onStopSharing, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp))
        }
    }
}

@Composable
private fun SpotlightBackdropStage(
    tile: GroupTileUi,
    actions: GroupCallActions,
    tileVideo: (@Composable (GroupTileUi, Modifier) -> Unit)?,
    chromeVisible: Boolean,
    onTapVideo: (() -> Unit)?,
) {
    val density = LocalDensity.current
    val filmstripPx = with(density) { FilmstripTileWidth.roundToPx() }
    val you = stringResource(R.string.group_call_you)
    val name = if (tile.isLocal) you else tile.name
    val pinLabel = stringResource(if (tile.pinned) R.string.group_call_unpin else R.string.group_call_pin, name)
    val description = buildTileDescription(tile, name)
    val canRenderVideo = tile.cameraOn || tile.screenShare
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
                .clickable(onClickLabel = pinLabel) { actions.onTogglePin(tile.id) }
                .semantics(mergeDescendants = true) {
                    contentDescription = description
                    customActions = listOf(CustomAccessibilityAction(pinLabel) { actions.onTogglePin(tile.id); true })
                }
                .testTag(GroupCallTestTags.tile(tile.id)),
            contentAlignment = Alignment.Center,
        ) {
            if (canRenderVideo && tileVideo != null) {
                tileVideo(tile, Modifier.fillMaxSize())
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(bottom = 140.dp),
                ) {
                    AcousticSculptureOrb(
                        audioLevel = tile.glow.coerceAtLeast(0.24f),
                        modifier = Modifier.size(204.dp),
                        turquoiseColor = CallColors.Emerald,
                        goldColor = CallColors.ChampagneGold,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(76.dp)
                                .border(1.dp, CallColors.ChampagneGold.copy(alpha = 0.6f), CircleShape)
                                .padding(2.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            AetherAvatar(
                                AvatarUiModel(id = tile.id, displayName = tile.name),
                                size = 72.dp,
                                contentDescription = null,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = name,
                        style = AetherTheme.typography.titleSmall,
                        color = CallColors.OnMedia,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (chromeVisible) {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(
                            0.0f to Color(0x52000000),
                            0.20f to Color.Transparent,
                            0.64f to Color.Transparent,
                            1.0f to Color(0x99000000),
                        ),
                    ),
                )
            }
        }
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
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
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
    val eco = AetherTheme.ecoMode
    val glow by animateFloatAsState(tile.glow, label = "speaker-glow")
    val you = stringResource(R.string.group_call_you)
    val name = if (tile.isLocal) you else tile.name
    val pinLabel = stringResource(if (tile.pinned) R.string.group_call_unpin else R.string.group_call_pin, name)
    val description = buildTileDescription(tile, name)
    val cornerRadius = if (compact) 18.dp else 20.dp
    val shape = RoundedCornerShape(cornerRadius)
    val bezelBase = lerp(CallColors.ChampagneGold.copy(alpha = 0.68f), CallColors.Emerald, glow.coerceIn(0f, 1f))
    val bezelWidth = if (glow > 0.05f) 1.dp + (1.5.dp * glow) else 1.dp

    Box(
        modifier
            .padding(2.dp)
            .then(
                if (eco) {
                    Modifier
                } else {
                    Modifier.shadow(
                        elevation = if (compact) 12.dp else 8.dp,
                        shape = shape,
                        ambientColor = Color.Black,
                        spotColor = Color.Black,
                    )
                },
            )
            .clip(shape)
            .background(Color(0xA610151D))
            .tileGoldBevel(cornerRadius = cornerRadius, strokeWidth = bezelWidth, bezelColor = bezelBase)
            .clickable(onClickLabel = pinLabel) { onTogglePin(tile.id) }
            .semantics(mergeDescendants = true) {
                contentDescription = description
                customActions = listOf(CustomAccessibilityAction(pinLabel) { onTogglePin(tile.id); true })
            }
            .testTag(GroupCallTestTags.tile(tile.id)),
        contentAlignment = Alignment.Center,
    ) {
        AetherAvatar(
            AvatarUiModel(id = tile.id, displayName = tile.name),
            size = if (compact) 46.dp else 72.dp,
            contentDescription = null,
            modifier = if (compact) Modifier.padding(bottom = 14.dp) else Modifier,
        )
        if ((tile.cameraOn || tile.screenShare) && tileVideo != null) tileVideo(tile, Modifier.fillMaxSize())
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(if (compact) 34.dp else 44.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xB8090C10)))),
        )
        Row(
            Modifier
                .align(if (compact) Alignment.BottomCenter else Alignment.BottomStart)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!tile.micOn) {
                CallGlyphIcon(CallGlyph.Aether(AetherIcon.MicOff), tint = CallColors.ChampagneGold, size = 13.dp)
            }
            Text(
                text = name,
                style = AetherTheme.typography.labelSmall,
                color = CallColors.OnMedia,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (tile.handRaised) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(if (compact) 22.dp else 26.dp)
                    .clip(CircleShape)
                    .background(Color(0xB80E1218))
                    .border(0.75.dp, CallColors.ChampagneGold.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.PanTool,
                    contentDescription = null,
                    tint = CallColors.ChampagneGold,
                    modifier = Modifier.size(if (compact) 13.dp else 16.dp),
                )
            }
        }
    }
}

private fun Modifier.tileGoldBevel(cornerRadius: Dp, strokeWidth: Dp, bezelColor: Color): Modifier = drawWithCache {
    val strokePx = strokeWidth.toPx()
    val half = strokePx / 2f
    val radius = (cornerRadius.toPx() - half).coerceAtLeast(0f)
    val brush = Brush.linearGradient(
        0.0f to bezelColor,
        0.5f to bezelColor.copy(alpha = bezelColor.alpha * 0.55f),
        1.0f to bezelColor.copy(alpha = bezelColor.alpha * 0.90f),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    val stroke = Stroke(width = strokePx)
    onDrawWithContent {
        drawContent()
        drawRoundRect(
            brush = brush,
            topLeft = Offset(half, half),
            size = Size((size.width - strokePx).coerceAtLeast(1f), (size.height - strokePx).coerceAtLeast(1f)),
            cornerRadius = CornerRadius(radius, radius),
            style = stroke,
        )
    }
}

@Composable
private fun buildTileDescription(tile: GroupTileUi, name: String): String = buildString {
    append(if (tile.micOn) name else stringResource(R.string.group_call_muted, name))
    if (tile.handRaised) append(", ").append(stringResource(R.string.group_call_hand_raised, name))
}

@Composable
private fun Pager(model: GroupCallUiModel, actions: GroupCallActions) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { actions.onPage(model.page - 1) }, enabled = model.page > 0) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, stringResource(R.string.group_call_previous_page), tint = CallColors.OnMedia)
        }
        Text(
            stringResource(R.string.group_call_page, model.page + 1, model.pageCount),
            style = AetherTheme.typography.labelSmall,
            color = CallColors.ChampagneGold,
        )
        IconButton(
            onClick = { actions.onPage(model.page + 1) },
            enabled = model.page < model.pageCount - 1,
            modifier = Modifier.testTag(GroupCallTestTags.NEXT_PAGE),
        ) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, stringResource(R.string.group_call_next_page), tint = CallColors.OnMedia)
        }
    }
}

@Composable
private fun ReactionPicker(onReact: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        CallInteraction.ALLOWED.forEach { emoji ->
            AetherOrbButton(
                onClick = { onReact(emoji) },
                contentDescription = emoji,
                size = 48.dp,
                style = OrbStyle.SmokedGlass,
                haptic = HapticEvent.ReactionPop,
                modifier = Modifier.testTag(GroupCallTestTags.reaction(emoji)),
            ) {
                Text(emoji, style = AetherTheme.typography.title)
            }
        }
    }
}

@Composable
private fun FloatingReactions(model: GroupCallUiModel, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        model.reactions.takeLast(MAX_VISIBLE_REACTIONS).forEach { reaction ->
            val label = stringResource(R.string.group_call_reaction_from, reaction.name, reaction.emoji)
            AetherGlassSurface(
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = label },
                shape = CircleShape,
                tint = CallColors.SmokedGlassTint,
                border = CallColors.ChampagneGoldHairline,
                shadowElevation = 10.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(reaction.emoji, style = AetherTheme.typography.title)
                    if (reaction.name.isNotBlank()) {
                        Text(reaction.name, style = AetherTheme.typography.labelSmall, color = CallColors.OnMedia, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupTools(
    model: GroupCallUiModel,
    actions: GroupCallActions,
    onReactions: () -> Unit,
    onInteract: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        val spotlight = model.mode == GroupLayoutMode.SPOTLIGHT
        if (model.canInvite) {
            ToolChip(
                glyph = CallGlyph.Vector(Icons.Rounded.PersonAdd),
                label = stringResource(R.string.call_action_add),
                description = stringResource(R.string.call_add_title),
                active = false,
                onClick = {
                    onInteract()
                    actions.onAddPerson()
                },
                tag = GroupCallTestTags.ADD,
            )
        }
        ToolChip(
            glyph = CallGlyph.Vector(if (spotlight) Icons.AutoMirrored.Rounded.ViewSidebar else Icons.Rounded.GridView),
            label = stringResource(if (spotlight) R.string.group_call_layout_spotlight else R.string.group_call_layout_grid),
            description = stringResource(if (spotlight) R.string.group_call_layout_spotlight else R.string.group_call_layout_grid),
            active = spotlight,
            onClick = {
                onInteract()
                actions.onMode(if (spotlight) GroupLayoutMode.GRID else GroupLayoutMode.SPOTLIGHT)
            },
            tag = GroupCallTestTags.LAYOUT,
        )
        if (model.spatialAvailable) {
            ToolChip(
                glyph = CallGlyph.Vector(Icons.Rounded.SpatialAudioOff),
                label = stringResource(R.string.group_call_spatial),
                description = stringResource(R.string.group_call_spatial_description),
                active = model.spatialAudio,
                onClick = {
                    onInteract()
                    actions.onToggleSpatial()
                },
                tag = GroupCallTestTags.SPATIAL,
            )
        }
        ToolChip(
            glyph = CallGlyph.Vector(Icons.Rounded.ClosedCaption),
            label = stringResource(R.string.call_action_captions),
            description = stringResource(R.string.call_action_captions),
            active = model.captions.enabled,
            onClick = {
                onInteract()
                actions.onToggleCaptions()
            },
            tag = GroupCallTestTags.CAPTIONS,
        )
        ToolChip(
            glyph = CallGlyph.Vector(Icons.Rounded.PanTool),
            label = stringResource(R.string.group_call_hand),
            description = stringResource(R.string.group_call_hand),
            active = model.handRaised,
            onClick = {
                onInteract()
                actions.onToggleHand()
            },
            tag = GroupCallTestTags.HAND,
        )
        ToolChip(
            glyph = CallGlyph.Vector(Icons.Rounded.EmojiEmotions),
            label = stringResource(R.string.group_call_react),
            description = stringResource(R.string.group_call_react),
            active = false,
            onClick = onReactions,
            tag = GroupCallTestTags.REACT,
        )
        ToolChip(
            glyph = CallGlyph.Vector(Icons.Rounded.DataSaverOn),
            label = stringResource(R.string.call_action_saver),
            description = stringResource(R.string.call_saver_description),
            active = model.audioOnlySaver,
            onClick = {
                onInteract()
                actions.onToggleSaver()
            },
            tag = "group-saver",
        )
    }
}

@Composable
private fun GroupControls(model: GroupCallUiModel, actions: GroupCallActions, onInteract: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        CallControlPill {
            CallControlButton(
                glyph = CallGlyph.Aether(if (model.micMuted) AetherIcon.MicOff else AetherIcon.Mic),
                label = stringResource(R.string.call_action_mute),
                checked = model.micMuted,
                onClick = {
                    onInteract()
                    actions.onToggleMic()
                },
                modifier = Modifier.testTag(GroupCallTestTags.MIC),
            )
            GroupRouteButton(model, actions, onInteract)
            if (model.cameraOn) {
                CallControlButton(
                    glyph = CallGlyph.Aether(AetherIcon.FlipCamera),
                    label = stringResource(R.string.call_action_flip_camera),
                    onClick = {
                        onInteract()
                        actions.onFlipCamera()
                    },
                )
            }
            CallControlButton(
                glyph = CallGlyph.Aether(if (model.cameraOn) AetherIcon.VideoOn else AetherIcon.VideoOff),
                label = stringResource(R.string.group_call_camera),
                checked = model.cameraOn,
                enabled = !model.audioOnlySaver,
                onClick = {
                    onInteract()
                    actions.onToggleCamera()
                },
            )
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.ScreenShare),
                label = stringResource(R.string.call_action_share_screen),
                checked = model.screenSharing,
                enabled = model.phase == GroupCallPhase.CONNECTED,
                onClick = {
                    onInteract()
                    if (model.screenSharing) actions.onStopSharing() else actions.onShareScreen()
                },
                modifier = Modifier.testTag(GroupCallTestTags.SHARE),
            )
            CallControlButton(
                glyph = CallGlyph.Aether(AetherIcon.CallDecline),
                label = stringResource(R.string.group_call_leave),
                background = CallColors.HangUp,
                style = OrbStyle.RubyDanger,
                haptic = HapticEvent.CallRubyEnd,
                onClick = actions.onLeave,
                modifier = Modifier.testTag(GroupCallTestTags.LEAVE),
            )
        }
    }
}

/** Speaker on and off; with a headset connected, a menu of every output, as on the 1:1 screen. */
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
    Box {
        CallControlButton(
            glyph = routeGlyph(model.audioRoute ?: AudioRoute.EARPIECE),
            label = stringResource(R.string.call_action_audio_route),
            onClick = {
                onInteract()
                open = true
            },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            routes.forEach { route ->
                DropdownMenuItem(
                    text = { Text(stringResource(routeLabel(route))) },
                    leadingIcon = { CallGlyphIcon(routeGlyph(route), tint = AetherTheme.colors.ink) },
                    onClick = {
                        open = false
                        actions.onSelectRoute(route)
                    },
                )
            }
        }
    }
}

private val GroupBasaltVoid = Color(0xFF090C10)
private val FilmstripTileWidth: Dp = 96.dp
private val FilmstripTileHeight: Dp = 104.dp
private const val MAX_VISIBLE_REACTIONS = 5
private const val GROUP_CHROME_AUTO_HIDE_MS = 4_000L
