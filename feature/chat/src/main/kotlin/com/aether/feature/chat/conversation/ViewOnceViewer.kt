package com.aether.feature.chat.conversation

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.aether.core.designsystem.controls.AetherIconButton
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.markdown.MarkdownColors
import com.aether.feature.chat.markdown.MarkdownText
import com.aether.feature.chat.media.LocalChatMediaHost
import com.aether.feature.chat.model.MessageKind
import com.aether.feature.chat.model.MessageUiModel
import java.io.File

/**
 * Phase 103 — full-screen view-once viewer. The window is `FLAG_SECURE` ([SecureSurface]) while it is open (no screenshots, no
 * recents thumbnail); closing it calls [onClose], which wipes the content and keys via the repository.
 */
@Composable
fun ViewOnceViewer(message: MessageUiModel, onClose: () -> Unit) {
    SecureSurface()
    BackHandler(onBack = onClose)
    val host = LocalChatMediaHost.current
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
            .testTag("view-once-viewer"),
    ) {
        val attachment = message.attachments.firstOrNull()
        when {
            message.kind == MessageKind.IMAGE && attachment?.localPath != null -> AsyncImage(
                model = File(attachment.localPath),
                contentDescription = stringResource(R.string.chat_view_once_photo),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            message.kind == MessageKind.VOICE_NOTE && host != null -> AetherIconButton(
                onClick = { host.playVoice(message, listOf(message)) },
                modifier = Modifier.align(Alignment.Center).size(96.dp),
            ) {
                Icon(
                    AetherIcon.Play.image,
                    contentDescription = stringResource(R.string.chat_view_once_voice),
                    modifier = Modifier.size(72.dp),
                )
            }
            message.body != null -> Column(
                Modifier.align(Alignment.Center).fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                MarkdownText(
                    message.markdown.takeIf { it.blocks.isNotEmpty() }
                        ?: com.aether.feature.chat.markdown.MarkdownParser.parse(message.body),
                    MarkdownColors(
                        ink = Color.White,
                        accent = Color.White,
                        codeBackground = Color.White.copy(alpha = 0.12f),
                        quoteBar = Color.White,
                    ),
                )
            }
            else -> Text(
                stringResource(R.string.chat_media_not_available),
                color = Color.White,
                modifier = Modifier.align(Alignment.Center),
            )
        }
        Text(
            stringResource(R.string.chat_view_once_secure),
            style = AetherTheme.typography.caption,
            color = Color.White.copy(alpha = 0.7f),
            modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp),
        )
        AetherIconButton(
            onClick = onClose,
            modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp).testTag("view-once-close"),
        ) {
            Icon(AetherIcon.Close.image, contentDescription = stringResource(R.string.chat_close))
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
