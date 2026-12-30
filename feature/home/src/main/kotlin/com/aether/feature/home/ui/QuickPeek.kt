package com.aether.feature.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.carvedCeramicSurface
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.PeekMessageUi
import com.aether.feature.home.model.PeekUi
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

/**
 * Phase 087 — the long-press Quick-Peek: a floating smoked optical-crystal card with the chat's last messages over
 * a softly blurred scrim. Reads only local rows and never marks anything read, so no read receipt is sent.
 */
@Composable
internal fun QuickPeek(peek: PeekUi, onOpen: () -> Unit, onDismiss: () -> Unit, onRemoveFromVault: (() -> Unit)? = null) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val hazeState = if (eco) null else LocalAetherHazeState.current
    BackHandler(onBack = onDismiss)
    val dismissLabel = stringResource(R.string.home_peek_close)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // The scrim is a sibling behind the card, so its click target never swallows the card's semantics.
        Box(
            Modifier
                .fillMaxSize()
                .then(
                    if (hazeState != null) {
                        Modifier.hazeEffect(hazeState, HazeStyle(colors.canvas, HazeTint(colors.scrim), 18.dp, 0f))
                    } else {
                        Modifier
                    },
                )
                .background(colors.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
                .semantics { contentDescription = dismissLabel }
                .testTag(HomeTestTags.PEEK_SCRIM),
        )
        AetherGlassSurface(
            modifier = Modifier
                .padding(20.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                // Taps on the card must not fall through to the dismissing scrim; no semantics are added.
                .pointerInput(Unit) { detectTapGestures { } }
                .semantics { paneTitle = peek.title }
                .testTag(HomeTestTags.PEEK),
            shape = PeekCardShape,
            tint = colors.surfaceGlass,
            spec = PeekGlassSpec,
            shadowElevation = 18.dp,
            border = colors.hairline,
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AetherAvatar(peek.avatar, size = 44.dp, contentDescription = null)
                    Text(
                        text = peek.title,
                        style = AetherTheme.typography.titleSmall,
                        color = homeTitleColor(colors),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(0.75.dp)
                        .background(colors.specularHighlight.copy(alpha = PEEK_DIVIDER_ALPHA)),
                )
                if (peek.messages.isEmpty()) {
                    Text(stringResource(R.string.home_no_messages), style = AetherTheme.typography.body, color = colors.inkSecondary)
                }
                peek.messages.forEach { PeekBubble(it) }
                Text(
                    text = stringResource(R.string.home_peek_private),
                    style = AetherTheme.typography.labelSmall,
                    color = colors.inkSecondary,
                )
                PeekActions(onOpen = onOpen, onDismiss = onDismiss, onRemoveFromVault = onRemoveFromVault)
            }
        }
    }
}

@Composable
private fun PeekActions(onOpen: () -> Unit, onDismiss: () -> Unit, onRemoveFromVault: (() -> Unit)?) {
    val stackButtons = LocalDensity.current.fontScale > STACK_BUTTONS_FONT_SCALE
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onRemoveFromVault != null) {
            AetherSecondaryCeramicButton(
                text = stringResource(R.string.home_vault_remove),
                onClick = onRemoveFromVault,
                modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.PEEK_UNVAULT),
            )
        }
        if (stackButtons) {
            AetherCrystalButton(
                text = stringResource(R.string.home_peek_open),
                onClick = onOpen,
                modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.PEEK_OPEN),
            )
            AetherSecondaryCeramicButton(
                text = stringResource(R.string.home_peek_close),
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.PEEK_CLOSE),
            )
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AetherSecondaryCeramicButton(
                    text = stringResource(R.string.home_peek_close),
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).testTag(HomeTestTags.PEEK_CLOSE),
                )
                AetherCrystalButton(
                    text = stringResource(R.string.home_peek_open),
                    onClick = onOpen,
                    modifier = Modifier.weight(1f).testTag(HomeTestTags.PEEK_OPEN),
                )
            }
        }
    }
}

@Composable
private fun PeekBubble(message: PeekMessageUi) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val body = message.text ?: kindLabel(message.kind)
    val text = message.sender?.let { stringResource(R.string.home_preview_sender, it, body) } ?: body
    val surfaceModifier = if (message.outgoing) {
        Modifier.opticalCrystalSurface(
            shape = PeekBubbleShape,
            startColor = colors.outgoingBubbleStart,
            endColor = colors.outgoingBubbleEnd,
            specularColor = colors.specularHighlight,
            causticColor = colors.causticGlow,
            light = light,
            eco = eco,
            elevationGlowAlpha = PEEK_BUBBLE_GLOW_ALPHA,
        )
    } else {
        Modifier.carvedCeramicSurface(
            shape = PeekBubbleShape,
            surfaceColor = colors.incomingBubble,
            elevatedTint = colors.surfaceElevated,
            bevelLightColor = colors.ceramicBevelLight,
            bevelShadowColor = colors.ceramicBevelShadow,
            light = light,
            eco = eco,
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.outgoing) Arrangement.End else Arrangement.Start) {
        Column(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .then(surfaceModifier)
                .clip(PeekBubbleShape)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag(HomeTestTags.peekMessage(message.id)),
        ) {
            Text(
                text = text,
                style = AetherTheme.typography.bodySmall,
                color = if (message.outgoing) colors.onOutgoingBubble else colors.onIncomingBubble,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = message.time,
                style = AetherTheme.typography.labelSmall,
                color = if (message.outgoing) colors.onOutgoingBubbleSecondary else colors.onIncomingBubbleSecondary,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}

private val PeekCardShape = RoundedCornerShape(28.dp)
private val PeekBubbleShape = RoundedCornerShape(18.dp)
private const val PEEK_DIVIDER_ALPHA = 0.16f
private const val PEEK_BUBBLE_GLOW_ALPHA = 0.14f
private const val STACK_BUTTONS_FONT_SCALE = 1.35f

private val PeekGlassSpec = GlassSpec(
    blurRadius = 30.dp,
    noiseAlpha = 0.045f,
    highlightAlpha = 0.28f,
    hairlineWidth = 0.85.dp,
)
