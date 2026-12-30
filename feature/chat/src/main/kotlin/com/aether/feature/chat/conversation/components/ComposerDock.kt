package com.aether.feature.chat.conversation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbMaterialTokens
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.controls.OrbStyleMath
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHighContrast
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.scaffold.LocalImeAnimationState
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightMath
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ComposerUi
import com.aether.feature.chat.conversation.MentionUi
import kotlinx.collections.immutable.ImmutableList

private val DockGlassSpec = GlassSpec(
    blurRadius = 26.dp,
    highlightAlpha = 0.28f,
    hairlineWidth = 0.85.dp,
)

private val BannerGlassSpec = GlassSpec(
    blurRadius = 24.dp,
    highlightAlpha = 0.24f,
    hairlineWidth = 0.8.dp,
)

private val ChipTactileSpec = TactilePressSpec(
    pressedScale = 0.95f,
    maxTiltDegrees = 3.5f,
    rippleMaxRadiusDp = 72f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

private val DismissTactileSpec = TactilePressSpec(
    pressedScale = 0.90f,
    maxTiltDegrees = 4.5f,
    rippleMaxRadiusDp = 42f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/** What the trailing button records when the field is empty (tap the button long to switch, like mainstream apps). */
enum class RecordMode { VOICE, VIDEO_CIRCLE }

/** What the dock shows under the input row. */
enum class ComposerDrawer { NONE, EMOJI }

/** Composer callbacks. */
class ComposerCallbacks(
    val onTextChange: (String) -> Unit,
    val onSend: () -> Unit,
    val onSendOptions: () -> Unit,
    val onCancelReply: () -> Unit,
    val onCancelEdit: () -> Unit,
    val onAttach: () -> Unit,
    val onRecord: (RecordMode) -> Unit,
    val onToggleRecordMode: () -> Unit,
    val onOpenScheduled: () -> Unit,
    val onToggleDrawer: () -> Unit,
    val onDismissLink: () -> Unit = {},
    val onMention: (MentionUi) -> Unit = {},
)

/**
 * Levitating smoked-crystal composer dock: seamlessly docked reply/edit & link smoked-crystal banners,
 * rounded smoked-glass capsule with subtle champagne-gold focus rim, tactile smoked-glass emoji & attach orbs,
 * and a 3D sculpted Brushed-Gold Send / Smoked-Glass Voice-Video orb with long-press power options.
 */
@Composable
fun ComposerDock(
    state: ComposerUi,
    recordMode: RecordMode,
    drawer: ComposerDrawer,
    replyAuthor: String?,
    callbacks: ComposerCallbacks,
    modifier: Modifier = Modifier,
    showAttach: Boolean = true,
    showRecorder: Boolean = true,
    drawerContent: @Composable () -> Unit = {},
) {
    val colors = AetherTheme.colors
    val motion = AetherTheme.motion
    val highContrast = LocalAetherHighContrast.current
    val keyboardHeight = rememberKeyboardHeight()
    var inputFocused by remember { mutableStateOf(false) }
    val focusRimAlpha by animateFloatAsState(
        targetValue = if (inputFocused) FOCUS_RIM_ALPHA else 0f,
        animationSpec = motion.fade(),
        label = "composerFocusRim",
    )
    val capsuleBorder = when {
        highContrast -> colors.ink
        focusRimAlpha > MIN_FOCUS_RIM_ALPHA -> colors.specularHighlight.copy(alpha = focusRimAlpha)
        else -> null
    }

    Column(modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
        if (state.scheduledCount > 0 && state.editing == null) {
            ScheduledChip(state.scheduledCount, callbacks.onOpenScheduled)
        }
        MentionSuggestions(state.mentions, callbacks.onMention)
        ContextBar(state, replyAuthor, callbacks)
        state.linkPreview?.let { LinkDraftBar(it.title, callbacks.onDismissLink) }
        AetherGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            spec = DockGlassSpec,
            shadowElevation = 12.dp,
            border = capsuleBorder,
        ) {
            InputRow(
                state = state,
                recordMode = recordMode,
                drawer = drawer,
                callbacks = callbacks,
                showAttach = showAttach,
                showRecorder = showRecorder,
                onFocusChange = { inputFocused = it },
            )
        }
        AnimatedVisibility(
            visible = drawer != ComposerDrawer.NONE,
            enter = expandVertically(motion.sheetDetent()) + fadeIn(motion.fade()),
            exit = shrinkVertically(motion.sheetDetent()) + fadeOut(motion.fade()),
        ) {
            Box(Modifier.fillMaxWidth().height(keyboardHeight).padding(top = 6.dp)) { drawerContent() }
        }
    }
}

/** Remembers the tallest keyboard seen so the emoji drawer can take its exact place. */
@Composable
private fun rememberKeyboardHeight(): Dp {
    val ime = LocalImeAnimationState.current
    val density = LocalDensity.current
    var maxPx by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(ime) { snapshotFlow { ime.heightPx }.collect { if (it > maxPx) maxPx = it } }
    return if (maxPx > 0f) with(density) { maxPx.toDp() } else DEFAULT_DRAWER_HEIGHT
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScheduledChip(count: Int, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = Modifier
            .padding(bottom = 6.dp)
            .aetherTactilePress(enabled = true, spec = ChipTactileSpec, causticColor = colors.causticGlow)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .testTag("composer-scheduled"),
        shape = CircleShape,
        hazeState = null,
        spec = BannerGlassSpec,
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Schedule, contentDescription = null, tint = colors.accent, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                pluralStringResource(R.plurals.chat_scheduled_banner, count, count),
                style = AetherTheme.typography.labelSmall,
                color = colors.ink,
            )
        }
    }
}

@Composable
private fun ContextBar(state: ComposerUi, replyAuthor: String?, callbacks: ComposerCallbacks) {
    val reply = state.replyTo
    val editing = state.editing
    val visible = reply != null || editing != null
    val motion = AetherTheme.motion
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(motion.spatialDepth()) + fadeIn(motion.fade()),
        exit = shrinkVertically(motion.spatialDepth()) + fadeOut(motion.fade()),
    ) {
        val colors = AetherTheme.colors
        val accentBarBrush = remember(colors.causticGlow, colors.specularHighlight) {
            Brush.verticalGradient(listOf(colors.causticGlow, colors.specularHighlight.copy(alpha = 0.78f)))
        }
        AetherGlassSurface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp),
            shape = RoundedCornerShape(22.dp),
            spec = BannerGlassSpec,
            shadowElevation = 8.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)
                    .testTag("composer-context"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(3.dp).height(34.dp).background(accentBarBrush, RoundedCornerShape(2.dp)))
                Spacer(Modifier.width(10.dp))
                Icon(
                    imageVector = if (editing == null) AetherReplyIcon else Icons.Rounded.Edit,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = if (editing != null) {
                            stringResource(R.string.chat_editing)
                        } else {
                            stringResource(R.string.chat_replying_to, replyAuthor.orEmpty())
                        },
                        style = AetherTheme.typography.labelSmall,
                        color = colors.accent,
                        maxLines = 1,
                    )
                    Text(
                        text = editing?.originalText ?: reply?.snippet.orEmpty(),
                        style = AetherTheme.typography.bodySmall,
                        color = colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                DismissMiniButton(
                    contentDescription = stringResource(if (editing != null) R.string.chat_cancel_edit else R.string.chat_cancel_reply),
                    onClick = if (editing != null) callbacks.onCancelEdit else callbacks.onCancelReply,
                )
            }
        }
    }
}

/** The link card that will travel with the message; the sender can drop it. */
@Composable
private fun LinkDraftBar(title: String, onDismiss: () -> Unit) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
        shape = RoundedCornerShape(18.dp),
        spec = BannerGlassSpec,
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
                .testTag("composer-link"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(3.dp).height(20.dp).background(colors.causticGlow, RoundedCornerShape(2.dp)))
            Spacer(Modifier.width(10.dp))
            Text(
                title,
                modifier = Modifier.weight(1f),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            DismissMiniButton(
                contentDescription = stringResource(R.string.chat_remove_link_preview),
                onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun DismissMiniButton(contentDescription: String, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    Box(
        modifier = Modifier
            .size(34.dp)
            .aetherTactilePress(enabled = true, spec = DismissTactileSpec, causticColor = colors.specularHighlight)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Rounded.Close, contentDescription = null, tint = colors.inkSecondary, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun MentionSuggestions(mentions: ImmutableList<MentionUi>, onPick: (MentionUi) -> Unit) {
    if (mentions.isEmpty()) return
    AetherGlassSurface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
        shape = RoundedCornerShape(22.dp),
        spec = BannerGlassSpec,
        shadowElevation = 8.dp,
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 192.dp).verticalScroll(rememberScrollState()).testTag("composer-mentions")) {
            mentions.forEach { mention ->
                Text(
                    "@" + mention.name,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { onPick(mention) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    style = AetherTheme.typography.body,
                    color = AetherTheme.colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun InputRow(
    state: ComposerUi,
    recordMode: RecordMode,
    drawer: ComposerDrawer,
    callbacks: ComposerCallbacks,
    showAttach: Boolean,
    showRecorder: Boolean,
    onFocusChange: (Boolean) -> Unit,
) {
    val colors = AetherTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    val emojiOpen = drawer == ComposerDrawer.EMOJI
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        AetherOrbButton(
            onClick = {
                if (drawer == ComposerDrawer.NONE) keyboard?.hide() else keyboard?.show()
                callbacks.onToggleDrawer()
            },
            contentDescription = stringResource(if (emojiOpen) R.string.chat_keyboard else R.string.chat_emoji),
            size = 38.dp,
            style = OrbStyle.SmokedGlass,
            active = emojiOpen,
            haptic = HapticEvent.CeramicTap,
            modifier = Modifier
                .padding(bottom = 3.dp)
                .testTag("composer-emoji"),
        ) {
            Icon(
                imageVector = if (emojiOpen) Icons.Rounded.Keyboard else Icons.Rounded.EmojiEmotions,
                contentDescription = null,
                tint = if (emojiOpen) colors.accent else colors.inkSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 44.dp)
                .padding(horizontal = 10.dp, vertical = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (state.text.isEmpty()) {
                Text(stringResource(R.string.chat_composer_hint), style = AetherTheme.typography.body, color = colors.inkTertiary)
            }
            var field by remember { mutableStateOf(TextFieldValue()) }
            LaunchedEffect(state.mentionsInserted) {
                if (state.mentionsInserted > 0) field = TextFieldValue(state.text, TextRange(state.text.length))
            }
            BasicTextField(
                value = field.copy(text = state.text),
                onValueChange = {
                    field = it
                    if (it.text != state.text) callbacks.onTextChange(it.text)
                },
                textStyle = AetherTheme.typography.body.copy(color = colors.ink),
                cursorBrush = SolidColor(colors.accent),
                maxLines = MAX_LINES,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { onFocusChange(it.isFocused) }
                    .testTag("composer-input"),
            )
        }
        if (state.editing == null && showAttach) {
            AetherOrbButton(
                onClick = callbacks.onAttach,
                contentDescription = stringResource(R.string.chat_attach),
                size = 38.dp,
                style = OrbStyle.SmokedGlass,
                haptic = HapticEvent.CeramicTap,
                modifier = Modifier
                    .padding(bottom = 3.dp, end = 6.dp)
                    .testTag("composer-attach"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.AttachFile,
                    contentDescription = null,
                    tint = colors.inkSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        TrailingButton(state, recordMode, callbacks, showRecorder)
    }
}

private enum class Trailing { SEND, VOICE, VIDEO }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TrailingButton(state: ComposerUi, recordMode: RecordMode, callbacks: ComposerCallbacks, showRecorder: Boolean) {
    val colors = AetherTheme.colors
    val haptics = AetherTheme.haptics
    val motion = AetherTheme.motion
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val highContrastBorder = colors.ink.takeIf { LocalAetherHighContrast.current }
    val target = when {
        state.canSend || state.editing != null || !showRecorder -> Trailing.SEND
        recordMode == RecordMode.VOICE -> Trailing.VOICE
        else -> Trailing.VIDEO
    }
    val label = stringResource(
        when (target) {
            Trailing.SEND -> R.string.chat_send
            Trailing.VOICE -> R.string.chat_record_voice
            Trailing.VIDEO -> R.string.chat_record_video
        },
    )
    val longLabel = stringResource(
        when (target) {
            Trailing.SEND -> R.string.chat_send_options
            Trailing.VOICE -> R.string.chat_switch_to_video
            Trailing.VIDEO -> R.string.chat_switch_to_voice
        },
    )
    val orbStyle = if (target == Trailing.SEND) OrbStyle.BrushedGold else OrbStyle.SmokedGlass
    val material = remember(orbStyle, target, colors) {
        OrbStyleMath.resolve(orbStyle, active = target == Trailing.SEND, enabled = true, colors = colors)
    }
    val tactileSpec = remember(target) {
        TactilePressSpec(
            pressedScale = 0.91f,
            maxTiltDegrees = 6.2f,
            rippleMaxRadiusDp = 62f,
            hapticEvent = if (target == Trailing.SEND) HapticEvent.CrystalSendPop else HapticEvent.VoiceLock,
            sound = if (target == Trailing.SEND) TactileSound.CrystalPop else TactileSound.CeramicClick,
        )
    }
    val onClick = {
        when (target) {
            Trailing.SEND -> callbacks.onSend()
            Trailing.VOICE -> callbacks.onRecord(RecordMode.VOICE)
            Trailing.VIDEO -> callbacks.onRecord(RecordMode.VIDEO_CIRCLE)
        }
    }
    val onLong = {
        haptics.onMechanicalDetent()
        if (target == Trailing.SEND) {
            if (state.editing == null && state.canSend) callbacks.onSendOptions()
        } else {
            callbacks.onToggleRecordMode()
        }
    }
    Box(
        modifier = Modifier
            .padding(2.dp)
            .size(44.dp)
            .aetherTactilePress(
                enabled = true,
                spec = tactileSpec,
                causticColor = material.glowColor,
            )
            .composerOrbSurface(
                material = material,
                light = light,
                eco = eco,
                highContrastBorder = highContrastBorder,
            )
            .clip(CircleShape)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLong,
            )
            .semantics {
                contentDescription = label
                onLongClick(longLabel) {
                    onLong()
                    true
                }
            }
            .testTag("composer-trailing"),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = target,
            transitionSpec = {
                (scaleIn(motion.orbBloom()) + fadeIn(motion.fade())) togetherWith
                    (scaleOut(motion.swipeSnap()) + fadeOut(motion.fade()))
            },
            label = "trailing",
        ) { mode ->
            val icon = when (mode) {
                Trailing.SEND -> Icons.AutoMirrored.Rounded.Send
                Trailing.VOICE -> Icons.Rounded.Mic
                Trailing.VIDEO -> Icons.Rounded.Videocam
            }
            val iconTint = when {
                mode == Trailing.SEND -> material.contentColor
                colors.isDark -> colors.specularHighlight
                else -> colors.ink
            }
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(21.dp))
        }
    }
}

private fun Modifier.composerOrbSurface(
    material: OrbMaterialTokens,
    light: SpatialLightState,
    eco: Boolean,
    highContrastBorder: Color?,
): Modifier = drawWithCache {
    val radius = (size.minDimension / 2f).coerceAtLeast(1f)
    val center = Offset(size.width / 2f, size.height / 2f)
    val lightFocus = Offset(
        x = center.x + radius * (light.tiltX.coerceIn(-1f, 1f) * 0.34f - 0.14f),
        y = center.y + radius * (light.tiltY.coerceIn(-1f, 1f) * 0.34f - 0.22f),
    )
    val sphereBrush = Brush.radialGradient(
        0.0f to material.domeHighlight,
        0.54f to material.bodyMid,
        1.0f to material.bodyDeep,
        center = lightFocus,
        radius = radius * 1.48f,
    )
    val rimBrush = Brush.linearGradient(
        0.0f to material.rimHighlight.copy(alpha = if (eco) 0.42f else 0.68f),
        0.48f to material.rimHighlight.copy(alpha = 0.16f),
        1.0f to Color.Black.copy(alpha = 0.32f),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
    )
    val (causticDx, causticDy) = SpatialLightMath.causticOffset(light, maxShiftPx = 4.dp.toPx())
    val causticCenter = Offset(center.x + causticDx, center.y + radius * 0.30f + causticDy)
    val causticRadius = radius * 1.35f
    val causticBrush = if (!eco && material.glowAlpha > 0f) {
        Brush.radialGradient(
            0.0f to material.glowColor.copy(alpha = material.glowAlpha),
            0.55f to material.glowColor.copy(alpha = material.glowAlpha * 0.28f),
            1.0f to Color.Transparent,
            center = causticCenter,
            radius = causticRadius,
        )
    } else {
        null
    }
    val topArcBrush = if (eco) {
        null
    } else {
        Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = 0.36f),
            0.55f to Color.White.copy(alpha = 0.06f),
            1.0f to Color.Transparent,
            startY = center.y - radius * 0.92f,
            endY = center.y + radius * 0.04f,
        )
    }
    val rimStroke = Stroke(width = 1.dp.toPx())
    val hcStroke = Stroke(width = 1.5.dp.toPx())
    val arcTopLeft = Offset(center.x - radius * 0.66f, center.y - radius * 0.88f)
    val arcSize = Size(radius * 1.32f, radius * 0.72f)
    onDrawBehind {
        if (causticBrush != null) {
            drawCircle(brush = causticBrush, radius = causticRadius, center = causticCenter)
        }
        drawCircle(brush = sphereBrush, radius = radius, center = center)
        if (topArcBrush != null) {
            drawOval(brush = topArcBrush, topLeft = arcTopLeft, size = arcSize)
        }
        drawCircle(brush = rimBrush, radius = (radius - rimStroke.width / 2f).coerceAtLeast(1f), center = center, style = rimStroke)
        if (highContrastBorder != null) {
            drawCircle(
                color = highContrastBorder,
                radius = (radius - hcStroke.width / 2f).coerceAtLeast(1f),
                center = center,
                style = hcStroke,
            )
        }
    }
}

private val AetherReplyIcon = Icons.AutoMirrored.Rounded.Reply
private val DEFAULT_DRAWER_HEIGHT = 300.dp
private const val MAX_LINES = 6
private const val FOCUS_RIM_ALPHA = 0.56f
private const val MIN_FOCUS_RIM_ALPHA = 0.01f
