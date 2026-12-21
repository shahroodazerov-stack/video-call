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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.PeekMessageUi
import com.aether.feature.home.model.PeekUi

/**
 * Phase 087 — the long-press Quick-Peek: a floating elevated card with the chat's last messages over a dimmed list.
 * It only reads local rows; it never marks anything read, so no read receipt is sent for what is peeked.
 */
@Composable
internal fun QuickPeek(peek: PeekUi, onOpen: () -> Unit, onDismiss: () -> Unit, onRemoveFromVault: (() -> Unit)? = null) {
    val colors = AetherTheme.colors
    BackHandler(onBack = onDismiss)
    val dismissLabel = stringResource(R.string.home_peek_close)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // The scrim is a sibling behind the card, so its click target never swallows the card's semantics.
        Box(
            Modifier
                .fillMaxSize()
                .background(colors.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
                .semantics { contentDescription = dismissLabel }
                .testTag(HomeTestTags.PEEK_SCRIM),
        )
        Surface(
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                // Taps on the card must not fall through to the dismissing scrim; no semantics are added.
                .pointerInput(Unit) { detectTapGestures { } }
                .semantics { paneTitle = peek.title }
                .testTag(HomeTestTags.PEEK),
            shape = RoundedCornerShape(28.dp),
            color = colors.surfaceElevated,
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AetherAvatar(peek.avatar, size = 40.dp, contentDescription = null)
                    Text(
                        peek.title,
                        style = AetherTheme.typography.bodyEmphasis,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (peek.messages.isEmpty()) {
                    Text(stringResource(R.string.home_no_messages), style = AetherTheme.typography.body, color = colors.inkSecondary)
                }
                peek.messages.forEach { PeekBubble(it) }
                Text(
                    stringResource(R.string.home_peek_private),
                    style = AetherTheme.typography.labelSmall,
                    color = colors.inkSecondary,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (onRemoveFromVault != null) {
                        TextButton(onClick = onRemoveFromVault, modifier = Modifier.testTag(HomeTestTags.PEEK_UNVAULT)) {
                            Text(stringResource(R.string.home_vault_remove))
                        }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.testTag(HomeTestTags.PEEK_CLOSE)) {
                        Text(stringResource(R.string.home_peek_close))
                    }
                    TextButton(onClick = onOpen, modifier = Modifier.testTag(HomeTestTags.PEEK_OPEN)) {
                        Text(stringResource(R.string.home_peek_open))
                    }
                }
            }
        }
    }
}

@Composable
private fun PeekBubble(message: PeekMessageUi) {
    val colors = AetherTheme.colors
    val body = message.text ?: kindLabel(message.kind)
    val text = message.sender?.let { stringResource(R.string.home_preview_sender, it, body) } ?: body
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.outgoing) Arrangement.End else Arrangement.Start) {
        Column(
            Modifier
                .widthIn(max = 280.dp)
                .background(if (message.outgoing) colors.outgoingBubbleEnd else colors.canvas, RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag(HomeTestTags.peekMessage(message.id)),
        ) {
            Text(
                text,
                style = AetherTheme.typography.bodySmall,
                color = if (message.outgoing) colors.onOutgoingBubble else colors.onIncomingBubble,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                message.time,
                style = AetherTheme.typography.labelSmall,
                color = if (message.outgoing) colors.onOutgoingBubbleSecondary else colors.onIncomingBubbleSecondary,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}
