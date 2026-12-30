package com.aether.feature.calls.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.contrastOutline
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.TabularNumerals
import com.aether.core.webrtc.pip.CallBannerModel
import com.aether.feature.calls.R

/**
 * The way back to a running call from every other screen: a small living bubble, the name and the time. The bubble
 * stands still while the call reconnects or is on hold.
 */
@Composable
fun OngoingCallBar(model: CallBannerModel, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val status = model.statusRes?.let { stringResource(it) } ?: model.status
    val description = stringResource(R.string.call_banner_description, model.peerName, status)
    val press = rememberPress()
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .squish(press, give = Give.Firm)
            .matter(AetherTheme.matter.raised, MatterShape.Capsule, press)
            .contrastOutline(MatterShape.Capsule)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = description
            }
            .padding(start = 9.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(44.dp).soapBubble(flowing = model.pulsing, hero = false, press = press),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                (if (model.video) AetherIcon.VideoOn else AetherIcon.Calls).image,
                contentDescription = null,
                tint = colors.ink,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(model.peerName, style = AetherTheme.typography.label, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.call_banner_return),
                style = AetherTheme.typography.labelSmall,
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (model.muted) {
            Icon(AetherIcon.MicOff.image, contentDescription = null, tint = colors.inkSecondary, modifier = Modifier.size(18.dp))
        }
        Text(status, style = AetherTheme.typography.label.copy(fontFeatureSettings = TabularNumerals), color = colors.ink)
    }
}
