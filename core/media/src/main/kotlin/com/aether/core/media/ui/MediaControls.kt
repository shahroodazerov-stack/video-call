package com.aether.core.media.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.theme.AetherTheme

/** A round control that floats over a picture. */
@Composable
internal fun OverlayPebble(
    icon: AetherIcon,
    label: String,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    enabled: Boolean = true,
    style: PebbleStyle = PebbleStyle.Glass,
    onClick: () -> Unit,
) {
    AetherPebble(onClick, label, modifier, size = size, style = style, enabled = enabled) {
        Icon(icon.image, contentDescription = null, modifier = Modifier.size(size * ICON_SHARE))
    }
}

/** A word to press. An action such as "Done" may look chosen without being a selected option; [choice] says which it is. */
@Composable
internal fun MediaChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    choice: Boolean = false,
    onClick: () -> Unit,
) {
    AetherChip(label, selected, onClick, modifier, enabled = enabled, role = if (choice) Role.RadioButton else Role.Button)
}

/** A few words that float over a picture on tinted glass. */
@Composable
internal fun OverlayNote(text: String, modifier: Modifier = Modifier, color: Color = AetherTheme.colors.ink) {
    Text(
        text,
        style = AetherTheme.typography.labelSmall,
        color = color,
        maxLines = 2,
        modifier = modifier.matter(AetherTheme.matter.glass, MatterShape.Capsule).padding(horizontal = 14.dp, vertical = 6.dp),
    )
}

private const val ICON_SHARE = 0.46f
