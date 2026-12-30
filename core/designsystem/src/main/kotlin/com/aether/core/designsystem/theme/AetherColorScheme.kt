package com.aether.core.designsystem.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * Semantic color tokens for every Aether surface. Components never reference raw hex values, only these roles,
 * so all five palettes, dynamic Material You blends and custom accent hues flow through one type.
 */
@Immutable
data class AetherColorScheme(
    val palette: AetherPalette,
    val isDark: Boolean,
    /** Window background behind all content. */
    val canvas: Color,
    /** Opaque card / list surface. */
    val surface: Color,
    /** Raised opaque surface (menus, sheets on API 26–30). */
    val surfaceElevated: Color,
    /** Frosted glass tint drawn over a blurred backdrop (alpha encodes the spec'd translucency). */
    val surfaceGlass: Color,
    /** 1dp hairline borders and dividers. */
    val hairline: Color,
    /** Primary ink for body text and icons. */
    val ink: Color,
    /** Secondary ink for supporting text (still AA on canvas and surfaces). */
    val inkSecondary: Color,
    /** Tertiary ink for disabled glyphs and placeholders (non-text contrast only). */
    val inkTertiary: Color,
    val outgoingBubbleStart: Color,
    val outgoingBubbleEnd: Color,
    val onOutgoingBubble: Color,
    val onOutgoingBubbleSecondary: Color,
    val incomingBubble: Color,
    val onIncomingBubble: Color,
    val onIncomingBubbleSecondary: Color,
    /** Read-receipt tick color rendered on top of outgoing bubbles. */
    val tickRead: Color,
    val accent: Color,
    val onAccent: Color,
    val alert: Color,
    val onAlert: Color,
    val error: Color,
    val onError: Color,
    val online: Color,
    val storyRingStart: Color,
    val storyRingEnd: Color,
    val storySeen: Color,
    val closeFriends: Color,
    val scrim: Color,
    val shimmerBase: Color,
    val shimmerHighlight: Color,
    /** Four control colors for the procedural mesh wallpaper (Phase 027). */
    val meshColors: ImmutableList<Color>,
    /** Brushed metallic rim light for 3D bevels and specular edge highlights. */
    val specularHighlight: Color = Color(0xFFD8BF92),
    /** Optical crystal floor glow and tactile caustic highlight color. */
    val causticGlow: Color = Color(0xFF1CB8B8),
    /** Subtle top-start ceramic chamfer highlight (alpha encodes translucency). */
    val ceramicBevelLight: Color = Color(0xFFE8DCC6).copy(alpha = 0.22f),
    /** Subtle bottom-end recessed ceramic bevel shadow (alpha encodes translucency). */
    val ceramicBevelShadow: Color = Color(0xFF040609).copy(alpha = 0.62f),
    /** Sculpted ruby orb color for call hang-up and destructive hardware controls. */
    val rubyDanger: Color = Color(0xFFE5484D),
) {
    /** Diagonal outgoing bubble fill. */
    val outgoingBubbleBrush: Brush
        get() = Brush.linearGradient(listOf(outgoingBubbleStart, outgoingBubbleEnd))

    /** Sweep colors for an unseen story halo. */
    val storyRingColors: ImmutableList<Color>
        get() = persistentListOf(storyRingStart, storyRingEnd, storyRingStart)
}

/** Factory for the five handcrafted ceramic and gemstone palettes. */
object AetherColorSchemes {

    fun forPalette(palette: AetherPalette, highContrastBubbles: Boolean = false): AetherColorScheme = when (palette) {
        AetherPalette.ObsidianVelvet -> obsidianVelvet
        AetherPalette.AmoledPitch -> amoledPitch
        AetherPalette.PorcelainStudio -> if (highContrastBubbles) porcelainStudioHighContrast else porcelainStudio
        AetherPalette.BotanicalDusk -> botanicalDusk
        AetherPalette.SolarWarmth -> solarWarmth
    }

    val obsidianVelvet = AetherColorScheme(
        palette = AetherPalette.ObsidianVelvet,
        isDark = true,
        canvas = Color(0xFF0B0E12),
        surface = Color(0xFF141820),
        surfaceElevated = Color(0xFF1B212C),
        surfaceGlass = Color(0xFF131820).copy(alpha = 0.80f),
        hairline = Color(0xFF28303D),
        ink = Color(0xFFF4F1EA),
        inkSecondary = Color(0xFFA6ABB5),
        inkTertiary = Color(0xFF6B7280),
        outgoingBubbleStart = Color(0xFF0B6D73),
        outgoingBubbleEnd = Color(0xFF128086),
        onOutgoingBubble = Color(0xFFFFFFFF),
        onOutgoingBubbleSecondary = Color(0xFFE6FFFE),
        incomingBubble = Color(0xFF171C26),
        onIncomingBubble = Color(0xFFF4F1EA),
        onIncomingBubbleSecondary = Color(0xFFA6ABB5),
        tickRead = Color(0xFFF5E6C8),
        accent = Color(0xFF1CB8B8),
        onAccent = Color(0xFF061618),
        alert = Color(0xFFD8BF92),
        onAlert = Color(0xFF0B0E12),
        error = Color(0xFFF87171),
        onError = Color(0xFF0B0E12),
        online = Color(0xFF2DD4BF),
        storyRingStart = Color(0xFFE5CFA0),
        storyRingEnd = Color(0xFF1CB8B8),
        storySeen = Color(0xFF333B4A),
        closeFriends = Color(0xFF2DD4BF),
        scrim = Color(0xFF000000).copy(alpha = 0.58f),
        shimmerBase = Color(0xFF141922),
        shimmerHighlight = Color(0xFF222936),
        meshColors = persistentListOf(Color(0xFF0B0E12), Color(0xFF0E262B), Color(0xFF1A1E29), Color(0xFF1E1A14)),
        specularHighlight = Color(0xFFD8BF92),
        causticGlow = Color(0xFF1CB8B8),
        ceramicBevelLight = Color(0xFFE8DCC6).copy(alpha = 0.22f),
        ceramicBevelShadow = Color(0xFF040609).copy(alpha = 0.62f),
        rubyDanger = Color(0xFFE5484D),
    )

    val amoledPitch = AetherColorScheme(
        palette = AetherPalette.AmoledPitch,
        isDark = true,
        canvas = Color(0xFF000000),
        surface = Color(0xFF0D1016),
        surfaceElevated = Color(0xFF141922),
        surfaceGlass = Color(0xFF0D1016).copy(alpha = 0.86f),
        hairline = Color(0xFF222936),
        ink = Color(0xFFF5F3EE),
        inkSecondary = Color(0xFFA3A8B2),
        inkTertiary = Color(0xFF666D7A),
        outgoingBubbleStart = Color(0xFF09656B),
        outgoingBubbleEnd = Color(0xFF10787E),
        onOutgoingBubble = Color(0xFFFFFFFF),
        onOutgoingBubbleSecondary = Color(0xFFE6FFFE),
        incomingBubble = Color(0xFF0D1016),
        onIncomingBubble = Color(0xFFF5F3EE),
        onIncomingBubbleSecondary = Color(0xFFA3A8B2),
        tickRead = Color(0xFFF5E6C8),
        accent = Color(0xFF22C7C7),
        onAccent = Color(0xFF000000),
        alert = Color(0xFFD8BF92),
        onAlert = Color(0xFF000000),
        error = Color(0xFFF87171),
        onError = Color(0xFF000000),
        online = Color(0xFF2DD4BF),
        storyRingStart = Color(0xFFDFCA9B),
        storyRingEnd = Color(0xFF1CB8B8),
        storySeen = Color(0xFF252B36),
        closeFriends = Color(0xFF2DD4BF),
        scrim = Color(0xFF000000).copy(alpha = 0.74f),
        shimmerBase = Color(0xFF0A0D12),
        shimmerHighlight = Color(0xFF181E28),
        meshColors = persistentListOf(Color(0xFF000000), Color(0xFF081B1F), Color(0xFF0C1018), Color(0xFF14110B)),
        specularHighlight = Color(0xFFC9B48B),
        causticGlow = Color(0xFF1CB8B8),
        ceramicBevelLight = Color(0xFFDCD3C2).copy(alpha = 0.18f),
        ceramicBevelShadow = Color(0xFF000000).copy(alpha = 0.74f),
        rubyDanger = Color(0xFFE5484D),
    )

    val porcelainStudio = AetherColorScheme(
        palette = AetherPalette.PorcelainStudio,
        isDark = false,
        canvas = Color(0xFFF6F4EF),
        surface = Color(0xFFFFFFFF),
        surfaceElevated = Color(0xFFFFFFFF),
        surfaceGlass = Color(0xFFFFFFFF).copy(alpha = 0.80f),
        hairline = Color(0xFFE3DED4),
        ink = Color(0xFF12161E),
        inkSecondary = Color(0xFF495260),
        inkTertiary = Color(0xFF8B93A1),
        outgoingBubbleStart = Color(0xFFD6F0EE),
        outgoingBubbleEnd = Color(0xFFC2E6E4),
        onOutgoingBubble = Color(0xFF09363A),
        onOutgoingBubbleSecondary = Color(0xFF0D4C52),
        incomingBubble = Color(0xFFFFFFFF),
        onIncomingBubble = Color(0xFF12161E),
        onIncomingBubbleSecondary = Color(0xFF495260),
        tickRead = Color(0xFF0A6066),
        accent = Color(0xFF0B7878),
        onAccent = Color(0xFFFFFFFF),
        alert = Color(0xFF9A671F),
        onAlert = Color(0xFFFFFFFF),
        error = Color(0xFFB91C1C),
        onError = Color(0xFFFFFFFF),
        online = Color(0xFF0A7B67),
        storyRingStart = Color(0xFFC59B57),
        storyRingEnd = Color(0xFF0F9494),
        storySeen = Color(0xFFD4CFC5),
        closeFriends = Color(0xFF0A7B67),
        scrim = Color(0xFF12161E).copy(alpha = 0.30f),
        shimmerBase = Color(0xFFEDEAE3),
        shimmerHighlight = Color(0xFFFFFFFF),
        meshColors = persistentListOf(Color(0xFFF6F4EF), Color(0xFFD9F0EE), Color(0xFFF3E9D8), Color(0xFFE4EFEF)),
        specularHighlight = Color(0xFFB8955A),
        causticGlow = Color(0xFF0F9494),
        ceramicBevelLight = Color(0xFFFFFFFF).copy(alpha = 0.90f),
        ceramicBevelShadow = Color(0xFF12161E).copy(alpha = 0.14f),
        rubyDanger = Color(0xFFE5484D),
    )

    /** Porcelain with deep obsidian-teal (`#0C3D42` -> `#145359`) high-contrast outgoing bubbles. */
    val porcelainStudioHighContrast = porcelainStudio.copy(
        outgoingBubbleStart = Color(0xFF0C3D42),
        outgoingBubbleEnd = Color(0xFF145359),
        onOutgoingBubble = Color(0xFFF8FAFC),
        onOutgoingBubbleSecondary = Color(0xFFE2F4F4),
        tickRead = Color(0xFFF5E6C8),
    )

    val botanicalDusk = AetherColorScheme(
        palette = AetherPalette.BotanicalDusk,
        isDark = true,
        canvas = Color(0xFF091311),
        surface = Color(0xFF11221E),
        surfaceElevated = Color(0xFF172D28),
        surfaceGlass = Color(0xFF11221E).copy(alpha = 0.82f),
        hairline = Color(0xFF213A34),
        ink = Color(0xFFEEF6F2),
        inkSecondary = Color(0xFFA4C2B9),
        inkTertiary = Color(0xFF5E7E75),
        outgoingBubbleStart = Color(0xFF0B6E63),
        outgoingBubbleEnd = Color(0xFF108074),
        onOutgoingBubble = Color(0xFFFFFFFF),
        onOutgoingBubbleSecondary = Color(0xFFE6FFF9),
        incomingBubble = Color(0xFF11221E),
        onIncomingBubble = Color(0xFFEEF6F2),
        onIncomingBubbleSecondary = Color(0xFFA4C2B9),
        tickRead = Color(0xFFF3E4C6),
        accent = Color(0xFF34D1B8),
        onAccent = Color(0xFF061613),
        alert = Color(0xFFD5BD88),
        onAlert = Color(0xFF091311),
        error = Color(0xFFFCA5A5),
        onError = Color(0xFF091311),
        online = Color(0xFF34D1B8),
        storyRingStart = Color(0xFFC8B07A),
        storyRingEnd = Color(0xFF18B89E),
        storySeen = Color(0xFF28443D),
        closeFriends = Color(0xFF2DD4BF),
        scrim = Color(0xFF000000).copy(alpha = 0.58f),
        shimmerBase = Color(0xFF0E1D19),
        shimmerHighlight = Color(0xFF1B322C),
        meshColors = persistentListOf(Color(0xFF091311), Color(0xFF0E342D), Color(0xFF1C241B), Color(0xFF181A12)),
        specularHighlight = Color(0xFFC8B07A),
        causticGlow = Color(0xFF18B89E),
        ceramicBevelLight = Color(0xFFDCEBE4).copy(alpha = 0.20f),
        ceramicBevelShadow = Color(0xFF030A08).copy(alpha = 0.62f),
        rubyDanger = Color(0xFFE5484D),
    )

    val solarWarmth = AetherColorScheme(
        palette = AetherPalette.SolarWarmth,
        isDark = false,
        canvas = Color(0xFFF9F4EC),
        surface = Color(0xFFFFFDF9),
        surfaceElevated = Color(0xFFFFFDF9),
        surfaceGlass = Color(0xFFFFFDF9).copy(alpha = 0.80f),
        hairline = Color(0xFFE8DCCB),
        ink = Color(0xFF1C1713),
        inkSecondary = Color(0xFF564E46),
        inkTertiary = Color(0xFFA2978D),
        outgoingBubbleStart = Color(0xFFB84414),
        outgoingBubbleEnd = Color(0xFF94350E),
        onOutgoingBubble = Color(0xFFFFFFFF),
        onOutgoingBubbleSecondary = Color(0xFFFFF7F0),
        incomingBubble = Color(0xFFFFFDF9),
        onIncomingBubble = Color(0xFF1C1713),
        onIncomingBubbleSecondary = Color(0xFF564E46),
        tickRead = Color(0xFFFEF3C7),
        accent = Color(0xFFA34D12),
        onAccent = Color(0xFFFFFFFF),
        alert = Color(0xFF9B5210),
        onAlert = Color(0xFFFFFFFF),
        error = Color(0xFFB91C1C),
        onError = Color(0xFFFFFFFF),
        online = Color(0xFF15783C),
        storyRingStart = Color(0xFFC68B59),
        storyRingEnd = Color(0xFFD97736),
        storySeen = Color(0xFFD5C9BA),
        closeFriends = Color(0xFF15783C),
        scrim = Color(0xFF1C1713).copy(alpha = 0.32f),
        shimmerBase = Color(0xFFF0E8DC),
        shimmerHighlight = Color(0xFFFFFDF9),
        meshColors = persistentListOf(Color(0xFFF9F4EC), Color(0xFFF5D8BA), Color(0xFFF3E2C8), Color(0xFFEFE6D6)),
        specularHighlight = Color(0xFFC68B59),
        causticGlow = Color(0xFFD97736),
        ceramicBevelLight = Color(0xFFFFFDF9).copy(alpha = 0.90f),
        ceramicBevelShadow = Color(0xFF2B2118).copy(alpha = 0.15f),
        rubyDanger = Color(0xFFE5484D),
    )

    val all: ImmutableList<AetherColorScheme> =
        persistentListOf(obsidianVelvet, amoledPitch, porcelainStudio, porcelainStudioHighContrast, botanicalDusk, solarWarmth)
}
