package com.aether.feature.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.bubble.AetherBubbleSurface
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.LocalBubbleInk
import com.aether.core.designsystem.bubble.bubbleInk
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.PeekMessageUi
import com.aether.feature.home.model.PeekUi

/**
 * A look into a chat without opening it: the page steps back and the last messages float in front of it. Reads only
 * local rows and never marks anything read, so no read receipt is sent.
 */
@Composable
internal fun QuickPeek(peek: PeekUi, onOpen: () -> Unit, onDismiss: () -> Unit, onRemoveFromVault: (() -> Unit)? = null) {
    val colors = AetherTheme.colors
    BackHandler(onBack = onDismiss)
    val dismissLabel = stringResource(R.string.home_peek_close)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // The way out is a sibling behind the slab, so its click target never swallows the slab's semantics.
        Box(
            Modifier
                .fillMaxSize()
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
                .semantics { contentDescription = dismissLabel }
                .testTag(HomeTestTags.PEEK_SCRIM),
        )
        Column(
            modifier = Modifier
                .padding(horizontal = 18.dp, vertical = 24.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .riseIn()
                // Taps between the bubbles must not fall through to the way out; no semantics are added.
                .pointerInput(Unit) { detectTapGestures { } }
                .semantics { paneTitle = peek.title }
                .testTag(HomeTestTags.PEEK),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AetherAvatar(peek.avatar, size = 92.dp, contentDescription = null)
            Text(
                text = peek.title,
                style = AetherTheme.typography.title,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp, bottom = 18.dp),
            )
            if (peek.messages.isEmpty()) {
                Text(stringResource(R.string.home_no_messages), style = AetherTheme.typography.body, color = colors.inkSecondary)
            }
            peek.messages.forEach { PeekBubble(it) }
            Text(
                text = stringResource(R.string.home_peek_private),
                style = AetherTheme.typography.labelSmall,
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 26.dp, bottom = 12.dp),
            )
            PeekActions(onOpen = onOpen, onDismiss = onDismiss, onRemoveFromVault = onRemoveFromVault)
        }
    }
}

@Composable
private fun PeekActions(onOpen: () -> Unit, onDismiss: () -> Unit, onRemoveFromVault: (() -> Unit)?) {
    val stackButtons = LocalDensity.current.fontScale > STACK_BUTTONS_FONT_SCALE
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onRemoveFromVault != null) {
            AetherQuietButton(
                text = stringResource(R.string.home_vault_remove),
                onClick = onRemoveFromVault,
                modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.PEEK_UNVAULT),
            )
        }
        if (stackButtons) {
            AetherButton(
                text = stringResource(R.string.home_peek_open),
                onClick = onOpen,
                modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.PEEK_OPEN),
            )
            AetherQuietButton(
                text = stringResource(R.string.home_peek_close),
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.PEEK_CLOSE),
            )
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AetherQuietButton(
                    text = stringResource(R.string.home_peek_close),
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).testTag(HomeTestTags.PEEK_CLOSE),
                )
                AetherButton(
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
    val body = message.text ?: kindLabel(message.kind)
    val text = message.sender?.let { stringResource(R.string.home_preview_sender, it, body) } ?: body
    Box(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = if (message.outgoing) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        AetherBubbleSurface(
            position = ClusterPosition.Single,
            isOutgoing = message.outgoing,
            modifier = Modifier.widthIn(max = 290.dp).testTag(HomeTestTags.peekMessage(message.id)),
        ) {
            val ink = LocalBubbleInk.current ?: bubbleInk(message.outgoing)
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = text,
                    style = AetherTheme.typography.bodySmall,
                    color = ink.primary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(text = message.time, style = AetherTheme.typography.timestamp, color = ink.secondary)
            }
        }
    }
}

private const val STACK_BUTTONS_FONT_SCALE = 1.35f
