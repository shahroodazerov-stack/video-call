package com.aether.core.designsystem.wallpaper

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.MatterCapabilities
import com.aether.core.designsystem.matter.MatterRenderer
import com.aether.core.designsystem.matter.rememberStudioLight
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.prefs.WallpaperSettings

private val MaxWallpaperBlur = 40.dp
private const val NIGHT_STRENGTH = 0.13f
private const val DAY_STRENGTH = 0.17f

/**
 * The background of a chat: the plain canvas, a dim soap film, or a raft of bubbles, with the user's blur (API 31+)
 * and dim settings. It is drawn once and kept in its own layer, so scrolling over it never shades it again.
 */
@Composable
fun AetherChatWallpaper(
    modifier: Modifier = Modifier,
    settings: WallpaperSettings = AetherTheme.wallpaper,
    raft: BubbleRaftState? = null,
) {
    val colors = AetherTheme.colors
    val light = rememberStudioLight()
    val film = settings.film
    val eco = AetherTheme.ecoMode
    val canBlur = remember(eco) { MatterCapabilities.blurAllowed(eco) }
    val blurs = settings.blur > 0f && canBlur
    Box(modifier.fillMaxSize().background(colors.canvas)) {
        val layer = Modifier.fillMaxSize().then(if (blurs) Modifier.blur(MaxWallpaperBlur * settings.blur) else Modifier.graphicsLayer {})
        when {
            film == FilmWallpaper.Raft -> BubbleRaft(raft ?: rememberBubbleRaftState(), layer)
            film.thickness > 0f -> Box(
                layer.drawBehind {
                    val strength = if (colors.isDark) NIGHT_STRENGTH else DAY_STRENGTH
                    with(MatterRenderer) { sheet(light, film.thickness, film.seed, colors.canvas, strength, !colors.isDark) }
                },
            )
        }
        if (settings.dim > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = settings.dim)))
    }
}
