package com.aether.feature.settings.appearance

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Dent
import com.aether.core.designsystem.theme.AetherChatThemeOverride
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.ChatThemeOverride
import com.aether.core.designsystem.wallpaper.FilmWallpaper
import com.aether.feature.settings.R
import com.aether.feature.settings.theme.ChatPreviewPane
import com.aether.feature.settings.theme.ColourDrop
import com.aether.feature.settings.theme.LookOption
import com.aether.feature.settings.theme.PaletteWorld
import com.aether.feature.settings.theme.WallpaperGallery
import com.aether.feature.settings.theme.labelRes
import com.aether.feature.settings.ui.SettingsMargin
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

@Composable
fun ChatAppearanceRoute(onBack: () -> Unit, viewModel: ChatAppearanceViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ChatAppearanceScreen(
        state = state,
        onBack = onBack,
        onPalette = viewModel::setPalette,
        onGradient = viewModel::setGradient,
        onWallpaper = viewModel::setWallpaper,
        onReset = viewModel::reset,
    )
}

/** Maps the persisted per-chat override to the design-system override (the chat screen does the same). */
internal fun ChatAppearanceUiState.toOverride(): ChatThemeOverride = ChatThemeOverride(
    palette = palette,
    outgoingStart = customGradient?.let { Color(it.startArgb) },
    outgoingEnd = customGradient?.let { Color(it.endArgb) },
    wallpaper = wallpaper,
)

@Composable
fun ChatAppearanceScreen(
    state: ChatAppearanceUiState,
    onBack: () -> Unit,
    onPalette: (AetherPalette?) -> Unit,
    onGradient: (GradientPreset?) -> Unit,
    onWallpaper: (FilmWallpaper?) -> Unit,
    onReset: () -> Unit,
) {
    val appDefault = stringResource(R.string.settings_chat_appearance_app_default)
    SettingsScreenScaffold(
        title = state.chatTitle?.let { stringResource(R.string.settings_chat_appearance_title_named, it) }
            ?: stringResource(R.string.settings_chat_appearance_title),
        onBack = onBack,
    ) {
        item(key = "preview") {
            // Overrides switch instantly: the preview is re-themed on the very next frame, crossfading the pane.
            Crossfade(targetState = state.toOverride(), animationSpec = AetherTheme.motion.fade(), label = "chat-preview") { override ->
                AetherChatThemeOverride(override) {
                    ChatPreviewPane(
                        stringResource(R.string.settings_chat_appearance_preview),
                        Modifier.fillMaxWidth().padding(horizontal = SettingsMargin),
                    )
                }
            }
        }
        item(key = "palette") {
            SettingsSection(title = stringResource(R.string.settings_chat_appearance_theme)) {
                SwatchRow(
                    options = PALETTE_OPTIONS,
                    selected = state.palette,
                    key = { it?.name ?: "default" },
                    label = { palette -> palette?.let { stringResource(it.labelRes()) } ?: appDefault },
                    onSelect = onPalette,
                    tag = { "appearance-palette-${it?.name ?: "default"}" },
                ) { palette, press ->
                    if (palette == null) ColourDrop(null, press) else PaletteWorld(palette, press, size = 72.dp)
                }
            }
        }
        item(key = "gradient") {
            SettingsSection(title = stringResource(R.string.settings_chat_appearance_bubble_color)) {
                SwatchRow(
                    options = GRADIENT_OPTIONS,
                    selected = state.gradient,
                    key = { it?.name ?: "default" },
                    label = { preset -> preset?.let { stringResource(it.labelRes()) } ?: appDefault },
                    onSelect = onGradient,
                    tag = { "appearance-gradient-${it?.name ?: "default"}" },
                ) { preset, press -> ColourDrop(preset?.let { Color(it.start) }, press) }
            }
        }
        item(key = "wallpaper") {
            SettingsSection(title = stringResource(R.string.settings_chat_appearance_wallpaper)) {
                WallpaperGallery(selected = state.wallpaper, onSelect = onWallpaper, appDefaultLabel = appDefault)
            }
        }
        item(key = "reset") {
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_chat_appearance_reset),
                onClick = onReset,
                enabled = !state.isDefault,
                modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsMargin),
            )
        }
    }
}

internal fun GradientPreset.labelRes(): Int = when (this) {
    GradientPreset.Sapphire -> R.string.settings_gradient_sapphire
    GradientPreset.Jade -> R.string.settings_gradient_jade
    GradientPreset.Rose -> R.string.settings_gradient_rose
    GradientPreset.Amber -> R.string.settings_gradient_amber
    GradientPreset.Violet -> R.string.settings_gradient_violet
    GradientPreset.Graphite -> R.string.settings_gradient_graphite
}

/** A single choice among looks that lie side by side. */
@Composable
private fun <T> SwatchRow(
    options: ImmutableList<T>,
    selected: T,
    key: (T) -> String,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    tag: (T) -> String,
    look: @Composable (T, Dent) -> Unit,
) {
    LazyRow(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        items(options, key = key) { option ->
            LookOption(
                label = label(option),
                selected = option == selected,
                onSelect = { onSelect(option) },
                tag = tag(option),
                width = 84.dp,
            ) { press -> look(option, press) }
        }
    }
}

/** `null` first: the "app default" swatch. */
private val PALETTE_OPTIONS: ImmutableList<AetherPalette?> =
    (listOf<AetherPalette?>(null) + AetherPalette.entries).toImmutableList()
private val GRADIENT_OPTIONS: ImmutableList<GradientPreset?> =
    (listOf<GradientPreset?>(null) + GradientPreset.entries).toImmutableList()
