package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.spatial.opticalCrystalSurface
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R

private val DrawerTabTactileSpec = TactilePressSpec(
    pressedScale = 0.94f,
    maxTiltDegrees = 3.5f,
    rippleMaxRadiusDp = 64f,
    hapticEvent = HapticEvent.CeramicTap,
    sound = TactileSound.CeramicClick,
)

/**
 * The composer drawer: emoji, plus a "Stickers & GIFs" tab when the screen supplies [stickers]. The tab is kept across
 * openings and configuration changes, so the drawer reopens where the user left it.
 */
@Composable
fun ExpressionDrawer(stickers: (@Composable () -> Unit)?, modifier: Modifier = Modifier, emoji: @Composable () -> Unit) {
    if (stickers == null) {
        Box(modifier.fillMaxSize()) { emoji() }
        return
    }
    var showStickers by rememberSaveable { mutableStateOf(false) }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DrawerTab(stringResource(R.string.chat_drawer_emoji), selected = !showStickers, tag = "drawer-emoji") { showStickers = false }
            DrawerTab(stringResource(R.string.chat_drawer_stickers), selected = showStickers, tag = "drawer-stickers") {
                showStickers = true
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { if (showStickers) stickers() else emoji() }
    }
}

@Composable
private fun DrawerTab(label: String, selected: Boolean, tag: String, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val surfaceModifier = if (selected) {
        Modifier.opticalCrystalSurface(
            shape = CircleShape,
            startColor = colors.outgoingBubbleStart,
            endColor = colors.outgoingBubbleEnd,
            specularColor = colors.specularHighlight,
            causticColor = colors.causticGlow,
            light = light,
            eco = eco,
            elevationGlowAlpha = 0.20f,
        )
    } else {
        Modifier.background(colors.surfaceElevated, CircleShape)
    }
    Text(
        label,
        style = AetherTheme.typography.labelSmall,
        color = if (selected) colors.onOutgoingBubble else colors.inkSecondary,
        modifier = Modifier
            .aetherTactilePress(enabled = true, spec = DrawerTabTactileSpec, causticColor = colors.causticGlow)
            .then(surfaceModifier)
            .clip(CircleShape)
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .testTag(tag),
    )
}
