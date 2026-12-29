package com.aether.core.designsystem.wallpaper

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.prefs.WallpaperSettings

private val MaxWallpaperBlur = 40.dp

/**
 * Chat/call background: the procedural mesh with the user's blur (RenderEffect, API 31+) and dim settings from
 * [AetherTheme.wallpaper]. Low-power mode pins it to the cached static snapshot.
 */
@Composable
fun AetherChatWallpaper(modifier: Modifier = Modifier, settings: WallpaperSettings = AetherTheme.wallpaper) {
    val eco = AetherTheme.ecoMode
    Box(modifier.fillMaxSize()) {
        val blur = if (!eco && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && settings.blur > 0f) {
            Modifier.blur(MaxWallpaperBlur * settings.blur)
        } else {
            Modifier
        }
        AetherMeshGradient(
            modifier = Modifier.fillMaxSize().then(blur),
            colors = settings.meshColors ?: AetherTheme.colors.meshColors,
            lowPower = settings.lowPower || eco,
        )
        if (settings.dim > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = settings.dim)))
    }
}
