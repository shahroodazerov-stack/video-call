package com.aether.core.designsystem.controls

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterSet
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherColors
import com.aether.core.designsystem.theme.LocalAetherMatter

/** Turns the lights off around photos, video and films, whatever the app theme is: they need a black background. */
@Composable
fun DarkStudio(content: @Composable () -> Unit) {
    if (AetherTheme.colors.isDark) {
        content()
        return
    }
    val colors = AetherColorSchemes.night
    CompositionLocalProvider(
        LocalAetherColors provides colors,
        LocalAetherMatter provides remember(colors) { MatterSet.of(colors) },
        content = content,
    )
}

/** A round control over a picture: tinted glass, so that the picture shows through and the sign stays readable. */
@Composable
fun OverlayPebble(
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

/** A few words that float over a picture on tinted glass. */
@Composable
fun OverlayNote(text: String, modifier: Modifier = Modifier, color: Color = AetherTheme.colors.ink) {
    Text(
        text,
        style = AetherTheme.typography.labelSmall,
        color = color,
        maxLines = 2,
        modifier = modifier.matter(AetherTheme.matter.glass, MatterShape.Capsule).padding(horizontal = 14.dp, vertical = 6.dp),
    )
}

private const val ICON_SHARE = 0.46f
