package com.aether.core.designsystem.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * Semantic colour tokens for every Aether surface. Components never reference raw hex values, only these roles, so
 * all five palettes, dynamic Material You blends and custom accent hues flow through one type.
 *
 * The palettes hold almost no colour on purpose: colour in Aether comes from light interfering in the soap film
 * ([filmThickness]), and flat hues are kept for meaning (errors, presence, read receipts).
 */
@Immutable
data class AetherColorScheme(
    val palette: AetherPalette,
    val isDark: Boolean,
    /** Window background behind all content. */
    val canvas: Color,
    /** Quiet surface that groups things. */
    val surface: Color,
    /** Floating surface: menus, sheets, docks. */
    val surfaceElevated: Color,
    /** Smoked glass laid over live video and photos (alpha encodes the translucency). */
    val surfaceGlass: Color,
    /** Thin dividers. */
    val hairline: Color,
    /** Primary ink for body text and icons. */
    val ink: Color,
    /** Secondary ink for supporting text (still AA on canvas and surfaces). */
    val inkSecondary: Color,
    /** Tertiary ink for disabled glyphs and placeholders (non-text contrast only). */
    val inkTertiary: Color,
    /** Your messages, the primary button and everything switched on. */
    val outgoingBubble: Color,
    val onOutgoingBubble: Color,
    val onOutgoingBubbleSecondary: Color,
    /** Renders [outgoingBubble] as translucent gel instead of an opaque skin. */
    val outgoingGel: Boolean,
    val incomingBubble: Color,
    val onIncomingBubble: Color,
    val onIncomingBubbleSecondary: Color,
    /** Read-receipt tick rendered on top of outgoing bubbles. */
    val tickRead: Color,
    /** Round controls and secondary buttons. */
    val control: Color,
    val onControl: Color,
    /** Floor of everything that is filled in: text fields, tracks, meters. */
    val well: Color,
    val accent: Color,
    val onAccent: Color,
    val alert: Color,
    val onAlert: Color,
    val error: Color,
    val onError: Color,
    /** Gel of actions that end or destroy something. */
    val danger: Color,
    /** Gel of the answer button. */
    val accept: Color,
    /** Glyphs on [danger] and [accept]. */
    val onSignal: Color,
    val online: Color,
    val closeFriends: Color,
    val scrim: Color,
    val shimmerBase: Color,
    val shimmerHighlight: Color,
    /** Resting thickness of the soap film in micrometres. */
    val filmThickness: Float,
)

/** Factory for the five palettes. */
object AetherColorSchemes {

    fun forPalette(palette: AetherPalette, highContrastBubbles: Boolean = false): AetherColorScheme = when (palette) {
        AetherPalette.Night -> night
        AetherPalette.Black -> black
        AetherPalette.Day -> if (highContrastBubbles) dayHighContrast else day
        AetherPalette.Pistachio -> pistachio
        AetherPalette.Pomegranate -> pomegranate
    }

    val night = AetherColorScheme(
        palette = AetherPalette.Night,
        isDark = true,
        canvas = Color(0xFF0E0E10),
        surface = Color(0xFF19191B),
        surfaceElevated = Color(0xFF232326),
        surfaceGlass = Color(0xFF0E0E10).copy(alpha = 0.74f),
        hairline = Color(0xFF2B2B2F),
        ink = Color(0xFFF4F2ED),
        inkSecondary = Color(0xFF9F9DA4),
        inkTertiary = Color(0xFF6A686F),
        outgoingBubble = Color(0xFFF1EEE8),
        onOutgoingBubble = Color(0xFF131315),
        onOutgoingBubbleSecondary = Color(0xFF5A585E),
        outgoingGel = false,
        incomingBubble = Color(0xFF212124),
        onIncomingBubble = Color(0xFFF4F2ED),
        onIncomingBubbleSecondary = Color(0xFFA6A4AB),
        tickRead = Color(0xFF1C55D8),
        control = Color(0xFF242428),
        onControl = Color(0xFFEFECE5),
        well = Color(0xFF1B1B1E),
        accent = Color(0xFFF1EEE8),
        onAccent = Color(0xFF131315),
        alert = Color(0xFFF3B24C),
        onAlert = Color(0xFF1C1204),
        error = Color(0xFFFF8A80),
        onError = Color(0xFF2A0504),
        danger = Color(0xFFD3142E),
        accept = Color(0xFF178A49),
        onSignal = Color(0xFFFFFFFF),
        online = Color(0xFF4ED08A),
        closeFriends = Color(0xFF4ED08A),
        scrim = Color(0xFF000000).copy(alpha = 0.62f),
        shimmerBase = Color(0xFF1A1A1D),
        shimmerHighlight = Color(0xFF2A2A2E),
        filmThickness = 0.42f,
    )

    val black = AetherColorScheme(
        palette = AetherPalette.Black,
        isDark = true,
        canvas = Color(0xFF000000),
        surface = Color(0xFF101012),
        surfaceElevated = Color(0xFF1A1A1D),
        surfaceGlass = Color(0xFF000000).copy(alpha = 0.74f),
        hairline = Color(0xFF232326),
        ink = Color(0xFFF4F2ED),
        inkSecondary = Color(0xFF9B99A0),
        inkTertiary = Color(0xFF646269),
        outgoingBubble = Color(0xFFEAE7E1),
        onOutgoingBubble = Color(0xFF101012),
        onOutgoingBubbleSecondary = Color(0xFF56545A),
        outgoingGel = false,
        incomingBubble = Color(0xFF18181B),
        onIncomingBubble = Color(0xFFF4F2ED),
        onIncomingBubbleSecondary = Color(0xFFA19FA6),
        tickRead = Color(0xFF1C55D8),
        control = Color(0xFF1B1B1E),
        onControl = Color(0xFFEFECE5),
        well = Color(0xFF131316),
        accent = Color(0xFFEAE7E1),
        onAccent = Color(0xFF101012),
        alert = Color(0xFFF3B24C),
        onAlert = Color(0xFF1C1204),
        error = Color(0xFFFF8A80),
        onError = Color(0xFF2A0504),
        danger = Color(0xFFD3142E),
        accept = Color(0xFF178A49),
        onSignal = Color(0xFFFFFFFF),
        online = Color(0xFF4ED08A),
        closeFriends = Color(0xFF4ED08A),
        scrim = Color(0xFF000000).copy(alpha = 0.76f),
        shimmerBase = Color(0xFF111113),
        shimmerHighlight = Color(0xFF202023),
        filmThickness = 0.42f,
    )

    val day = AetherColorScheme(
        palette = AetherPalette.Day,
        isDark = false,
        canvas = Color(0xFFE9E8E4),
        surface = Color(0xFFF1F0ED),
        surfaceElevated = Color(0xFFF8F7F5),
        surfaceGlass = Color(0xFFF1F0ED).copy(alpha = 0.82f),
        hairline = Color(0xFFD5D3CD),
        ink = Color(0xFF141416),
        inkSecondary = Color(0xFF5A5956),
        inkTertiary = Color(0xFF9A9892),
        outgoingBubble = Color(0xFF151517),
        onOutgoingBubble = Color(0xFFF5F3EE),
        onOutgoingBubbleSecondary = Color(0xFFB0AEAA),
        outgoingGel = false,
        incomingBubble = Color(0xFFF6F4F1),
        onIncomingBubble = Color(0xFF141416),
        onIncomingBubbleSecondary = Color(0xFF5F5E5B),
        tickRead = Color(0xFF8FB6FF),
        control = Color(0xFFF3F1EE),
        onControl = Color(0xFF141416),
        well = Color(0xFFDAD8D2),
        accent = Color(0xFF151517),
        onAccent = Color(0xFFF5F3EE),
        alert = Color(0xFF8A5208),
        onAlert = Color(0xFFFFFFFF),
        error = Color(0xFFB3261E),
        onError = Color(0xFFFFFFFF),
        danger = Color(0xFFCF122B),
        accept = Color(0xFF17804A),
        onSignal = Color(0xFFFFFFFF),
        online = Color(0xFF138046),
        closeFriends = Color(0xFF138046),
        scrim = Color(0xFF141416).copy(alpha = 0.34f),
        shimmerBase = Color(0xFFDFDDD8),
        shimmerHighlight = Color(0xFFF4F2EF),
        filmThickness = 0.40f,
    )

    /** Day with pure black messages and white text for the strongest reading contrast. */
    val dayHighContrast = day.copy(
        outgoingBubble = Color(0xFF000000),
        onOutgoingBubble = Color(0xFFFFFFFF),
        onOutgoingBubbleSecondary = Color(0xFFD6D4D0),
        tickRead = Color(0xFFA9C7FF),
    )

    val pistachio = AetherColorScheme(
        palette = AetherPalette.Pistachio,
        isDark = true,
        canvas = Color(0xFF0D110B),
        surface = Color(0xFF171C14),
        surfaceElevated = Color(0xFF20271B),
        surfaceGlass = Color(0xFF0D110B).copy(alpha = 0.74f),
        hairline = Color(0xFF2A3224),
        ink = Color(0xFFF1F4E8),
        inkSecondary = Color(0xFFA3AD95),
        inkTertiary = Color(0xFF69735D),
        outgoingBubble = Color(0xFFCBDC94),
        onOutgoingBubble = Color(0xFF12180B),
        onOutgoingBubbleSecondary = Color(0xFF44512B),
        outgoingGel = false,
        incomingBubble = Color(0xFF1E251A),
        onIncomingBubble = Color(0xFFF1F4E8),
        onIncomingBubbleSecondary = Color(0xFFA8B29A),
        tickRead = Color(0xFF1A4FC4),
        control = Color(0xFF222A1D),
        onControl = Color(0xFFE9F0D8),
        well = Color(0xFF192015),
        accent = Color(0xFFCBDC94),
        onAccent = Color(0xFF12180B),
        alert = Color(0xFFF0B65A),
        onAlert = Color(0xFF1C1204),
        error = Color(0xFFFF9A8C),
        onError = Color(0xFF2A0504),
        danger = Color(0xFFD3142E),
        accept = Color(0xFF178A49),
        onSignal = Color(0xFFFFFFFF),
        online = Color(0xFF8FD94F),
        closeFriends = Color(0xFF8FD94F),
        scrim = Color(0xFF000000).copy(alpha = 0.62f),
        shimmerBase = Color(0xFF181E15),
        shimmerHighlight = Color(0xFF283022),
        filmThickness = 0.35f,
    )

    val pomegranate = AetherColorScheme(
        palette = AetherPalette.Pomegranate,
        isDark = false,
        canvas = Color(0xFFF2E8DD),
        surface = Color(0xFFF8F1E9),
        surfaceElevated = Color(0xFFFCF7F1),
        surfaceGlass = Color(0xFFF8F1E9).copy(alpha = 0.82f),
        hairline = Color(0xFFE0D1C2),
        ink = Color(0xFF2A0D12),
        inkSecondary = Color(0xFF6F4B49),
        inkTertiary = Color(0xFFAE948B),
        outgoingBubble = Color(0xFFA90F2B),
        onOutgoingBubble = Color(0xFFFFF7F2),
        onOutgoingBubbleSecondary = Color(0xFFFFD8D4),
        outgoingGel = true,
        incomingBubble = Color(0xFFFBF5EE),
        onIncomingBubble = Color(0xFF2A0D12),
        onIncomingBubbleSecondary = Color(0xFF724E4C),
        tickRead = Color(0xFFFFFFFF),
        control = Color(0xFFF9F2EA),
        onControl = Color(0xFF2A0D12),
        well = Color(0xFFE4D6C8),
        accent = Color(0xFFA90F2B),
        onAccent = Color(0xFFFFF7F2),
        alert = Color(0xFF8A5208),
        onAlert = Color(0xFFFFFFFF),
        error = Color(0xFF9C1C12),
        onError = Color(0xFFFFFFFF),
        danger = Color(0xFFCF122B),
        accept = Color(0xFF17804A),
        onSignal = Color(0xFFFFFFFF),
        online = Color(0xFF138046),
        closeFriends = Color(0xFF138046),
        scrim = Color(0xFF2A0D12).copy(alpha = 0.36f),
        shimmerBase = Color(0xFFEADFD3),
        shimmerHighlight = Color(0xFFF9F2EA),
        filmThickness = 0.31f,
    )

    val all: ImmutableList<AetherColorScheme> =
        persistentListOf(night, black, day, dayHighContrast, pistachio, pomegranate)
}
