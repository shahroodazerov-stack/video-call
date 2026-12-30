package com.aether.core.designsystem.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.R

/** Bundled typefaces (SIL OFL 1.1; licenses shipped in `assets/licenses`). */
object AetherFonts {
    /** Pure-Persian UI typeface with built-in Farsi digits (Vazirmatn-UI-FD). */
    val Vazirmatn: FontFamily = FontFamily(
        Font(R.font.vazirmatn_regular, FontWeight.Normal),
        Font(R.font.vazirmatn_medium, FontWeight.Medium),
        Font(R.font.vazirmatn_semibold, FontWeight.SemiBold),
        Font(R.font.vazirmatn_bold, FontWeight.Bold),
    )

    /** Heavy cinema-poster lettering for the few words set large; its thick strokes are what gets inflated. */
    val Lalezar: FontFamily = FontFamily(Font(R.font.lalezar, FontWeight.Normal))

    /** Monospace for code blocks and numeric grids. */
    val JetBrainsMono: FontFamily = FontFamily(
        Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
        Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    )
}

/**
 * Fluid line-height model. Line heights are expressed in `em` so they always scale with the glyphs (no clipping
 * at 200 % font scale), and the ratio itself relaxes towards [MIN_RATIO] as the user's font scale grows, mirroring
 * Android 14 non-linear font scaling: big text needs proportionally less leading to stay readable and compact.
 */
object FluidLineHeight {
    /** Smallest ratio that still clears ascenders/descenders of both bundled families. */
    const val MIN_RATIO = 1.18f
    private const val MAX_SCALE_DELTA = 1f
    private const val TIGHTENING = 0.6f

    fun ratio(baseRatio: Float, fontScale: Float): Float {
        require(baseRatio >= MIN_RATIO) { "Base line-height ratio $baseRatio is below the clip-safe minimum" }
        val progress = ((fontScale - 1f) / MAX_SCALE_DELTA).coerceIn(0f, 1f)
        return (baseRatio - (baseRatio - MIN_RATIO) * progress * TIGHTENING).coerceAtLeast(MIN_RATIO)
    }

    fun lineHeight(baseRatio: Float, fontScale: Float): TextUnit = ratio(baseRatio, fontScale).em
}

/** OpenType feature string for tabular (fixed-width) numerals so timers and timestamps never jitter. */
const val TabularNumerals = "tnum"

/** Aether type ramp. Build with [AetherTypography.forFontScale]. */
@Immutable
data class AetherTypography(
    /** Lettering for `SculptedText`; far too heavy for running text. */
    val sculpted: TextStyle,
    val display: TextStyle,
    val headline: TextStyle,
    val title: TextStyle,
    val titleSmall: TextStyle,
    val body: TextStyle,
    val bodyEmphasis: TextStyle,
    val bodySmall: TextStyle,
    val label: TextStyle,
    val labelSmall: TextStyle,
    val caption: TextStyle,
    /** Bubble timestamps and list times. They never count, so their digits sit naturally: fixed widths leave gaps in Persian. */
    val timestamp: TextStyle,
    /** Live call duration: large tabular numerals. */
    val callTimer: TextStyle,
    /** Inline and block code. */
    val code: TextStyle,
    /** Safety-number grids: monospace, tabular, tracked out. */
    val safetyNumber: TextStyle,
    /** Network telemetry pill: crisp Persian + tabular numerals. */
    val telemetry: TextStyle,
    val fontScale: Float,
) {
    fun toMaterialTypography(): Typography = Typography(
        displayLarge = display,
        displayMedium = display,
        displaySmall = headline,
        headlineLarge = headline,
        headlineMedium = headline,
        headlineSmall = title,
        titleLarge = title,
        titleMedium = titleSmall,
        titleSmall = titleSmall,
        bodyLarge = body,
        bodyMedium = bodySmall,
        bodySmall = caption,
        labelLarge = label,
        labelMedium = labelSmall,
        labelSmall = labelSmall,
    )

    companion object {
        private val lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        )
        private val platformStyle = PlatformTextStyle(includeFontPadding = false)

        private fun style(
            family: FontFamily,
            weight: FontWeight,
            size: Float,
            ratio: Float,
            fontScale: Float,
            letterSpacing: TextUnit = 0.em,
            features: String? = null,
        ) = TextStyle(
            fontFamily = family,
            fontWeight = weight,
            fontSize = size.sp,
            lineHeight = FluidLineHeight.lineHeight(ratio, fontScale),
            letterSpacing = letterSpacing,
            fontFeatureSettings = features,
            lineHeightStyle = lineHeightStyle,
            platformStyle = platformStyle,
        )

        /** Builds the ramp for the current user font scale (`LocalDensity.current.fontScale`). */
        fun forFontScale(fontScale: Float = 1f): AetherTypography {
            val sans = AetherFonts.Vazirmatn
            val mono = AetherFonts.JetBrainsMono
            val poster = AetherFonts.Lalezar
            return AetherTypography(
                sculpted = style(poster, FontWeight.Normal, 46f, 1.30f, fontScale),
                display = style(poster, FontWeight.Normal, 34f, 1.30f, fontScale),
                headline = style(sans, FontWeight.Bold, 24f, 1.38f, fontScale),
                title = style(sans, FontWeight.Bold, 18f, 1.38f, fontScale),
                titleSmall = style(sans, FontWeight.SemiBold, 16f, 1.40f, fontScale),
                body = style(sans, FontWeight.Normal, 16f, 1.48f, fontScale),
                bodyEmphasis = style(sans, FontWeight.Medium, 16f, 1.48f, fontScale),
                bodySmall = style(sans, FontWeight.Normal, 14f, 1.45f, fontScale),
                label = style(sans, FontWeight.Medium, 14f, 1.38f, fontScale, 0.em),
                labelSmall = style(sans, FontWeight.Medium, 12f, 1.36f, fontScale, 0.em),
                caption = style(sans, FontWeight.Normal, 12f, 1.36f, fontScale, 0.em),
                timestamp = style(sans, FontWeight.Medium, 11f, 1.32f, fontScale),
                callTimer = style(poster, FontWeight.Normal, 32f, 1.25f, fontScale, 0.em, TabularNumerals),
                code = style(mono, FontWeight.Normal, 14f, 1.5f, fontScale),
                safetyNumber = style(sans, FontWeight.Medium, 18f, 1.5f, fontScale, 0.04.em, TabularNumerals),
                telemetry = style(sans, FontWeight.Medium, 12f, 1.35f, fontScale, 0.em, TabularNumerals),
                fontScale = fontScale,
            )
        }
    }
}
