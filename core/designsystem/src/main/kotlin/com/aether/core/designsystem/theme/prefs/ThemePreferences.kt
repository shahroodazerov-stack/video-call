package com.aether.core.designsystem.theme.prefs

import androidx.compose.runtime.Immutable
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import kotlinx.serialization.Serializable

/** Light/dark selection policy. */
@Serializable
enum class ThemeMode { System, Light, Dark }

/**
 * Persisted personalisation (Phase 038). Stored as JSON through a custom DataStore serializer; every field has a
 * default so new fields roll out without migrations.
 */
@Immutable
@Serializable
data class ThemePreferences(
    val mode: ThemeMode = ThemeMode.System,
    val lightPalette: AetherPalette = AetherPalette.PorcelainStudio,
    val darkPalette: AetherPalette = AetherPalette.ObsidianVelvet,
    val useDynamicColor: Boolean = false,
    /** Custom accent hue in degrees [0, 360), or null for the palette's own accent. */
    val accentHue: Float? = null,
    val bubbleCornerRadiusDp: Float = DEFAULT_BUBBLE_RADIUS,
    val highContrastBubbles: Boolean = false,
    /** Chat wallpaper blur, 0 (sharp) .. 1 (maximum). */
    val wallpaperBlur: Float = 0f,
    /** Chat wallpaper dimming, 0 .. [MAX_WALLPAPER_DIM]. */
    val wallpaperDim: Float = 0f,
    val lowPowerWallpaper: Boolean = false,
    val hapticsEnabled: Boolean = true,
    /** Chat message text scale on top of the system font scale (Phase 170 text-size slider). */
    val chatTextScale: Float = DEFAULT_CHAT_TEXT_SCALE,
    /** Animated mesh wallpaper preset from the Theme Studio gallery. */
    val meshWallpaper: MeshWallpaperPreset = MeshWallpaperPreset.PaletteDefault,
    /** Opt-in subtle ceramic and optical-crystal tactile UI sounds (off by default). */
    val tactileSoundsEnabled: Boolean = false,
) {
    /** Clamps every numeric field into its valid range (defends against hand-edited or legacy files). */
    fun sanitized(): ThemePreferences = copy(
        accentHue = accentHue?.let { ((it % FULL_TURN) + FULL_TURN) % FULL_TURN }?.takeIf { it.isFinite() },
        bubbleCornerRadiusDp = bubbleCornerRadiusDp.takeIf { it.isFinite() }?.coerceIn(MIN_BUBBLE_RADIUS, MAX_BUBBLE_RADIUS)
            ?: DEFAULT_BUBBLE_RADIUS,
        wallpaperBlur = wallpaperBlur.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f,
        wallpaperDim = wallpaperDim.takeIf { it.isFinite() }?.coerceIn(0f, MAX_WALLPAPER_DIM) ?: 0f,
        chatTextScale = chatTextScale.takeIf { it.isFinite() }?.coerceIn(MIN_CHAT_TEXT_SCALE, MAX_CHAT_TEXT_SCALE)
            ?: DEFAULT_CHAT_TEXT_SCALE,
        lightPalette = if (lightPalette.isDark) AetherPalette.PorcelainStudio else lightPalette,
        darkPalette = if (darkPalette.isDark) darkPalette else AetherPalette.ObsidianVelvet,
    )

    companion object {
        const val DEFAULT_BUBBLE_RADIUS = 20f
        const val MIN_BUBBLE_RADIUS = 8f
        const val MAX_BUBBLE_RADIUS = 28f
        const val MAX_WALLPAPER_DIM = 0.8f
        const val FULL_TURN = 360f
        const val DEFAULT_CHAT_TEXT_SCALE = 1f
        const val MIN_CHAT_TEXT_SCALE = 0.85f
        const val MAX_CHAT_TEXT_SCALE = 1.4f
    }
}
