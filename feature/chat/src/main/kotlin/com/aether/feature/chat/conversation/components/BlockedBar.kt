package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ReadOnlyReason
import com.aether.feature.chat.R

private val DockBannerGlassSpec = GlassSpec(
    blurRadius = 26.dp,
    highlightAlpha = 0.26f,
    hairlineWidth = 0.85.dp,
)

/** Replaces the composer in a group or channel this account may only read. */
@Composable
fun ReadOnlyBar(reason: ReadOnlyReason, modifier: Modifier = Modifier) {
    AetherGlassSurface(
        modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).testTag("read-only-bar"),
        shape = RoundedCornerShape(28.dp),
        spec = DockBannerGlassSpec,
        shadowElevation = 10.dp,
    ) {
        Text(
            stringResource(
                when (reason) {
                    ReadOnlyReason.NOT_A_MEMBER -> R.string.chat_read_only_left
                    ReadOnlyReason.ADMINS_ONLY -> R.string.chat_read_only_admins
                },
            ),
            style = AetherTheme.typography.bodySmall,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        )
    }
}

/** Replaces the composer in a 1:1 chat whose peer is blocked: nothing can be sent until they are unblocked. */
@Composable
fun BlockedBar(onUnblock: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).testTag("blocked-bar"),
        shape = RoundedCornerShape(28.dp),
        spec = DockBannerGlassSpec,
        shadowElevation = 10.dp,
    ) {
        Row(Modifier.padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.chat_blocked_banner),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onUnblock, modifier = Modifier.testTag("blocked-unblock")) {
                Text(stringResource(R.string.chat_blocked_unblock), color = colors.accent)
            }
        }
    }
}
