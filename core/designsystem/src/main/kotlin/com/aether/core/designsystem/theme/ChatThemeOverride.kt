package com.aether.core.designsystem.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.aether.core.designsystem.theme.prefs.AccentHue
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset

/**
 * Per-chat visual override (Phase 171): palette, outgoing bubble gradient and mesh wallpaper. Built from the
 * primitive keys persisted by `ChatAppearanceRepository` via [fromKeys]; `null` fields follow the app theme.
 */
@Immutable
data class ChatThemeOverride(
    val palette: AetherPalette? = null,
    val outgoingStart: Color? = null,
    val outgoingEnd: Color? = null,
    val wallpaper: MeshWallpaperPreset? = null,
) {
    val isEmpty: Boolean get() = palette == null && outgoingStart == null && outgoingEnd == null && wallpaper == null

    /** Applies the override to [base]; gradient stops are lightness-corrected so bubble text stays WCAG-AA legible. */
    fun apply(base: AetherColorScheme): AetherColorScheme {
        var scheme = palette?.let { AetherColorSchemes.forPalette(it) } ?: base
        if (outgoingStart != null && outgoingEnd != null) {
            scheme = scheme.copy(
                outgoingBubbleStart = AccentHue.legible(outgoingStart, scheme.onOutgoingBubble),
                outgoingBubbleEnd = AccentHue.legible(outgoingEnd, scheme.onOutgoingBubble),
            )
        }
        return scheme
    }

    companion object {
        fun fromKeys(paletteKey: String?, outgoingStartArgb: Int?, outgoingEndArgb: Int?, wallpaperKey: String?) = ChatThemeOverride(
            palette = AetherPalette.entries.firstOrNull { it.name == paletteKey },
            outgoingStart = outgoingStartArgb?.let(::Color),
            outgoingEnd = outgoingEndArgb?.let(::Color),
            wallpaper = MeshWallpaperPreset.entries.firstOrNull { it.name == wallpaperKey },
        )
    }
}

/**
 * Re-themes [content] (a chat screen or preview) with [override] on top of the ambient Aether theme. The composition
 * shape is the same with or without an override, so an override that loads after the first frame re-colours the
 * screen without resetting its state (scroll position, composer text).
 */
@Composable
fun AetherChatThemeOverride(override: ChatThemeOverride, content: @Composable () -> Unit) {
    val base = LocalAetherColors.current
    val baseWallpaper = LocalAetherWallpaper.current
    val colors = remember(base, override) { override.apply(base) }
    val wallpaper = remember(baseWallpaper, override, colors.isDark) {
        val preset = override.wallpaper
        when {
            override.isEmpty -> baseWallpaper
            preset != null -> baseWallpaper.copy(meshColors = preset.colors(colors.isDark))
            override.palette != null -> baseWallpaper.copy(meshColors = null)
            else -> baseWallpaper
        }
    }
    CompositionLocalProvider(LocalAetherColors provides colors, LocalAetherWallpaper provides wallpaper, content = content)
}
