package com.aether.feature.stories.common

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.aether.core.sync.stories.StoryStyle
import com.aether.feature.stories.R
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Text-card fonts offered by the studio; the key travels in [StoryStyle.font]. */
enum class StoryFont(val key: String, @StringRes val label: Int) {
    Modern("modern", R.string.studio_font_modern),
    Serif("serif", R.string.studio_font_serif),
    Mono("mono", R.string.studio_font_mono),
    Bold("bold", R.string.studio_font_bold),
    ;

    companion object {
        fun of(key: String?): StoryFont = entries.firstOrNull { it.key == key } ?: Modern
    }
}

/** Painted backdrops for text cards: the shaded floor first, then the lit wall (ARGB). */
enum class StoryGradient(@StringRes val label: Int, val stops: List<Long>) {
    Redbud(R.string.studio_wall_redbud, listOf(0xFF2A1233, 0xFF8A4A86)),
    Pomegranate(R.string.studio_wall_pomegranate, listOf(0xFF4A0A1C, 0xFFC4324A)),
    Pistachio(R.string.studio_wall_pistachio, listOf(0xFF22361D, 0xFF7A9650)),
    Ink(R.string.studio_wall_ink, listOf(0xFF0B0D14, 0xFF3B4460)),
    Saffron(R.string.studio_wall_saffron, listOf(0xFF6E2D08, 0xFFC87A16)),
    ;

    val colors: ImmutableList<Color> get() = stops.map { Color(it.toInt()) }.toImmutableList()

    fun style(font: StoryFont): StoryStyle = StoryStyle(font.key, stops.map { it.toInt() })
}

/** Decoded text-card style for rendering. */
@Immutable
data class StoryCardStyle(val font: StoryFont, val gradient: ImmutableList<Color>) {
    companion object {
        val Default = StoryCardStyle(StoryFont.Modern, StoryGradient.Redbud.colors)

        fun of(spec: String?): StoryCardStyle {
            val style = StoryStyle.decode(spec) ?: return Default
            val colors = style.gradient.map { Color(it) }
            val gradient = if (colors.size == 1) persistentListOf(colors[0], colors[0]) else colors.toImmutableList()
            return StoryCardStyle(StoryFont.of(style.font), gradient)
        }
    }
}
