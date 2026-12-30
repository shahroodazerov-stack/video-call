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
import com.aether.core.designsystem.theme.AetherChatThemeOverride
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.ChatThemeOverride
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import com.aether.feature.settings.R
import com.aether.feature.settings.theme.ChatPreviewPane
import com.aether.feature.settings.theme.WallpaperGallery
import com.aether.feature.settings.theme.labelRes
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
    onWallpaper: (MeshWallpaperPreset?) -> Unit,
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
                    ChatPreviewPane(stringResource(R.string.settings_chat_appearance_preview), Modifier.fillMaxWidth())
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
                    brush = { palette ->
                        val scheme = palette?.let { AetherColorSchemes.forPalette(it) }
                        if (scheme == null) null else Brush.linearGradient(listOf(scheme.canvas, scheme.outgoingBubble))
                    },
                    onSelect = onPalette,
                    tag = { "appearance-palette-${it?.name ?: "default"}" },
                )
            }
        }
        item(key = "gradient") {
            SettingsSection(title = stringResource(R.string.settings_chat_appearance_bubble_color)) {
                SwatchRow(
                    options = GRADIENT_OPTIONS,
                    selected = state.gradient,
                    key = { it?.name ?: "default" },
                    label = { preset -> preset?.let { stringResource(it.labelRes()) } ?: appDefault },
                    brush = { preset -> preset?.let { Brush.linearGradient(listOf(Color(it.start), Color(it.end))) } },
                    onSelect = onGradient,
                    tag = { "appearance-gradient-${it?.name ?: "default"}" },
                )
            }
        }
        item(key = "wallpaper") {
            SettingsSection(title = stringResource(R.string.settings_chat_appearance_wallpaper)) {
                WallpaperGallery(selected = state.wallpaper, onSelect = onWallpaper, lowPower = false, appDefaultLabel = appDefault)
            }
        }
        item(key = "reset") {
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_chat_appearance_reset),
                onClick = onReset,
                enabled = !state.isDefault,
                modifier = Modifier.fillMaxWidth(),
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

/** Horizontal single-choice row of circular swatches; a `null` brush renders the "app default" swatch. */
@Composable
private fun <T> SwatchRow(
    options: ImmutableList<T>,
    selected: T,
    key: (T) -> String,
    label: @Composable (T) -> String,
    brush: (T) -> Brush?,
    onSelect: (T) -> Unit,
    tag: (T) -> String,
) {
    val colors = AetherTheme.colors
    LazyRow(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        items(options, key = key) { option ->
            val isSelected = option == selected
            Column(
                Modifier
                    .width(76.dp)
                    .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(option) })
                    .testTag(tag(option)),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val fill = brush(option)
                Box(
                    Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .then(if (fill != null) Modifier.background(fill) else Modifier.background(colors.surfaceElevated))
                        .border(if (isSelected) 3.dp else 1.dp, if (isSelected) colors.accent else colors.hairline, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (fill == null) Icon(AetherIcon.Settings.image, contentDescription = null, tint = colors.inkSecondary)
                }
                Text(
                    label(option),
                    style = AetherTheme.typography.labelSmall,
                    color = colors.ink,
                    maxLines = 2,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

/** `null` first: the "app default" swatch. */
private val PALETTE_OPTIONS: ImmutableList<AetherPalette?> =
    (listOf<AetherPalette?>(null) + AetherPalette.entries).toImmutableList()
private val GRADIENT_OPTIONS: ImmutableList<GradientPreset?> =
    (listOf<GradientPreset?>(null) + GradientPreset.entries).toImmutableList()
