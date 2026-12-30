package com.aether.feature.settings.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.bubble.AetherMessageBubble
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.MessageBubbleUiModel
import com.aether.core.designsystem.controls.contrastOutline
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.feature.settings.R

/**
 * A few messages on the chat wallpaper, in whatever theme surrounds it. Wrap it in an
 * `AetherTheme(preferences = …)` to preview unsaved settings. Announced as one summary to screen readers.
 */
@Composable
fun ChatPreviewPane(label: String, modifier: Modifier = Modifier, highlighted: Boolean = false) {
    val colors = AetherTheme.colors
    val matter = AetherTheme.matter
    val description = stringResource(R.string.settings_preview_description, label)
    BoxWithConstraints(
        modifier = modifier
            .heightIn(min = PreviewHeight)
            .clip(PaneShape)
            .background(colors.canvas)
            .contrastOutline(PaneShape)
            .clearAndSetSemantics { contentDescription = description },
    ) {
        val bubbles = previewBubbles(narrow = maxWidth < NARROW)
        AetherChatWallpaper(Modifier.matchParentSize())
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = label,
                style = AetherTheme.typography.labelSmall,
                color = if (highlighted) colors.onOutgoingBubble else colors.onControl,
                modifier = Modifier
                    .matter(if (highlighted) matter.mine else matter.control, MatterShape.Capsule)
                    .padding(horizontal = 14.dp, vertical = 5.dp),
            )
            Column(modifier = Modifier.fillMaxWidth()) {
                bubbles.forEach { AetherMessageBubble(it) }
            }
        }
    }
}

@Composable
private fun previewBubbles(narrow: Boolean): List<MessageBubbleUiModel> {
    val time = stringResource(R.string.settings_preview_time)
    val incoming = stringResource(if (narrow) R.string.settings_preview_incoming_short else R.string.settings_preview_incoming)
    val first = stringResource(if (narrow) R.string.settings_preview_outgoing_short else R.string.settings_preview_outgoing_first)
    val second = stringResource(R.string.settings_preview_outgoing_second)
    return remember(narrow, incoming, first, second, time) {
        buildList {
            add(MessageBubbleUiModel("in", incoming, isOutgoing = false, timestamp = time, position = ClusterPosition.Single))
            val place = if (narrow) ClusterPosition.Single else ClusterPosition.Top
            add(MessageBubbleUiModel("out1", first, true, time, place, MessageTickStatus.Read))
            if (!narrow) add(MessageBubbleUiModel("out2", second, true, time, ClusterPosition.Bottom, MessageTickStatus.Read))
        }
    }
}

private val PaneShape = RoundedCornerShape(30.dp)
private val PreviewHeight = 272.dp
private val NARROW = 260.dp
