package com.aether.feature.settings.theme

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.prefs.ThemeMode
import com.aether.core.designsystem.theme.prefs.ThemePreferences
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.core.designsystem.wallpaper.FilmWallpaper
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.LocalSettingsVisuals
import com.aether.feature.settings.ui.MinTouchTarget
import com.aether.feature.settings.ui.SettingsMargin
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSecondaryButton
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSliderRow
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.settingsTouchTarget
import kotlin.math.roundToInt

@Composable
fun ThemeStudioRoute(onBack: () -> Unit, viewModel: ThemeStudioViewModel = hiltViewModel()) {
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    ThemeStudioScreen(
        preferences = preferences,
        onBack = onBack,
        actions = ThemeStudioActions(
            onMode = viewModel::setMode,
            onPalette = viewModel::setPalette,
            onDynamicColor = viewModel::setDynamicColor,
            onAccentHue = viewModel::setAccentHue,
            onBubbleRadius = viewModel::setBubbleCornerRadius,
            onTextScale = viewModel::setChatTextScale,
            onHighContrastBubbles = viewModel::setHighContrastBubbles,
            onWallpaper = viewModel::setMeshWallpaper,
            onWallpaperBlur = viewModel::setWallpaperBlur,
            onWallpaperDim = viewModel::setWallpaperDim,
            onReset = viewModel::reset,
            onTactileSounds = viewModel::setTactileSoundsEnabled,
        ),
    )
}

@Stable
class ThemeStudioActions(
    val onMode: (ThemeMode) -> Unit,
    val onPalette: (AetherPalette) -> Unit,
    val onDynamicColor: (Boolean) -> Unit,
    val onAccentHue: (Float?) -> Unit,
    val onBubbleRadius: (Float) -> Unit,
    val onTextScale: (Float) -> Unit,
    val onHighContrastBubbles: (Boolean) -> Unit,
    val onWallpaper: (FilmWallpaper) -> Unit,
    val onWallpaperBlur: (Float) -> Unit,
    val onWallpaperDim: (Float) -> Unit,
    val onReset: () -> Unit,
    val onTactileSounds: (Boolean) -> Unit = {},
)

/**
 * Sliders and the hue wheel edit a local draft that drives the live preview every frame; the draft is persisted
 * when the gesture ends, so DataStore sees one write per adjustment instead of one per frame.
 */
@Composable
fun ThemeStudioScreen(preferences: ThemePreferences, onBack: () -> Unit, actions: ThemeStudioActions) {
    var draft by remember(preferences) { mutableStateOf(preferences) }
    val systemDark = isSystemInDarkTheme()
    val darkPreviewActive = when (preferences.mode) {
        ThemeMode.Dark -> true
        ThemeMode.Light -> false
        ThemeMode.System -> systemDark
    }
    SettingsScreenScaffold(
        title = stringResource(R.string.settings_theme_title),
        onBack = onBack,
    ) {
        item(key = "preview") {
            Row(Modifier.fillMaxWidth().padding(horizontal = SettingsMargin), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AetherTheme(preferences = draft.copy(mode = ThemeMode.Light)) {
                    ChatPreviewPane(
                        label = stringResource(R.string.settings_theme_preview_light),
                        modifier = Modifier.weight(1f),
                        highlighted = !darkPreviewActive,
                    )
                }
                AetherTheme(preferences = draft.copy(mode = ThemeMode.Dark)) {
                    ChatPreviewPane(
                        label = stringResource(R.string.settings_theme_preview_dark),
                        modifier = Modifier.weight(1f),
                        highlighted = darkPreviewActive,
                    )
                }
            }
        }
        item(key = "palettes") {
            PaletteSection(preferences = preferences, actions = actions)
        }
        item(key = "bubbles") { BubbleSection(draft, { draft = it }, preferences, actions) }
        item(key = "mode") {
            SettingsSection(title = stringResource(R.string.settings_theme_mode)) {
                Column(Modifier.selectableGroup()) {
                    ThemeMode.entries.forEachIndexed { index, mode ->
                        SettingsRadioRow(
                            label = stringResource(mode.labelRes()),
                            selected = preferences.mode == mode,
                            onSelect = { actions.onMode(mode) },
                        )
                    }
                }
            }
        }
        item(key = "accent") {
            AccentHueSection(draft = draft, onDraft = { draft = it }, preferences = preferences, actions = actions)
        }
        item(key = "wallpapers") { WallpaperSection(draft, { draft = it }, preferences, actions) }
        item(key = "tactile") {
            SettingsSection(title = stringResource(R.string.settings_theme_tactile_section)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_theme_tactile_sounds),
                    summary = stringResource(R.string.settings_theme_tactile_sounds_summary),
                    checked = preferences.tactileSoundsEnabled,
                    onCheckedChange = actions.onTactileSounds,
                    modifier = Modifier.testTag(ThemeStudioTestTags.TACTILE_SOUNDS),
                )
            }
        }
        item(key = "reset") {
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_theme_reset),
                onClick = actions.onReset,
                modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsMargin),
            )
        }
    }
}

@Composable
private fun PaletteSection(preferences: ThemePreferences, actions: ThemeStudioActions) {
    SettingsSection(
        title = stringResource(R.string.settings_theme_palettes),
        footer = stringResource(R.string.settings_theme_palettes_footer),
    ) {
        LazyRow(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        ) {
            items(AetherPalette.entries, key = { it.name }) { palette ->
                LookOption(
                    label = stringResource(palette.labelRes()),
                    selected = palette == preferences.lightPalette || palette == preferences.darkPalette,
                    onSelect = { actions.onPalette(palette) },
                    tag = ThemeStudioTestTags.palette(palette),
                ) { press -> PaletteWorld(palette, press) }
            }
        }
        val dynamicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        SettingsSwitchRow(
            title = stringResource(R.string.settings_theme_material_you),
            summary = stringResource(
                if (dynamicSupported) {
                    R.string.settings_theme_material_you_summary
                } else {
                    R.string.settings_theme_material_you_unsupported
                },
            ),
            checked = preferences.useDynamicColor && dynamicSupported,
            enabled = dynamicSupported,
            onCheckedChange = actions.onDynamicColor,
        )
    }
}

@Composable
private fun AccentHueSection(
    draft: ThemePreferences,
    onDraft: (ThemePreferences) -> Unit,
    preferences: ThemePreferences,
    actions: ThemeStudioActions,
) {
    val hue = draft.accentHue
    val hueLabel = stringResource(R.string.settings_theme_accent_hue)
    val hueValue = hue?.let { stringResource(R.string.settings_theme_hue_degrees, it.roundToInt()) }
        ?: stringResource(R.string.settings_theme_accent_palette)
    SettingsSection(title = hueLabel, footer = stringResource(R.string.settings_theme_accent_footer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            HueWheel(
                hue = hue,
                onHueChange = { onDraft(draft.copy(accentHue = it)) },
                onHueChangeFinished = { actions.onAccentHue(draft.accentHue) },
                label = hueLabel,
                valueDescription = hueValue,
                modifier = Modifier.testTag(ThemeStudioTestTags.HUE_WHEEL),
            )
            Text(
                text = hueValue,
                style = AetherTheme.typography.label,
                color = AetherTheme.colors.inkSecondary,
                modifier = Modifier.padding(top = 10.dp),
            )
            SettingsSecondaryButton(
                text = stringResource(R.string.settings_theme_accent_reset),
                onClick = { actions.onAccentHue(null) },
                enabled = preferences.accentHue != null,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

private const val PERCENT = 100f

internal fun ThemeMode.labelRes(): Int = when (this) {
    ThemeMode.System -> R.string.settings_theme_mode_system
    ThemeMode.Light -> R.string.settings_theme_mode_light
    ThemeMode.Dark -> R.string.settings_theme_mode_dark
}

internal fun AetherPalette.labelRes(): Int = when (this) {
    AetherPalette.Night -> R.string.settings_palette_night
    AetherPalette.Black -> R.string.settings_palette_black
    AetherPalette.Day -> R.string.settings_palette_day
    AetherPalette.Pistachio -> R.string.settings_palette_pistachio
    AetherPalette.Pomegranate -> R.string.settings_palette_pomegranate
}

internal fun FilmWallpaper.labelRes(): Int = when (this) {
    FilmWallpaper.Plain -> R.string.settings_wallpaper_plain
    FilmWallpaper.Aurora -> R.string.settings_wallpaper_aurora
    FilmWallpaper.Lagoon -> R.string.settings_wallpaper_lagoon
    FilmWallpaper.Ember -> R.string.settings_wallpaper_ember
    FilmWallpaper.Orchid -> R.string.settings_wallpaper_orchid
    FilmWallpaper.Nocturne -> R.string.settings_wallpaper_nocturne
    FilmWallpaper.Raft -> R.string.settings_wallpaper_raft
}

/** The wallpapers as they really look; the raft among them can be popped once it is behind a chat. */
@Composable
internal fun WallpaperGallery(selected: FilmWallpaper?, onSelect: (FilmWallpaper?) -> Unit, appDefaultLabel: String? = null) {
    val current = AetherTheme.wallpaper
    LazyRow(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(horizontal = SettingsMargin, vertical = 10.dp),
    ) {
        val options: List<FilmWallpaper?> = if (appDefaultLabel != null) listOf(null) + FilmWallpaper.entries else FilmWallpaper.entries
        items(options, key = { it?.name ?: APP_DEFAULT_KEY }) { wallpaper ->
            LookOption(
                label = wallpaper?.let { stringResource(it.labelRes()) } ?: appDefaultLabel.orEmpty(),
                selected = wallpaper == selected,
                onSelect = { onSelect(wallpaper) },
                tag = ThemeStudioTestTags.wallpaper(wallpaper),
                width = TileWidth,
            ) {
                AetherChatWallpaper(
                    modifier = Modifier.size(TileWidth, TileHeight).clip(TileShape),
                    settings = WallpaperSettings(film = wallpaper ?: current.film),
                )
            }
        }
    }
}

private const val APP_DEFAULT_KEY = "app-default"
private val TileWidth = 104.dp
private val TileHeight = 148.dp
private val TileShape = RoundedCornerShape(30.dp)

object ThemeStudioTestTags {
    const val HUE_WHEEL = "theme-hue-wheel"
    const val TACTILE_SOUNDS = "theme-tactile-sounds"
    fun palette(palette: AetherPalette) = "theme-palette-${palette.name}"
    fun wallpaper(preset: FilmWallpaper?) = "theme-wallpaper-${preset?.name ?: APP_DEFAULT_KEY}"
}

@Composable
private fun BubbleSection(
    draft: ThemePreferences,
    onDraft: (ThemePreferences) -> Unit,
    preferences: ThemePreferences,
    actions: ThemeStudioActions,
) {
    SettingsSection(title = stringResource(R.string.settings_theme_bubbles)) {
        SettingsSliderRow(
            title = stringResource(R.string.settings_theme_corner_radius),
            value = draft.bubbleCornerRadiusDp,
            onValueChange = { onDraft(draft.copy(bubbleCornerRadiusDp = it)) },
            onValueChangeFinished = { actions.onBubbleRadius(draft.bubbleCornerRadiusDp) },
            valueRange = ThemePreferences.MIN_BUBBLE_RADIUS..ThemePreferences.MAX_BUBBLE_RADIUS,
            steps = (ThemePreferences.MAX_BUBBLE_RADIUS - ThemePreferences.MIN_BUBBLE_RADIUS).toInt() - 1,
            valueLabel = stringResource(R.string.settings_value_dp, draft.bubbleCornerRadiusDp.roundToInt()),
        )
        SettingsSliderRow(
            title = stringResource(R.string.settings_theme_text_size),
            value = draft.chatTextScale,
            onValueChange = { onDraft(draft.copy(chatTextScale = it)) },
            onValueChangeFinished = { actions.onTextScale(draft.chatTextScale) },
            valueRange = ThemePreferences.MIN_CHAT_TEXT_SCALE..ThemePreferences.MAX_CHAT_TEXT_SCALE,
            valueLabel = stringResource(R.string.settings_value_percent, (draft.chatTextScale * PERCENT).roundToInt()),
        )
        SettingsSwitchRow(
            title = stringResource(R.string.settings_theme_high_contrast_bubbles),
            summary = stringResource(R.string.settings_theme_high_contrast_bubbles_summary),
            checked = preferences.highContrastBubbles,
            onCheckedChange = actions.onHighContrastBubbles,
        )
    }
}

@Composable
private fun WallpaperSection(
    draft: ThemePreferences,
    onDraft: (ThemePreferences) -> Unit,
    preferences: ThemePreferences,
    actions: ThemeStudioActions,
) {
    SettingsSection(title = stringResource(R.string.settings_theme_wallpapers)) {
        WallpaperGallery(
            selected = preferences.meshWallpaper,
            onSelect = { preset -> preset?.let(actions.onWallpaper) },
        )
        SettingsSliderRow(
            title = stringResource(R.string.settings_theme_wallpaper_blur),
            value = draft.wallpaperBlur,
            onValueChange = { onDraft(draft.copy(wallpaperBlur = it)) },
            onValueChangeFinished = { actions.onWallpaperBlur(draft.wallpaperBlur) },
            valueRange = 0f..1f,
            valueLabel = stringResource(R.string.settings_value_percent, (draft.wallpaperBlur * PERCENT).roundToInt()),
        )
        SettingsSliderRow(
            title = stringResource(R.string.settings_theme_wallpaper_dim),
            value = draft.wallpaperDim,
            onValueChange = { onDraft(draft.copy(wallpaperDim = it)) },
            onValueChangeFinished = { actions.onWallpaperDim(draft.wallpaperDim) },
            valueRange = 0f..ThemePreferences.MAX_WALLPAPER_DIM,
            valueLabel = stringResource(R.string.settings_value_percent, (draft.wallpaperDim * PERCENT).roundToInt()),
        )
    }
}
