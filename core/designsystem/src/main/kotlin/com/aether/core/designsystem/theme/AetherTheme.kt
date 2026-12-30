package com.aether.core.designsystem.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import com.aether.core.designsystem.bubble.BubbleGeometry
import com.aether.core.designsystem.bubble.LocalAetherBubbleGeometry
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.LocalAetherHaptics
import com.aether.core.designsystem.haptics.rememberAetherHaptics
import com.aether.core.designsystem.matter.MatterSet
import com.aether.core.designsystem.motion.AetherMotionScheme
import com.aether.core.designsystem.motion.LocalAetherMotion
import com.aether.core.designsystem.motion.rememberAetherMotionScheme
import com.aether.core.designsystem.tactile.AetherSoundEffects
import com.aether.core.designsystem.tactile.LocalAetherSoundEffects
import com.aether.core.designsystem.tactile.rememberAetherSoundEffects
import com.aether.core.designsystem.theme.prefs.ThemePreferences
import com.aether.core.designsystem.theme.prefs.ThemePreferencesRepository
import com.aether.core.designsystem.theme.prefs.ThemeResolver
import com.aether.core.designsystem.theme.prefs.WallpaperSettings

val LocalAetherColors = staticCompositionLocalOf { AetherColorSchemes.night }
val LocalAetherMatter = staticCompositionLocalOf { MatterSet.of(AetherColorSchemes.night) }
val LocalAetherTypography = staticCompositionLocalOf { AetherTypography.forFontScale(1f) }
val LocalAetherWallpaper = staticCompositionLocalOf { WallpaperSettings() }

/** User chat-text scale (Theme Studio slider), applied by chat bubbles on top of the system font scale. */
val LocalAetherChatTextScale = staticCompositionLocalOf { ThemePreferences.DEFAULT_CHAT_TEXT_SCALE }

/**
 * Eco rendering: surfaces come from cached software renders, films stand still, no sensor is read and nothing blurs,
 * so an idle screen costs neither GPU nor CPU.
 */
val LocalAetherEcoMode = staticCompositionLocalOf { false }

/** Accessors for the current Aether design tokens, mirroring `MaterialTheme`. */
object AetherTheme {
    val colors: AetherColorScheme
        @Composable @ReadOnlyComposable
        get() = LocalAetherColors.current

    /** The materials of the current palette, by role. */
    val matter: MatterSet
        @Composable @ReadOnlyComposable
        get() = LocalAetherMatter.current

    val typography: AetherTypography
        @Composable @ReadOnlyComposable
        get() = LocalAetherTypography.current

    val motion: AetherMotionScheme
        @Composable @ReadOnlyComposable
        get() = LocalAetherMotion.current

    val haptics: AetherHaptics
        @Composable @ReadOnlyComposable
        get() = LocalAetherHaptics.current

    val soundEffects: AetherSoundEffects
        @Composable @ReadOnlyComposable
        get() = LocalAetherSoundEffects.current

    val bubbleGeometry: BubbleGeometry
        @Composable @ReadOnlyComposable
        get() = LocalAetherBubbleGeometry.current

    val wallpaper: WallpaperSettings
        @Composable @ReadOnlyComposable
        get() = LocalAetherWallpaper.current

    val chatTextScale: Float
        @Composable @ReadOnlyComposable
        get() = LocalAetherChatTextScale.current

    val ecoMode: Boolean
        @Composable @ReadOnlyComposable
        get() = LocalAetherEcoMode.current
}

/** Picks the default palette for the system dark/light mode. */
fun defaultPaletteFor(darkTheme: Boolean): AetherPalette =
    if (darkTheme) AetherPalette.Night else AetherPalette.Day

/**
 * Root Aether theme for a fixed [palette] (previews, tests, screens that force a look). Optionally blended with
 * Material You on API 31+.
 */
@Composable
fun AetherTheme(
    palette: AetherPalette = defaultPaletteFor(isSystemInDarkTheme()),
    dynamicColor: Boolean = false,
    hapticsEnabled: Boolean = true,
    tactileSoundsEnabled: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colors = remember(palette, dynamicColor, context) {
        val base = AetherColorSchemes.forPalette(palette)
        val seed = if (dynamicColor) DynamicColorBlending.systemSeed(context, palette.isDark) else null
        if (seed == null) base else DynamicColorBlending.blend(base, seed)
    }
    ProvideAetherTheme(
        colors = colors,
        bubbleGeometry = BubbleGeometry(),
        wallpaper = WallpaperSettings(),
        hapticsEnabled = hapticsEnabled,
        tactileSoundsEnabled = tactileSoundsEnabled,
        chatTextScale = ThemePreferences.DEFAULT_CHAT_TEXT_SCALE,
        content = content,
    )
}

/**
 * Root Aether theme driven by persisted [preferences]: mode, palettes, Material You, custom accent hue, bubble
 * radius and wallpaper treatment. Changing preferences re-themes instantly with no Activity recreation.
 */
@Composable
fun AetherTheme(
    preferences: ThemePreferences,
    systemDark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val resolved = remember(preferences, systemDark, context) {
        val dark = ThemeResolver.isDark(preferences, systemDark)
        val seed = if (preferences.useDynamicColor) DynamicColorBlending.systemSeed(context, dark) else null
        ThemeResolver.resolve(preferences, systemDark, seed)
    }
    ProvideAetherTheme(
        colors = resolved.colors,
        bubbleGeometry = resolved.bubbleGeometry,
        wallpaper = resolved.wallpaper,
        hapticsEnabled = resolved.hapticsEnabled,
        tactileSoundsEnabled = resolved.tactileSoundsEnabled,
        chatTextScale = resolved.chatTextScale,
        content = content,
    )
}

/** Collects [repository] and themes [content] with it; [initial] renders until the first read completes. */
@Composable
fun AetherTheme(
    repository: ThemePreferencesRepository,
    initial: ThemePreferences = ThemePreferences(),
    content: @Composable () -> Unit,
) {
    val preferences by repository.preferences.collectAsState(initial)
    AetherTheme(preferences = preferences, content = content)
}

@Composable
private fun ProvideAetherTheme(
    colors: AetherColorScheme,
    bubbleGeometry: BubbleGeometry,
    wallpaper: WallpaperSettings,
    hapticsEnabled: Boolean,
    tactileSoundsEnabled: Boolean,
    chatTextScale: Float,
    content: @Composable () -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale
    val typography = remember(fontScale) { AetherTypography.forFontScale(fontScale) }
    val motion = rememberAetherMotionScheme()
    val haptics = rememberAetherHaptics(hapticsEnabled)
    val soundEffects = rememberAetherSoundEffects(tactileSoundsEnabled)
    CompositionLocalProvider(
        LocalAetherColors provides colors,
        LocalAetherMatter provides remember(colors) { MatterSet.of(colors) },
        LocalAetherTypography provides typography,
        LocalAetherMotion provides motion,
        LocalAetherHaptics provides haptics,
        LocalAetherSoundEffects provides soundEffects,
        LocalAetherBubbleGeometry provides bubbleGeometry,
        LocalAetherWallpaper provides wallpaper,
        LocalAetherChatTextScale provides chatTextScale,
    ) {
        MaterialTheme(
            colorScheme = remember(colors) { colors.toMaterialColorScheme() },
            typography = remember(typography) { typography.toMaterialTypography() },
            content = content,
        )
    }
}
