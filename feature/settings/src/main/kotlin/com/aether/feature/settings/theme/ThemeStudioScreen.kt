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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Star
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
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.spatial.KintsugiOrb
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.prefs.ThemeMode
import com.aether.core.designsystem.theme.prefs.ThemePreferences
import com.aether.core.designsystem.wallpaper.AetherMeshGradient
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.LocalSettingsVisuals
import com.aether.feature.settings.ui.MinTouchTarget
import com.aether.feature.settings.ui.SettingsRadioRow
import com.aether.feature.settings.ui.SettingsRowDivider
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
            onLowPowerWallpaper = viewModel::setLowPowerWallpaper,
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
    val onWallpaper: (MeshWallpaperPreset) -> Unit,
    val onWallpaperBlur: (Float) -> Unit,
    val onWallpaperDim: (Float) -> Unit,
    val onLowPowerWallpaper: (Boolean) -> Unit,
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
        subtitle = stringResource(R.string.settings_theme_subtitle),
        onBack = onBack,
    ) {
        item(key = "preview") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
                        if (index > 0) SettingsRowDivider()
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
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PaletteSection(preferences: ThemePreferences, actions: ThemeStudioActions) {
    SettingsSection(
        title = stringResource(R.string.settings_theme_palettes),
        footer = stringResource(R.string.settings_theme_palettes_footer),
        icon = Icons.Filled.Star,
    ) {
        LazyRow(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            items(AetherPalette.entries, key = { it.name }) { palette ->
                PaletteSwatch(
                    palette = palette,
                    selected = palette == preferences.lightPalette || palette == preferences.darkPalette,
                    onSelect = { actions.onPalette(palette) },
                )
            }
        }
        SettingsRowDivider()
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
    val readoutColor = if (AetherTheme.colors.isDark) AetherTheme.colors.specularHighlight else AetherTheme.colors.accent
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
                style = AetherTheme.typography.telemetry,
                color = readoutColor,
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
    AetherPalette.ObsidianVelvet -> R.string.settings_palette_obsidian_velvet
    AetherPalette.AmoledPitch -> R.string.settings_palette_amoled_pitch
    AetherPalette.PorcelainStudio -> R.string.settings_palette_porcelain_studio
    AetherPalette.BotanicalDusk -> R.string.settings_palette_botanical_dusk
    AetherPalette.SolarWarmth -> R.string.settings_palette_solar_warmth
}

internal fun MeshWallpaperPreset.labelRes(): Int = when (this) {
    MeshWallpaperPreset.PaletteDefault -> R.string.settings_wallpaper_palette_default
    MeshWallpaperPreset.Aurora -> R.string.settings_wallpaper_aurora
    MeshWallpaperPreset.Lagoon -> R.string.settings_wallpaper_lagoon
    MeshWallpaperPreset.Ember -> R.string.settings_wallpaper_ember
    MeshWallpaperPreset.Orchid -> R.string.settings_wallpaper_orchid
    MeshWallpaperPreset.Nocturne -> R.string.settings_wallpaper_nocturne
}

@Immutable
private data class PaletteGemSpec(val primary: Color, val deep: Color, val gold: Color)

private fun AetherPalette.gemSpec(): PaletteGemSpec = when (this) {
    AetherPalette.ObsidianVelvet -> PaletteGemSpec(
        primary = Color(0xFF1D6E76),
        deep = Color(0xFF12161D),
        gold = Color(0xFFD8BF92),
    )
    AetherPalette.AmoledPitch -> PaletteGemSpec(
        primary = Color(0xFF282F3B),
        deep = Color(0xFF040507),
        gold = Color(0xFFD6DEE8),
    )
    AetherPalette.PorcelainStudio -> PaletteGemSpec(
        primary = Color(0xFFEAF4F3),
        deep = Color(0xFF9AC5C2),
        gold = Color(0xFFC9AA70),
    )
    AetherPalette.BotanicalDusk -> PaletteGemSpec(
        primary = Color(0xFF1B8F78),
        deep = Color(0xFF082D25),
        gold = Color(0xFFC8B07A),
    )
    AetherPalette.SolarWarmth -> PaletteGemSpec(
        primary = Color(0xFFD98A4E),
        deep = Color(0xFF7D3B18),
        gold = Color(0xFFE2AE74),
    )
}

private val PaletteGemTactileSpec = TactilePressSpec(
    pressedScale = 0.92f,
    maxTiltDegrees = 6.0f,
    rippleMaxRadiusDp = 76f,
    hapticEvent = HapticEvent.MechanicalDetent,
    sound = TactileSound.DetentTick,
)

private val WallpaperTileTactileSpec = TactilePressSpec(
    pressedScale = 0.95f,
    maxTiltDegrees = 4.2f,
    rippleMaxRadiusDp = 96f,
    hapticEvent = HapticEvent.MechanicalDetent,
    sound = TactileSound.DetentTick,
)

private val CheckBadgeInk = Color(0xFF0B0E12)

@Composable
private fun PaletteSwatch(palette: AetherPalette, selected: Boolean, onSelect: () -> Unit) {
    val gem = remember(palette) { palette.gemSpec() }
    val colors = AetherTheme.colors
    val labelColor = if (selected && colors.isDark) lerp(colors.ink, colors.specularHighlight, 0.30f) else colors.ink

    Column(
        modifier = Modifier
            .width(SwatchWidth)
            .settingsTouchTarget()
            .aetherTactilePress(
                enabled = true,
                spec = PaletteGemTactileSpec,
                causticColor = gem.gold,
            )
            .selectable(
                selected = selected,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .testTag(ThemeStudioTestTags.palette(palette)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PaletteGemOrb(gem = gem, selected = selected)
        Text(
            text = stringResource(palette.labelRes()),
            style = AetherTheme.typography.labelSmall,
            color = labelColor,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun PaletteGemOrb(gem: PaletteGemSpec, selected: Boolean) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val highContrast = LocalSettingsVisuals.current.highContrastOutlines
    Box(
        modifier = Modifier
            .size(SwatchHaloSize)
            .drawBehind {
                val outerRadius = size.minDimension / 2f
                val center = Offset(size.width / 2f, size.height / 2f)
                if (selected && !eco) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            0.0f to colors.causticGlow.copy(alpha = 0.36f),
                            0.62f to colors.specularHighlight.copy(alpha = 0.16f),
                            1.0f to Color.Transparent,
                            center = center,
                            radius = outerRadius * 1.24f,
                        ),
                        radius = outerRadius * 1.24f,
                        center = center,
                    )
                }
                val ringStroke = if (selected || highContrast) 2.4.dp.toPx() else 1.1.dp.toPx()
                val ringBrush = when {
                    highContrast -> Brush.linearGradient(listOf(colors.ink, colors.ink))
                    selected -> Brush.linearGradient(
                        0.0f to lerp(colors.specularHighlight, Color.White, 0.38f),
                        0.5f to colors.specularHighlight,
                        1.0f to lerp(colors.specularHighlight, gem.primary, 0.35f),
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    )
                    else -> Brush.linearGradient(
                        0.0f to gem.gold.copy(alpha = 0.52f),
                        1.0f to colors.hairline.copy(alpha = 0.65f),
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    )
                }
                drawCircle(
                    brush = ringBrush,
                    radius = (outerRadius - ringStroke / 2f).coerceAtLeast(1f),
                    center = center,
                    style = Stroke(width = ringStroke),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        KintsugiOrb(
            modifier = Modifier.size(SwatchSize),
            primaryColor = gem.primary,
            deepColor = gem.deep,
            goldColor = gem.gold,
            showOrbitalRing = false,
            interactiveTilt = !eco,
        )
        if (selected) {
            SelectedGoldCheckBadge(modifier = Modifier.align(Alignment.BottomEnd))
        }
    }
}

@Composable
private fun SelectedGoldCheckBadge(modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    Box(
        modifier = modifier
            .size(19.dp)
            .clip(CircleShape)
            .background(
                Brush.linearGradient(
                    listOf(lerp(colors.specularHighlight, Color.White, 0.25f), colors.specularHighlight),
                ),
            )
            .border(1.2.dp, colors.surface, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = CheckBadgeInk,
            modifier = Modifier.size(12.dp),
        )
    }
}

/** Animated thumbnails of every mesh preset; animation pauses (static snapshot) in low-power mode. */
@Composable
internal fun WallpaperGallery(
    selected: MeshWallpaperPreset?,
    onSelect: (MeshWallpaperPreset?) -> Unit,
    lowPower: Boolean,
    appDefaultLabel: String? = null,
) {
    val colors = AetherTheme.colors
    val highContrast = LocalSettingsVisuals.current.highContrastOutlines
    LazyRow(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        val options: List<MeshWallpaperPreset?> =
            if (appDefaultLabel != null) listOf(null) + MeshWallpaperPreset.entries else MeshWallpaperPreset.entries
        items(options, key = { it?.name ?: APP_DEFAULT_KEY }) { preset ->
            val isSelected = preset == selected
            val shape = RoundedCornerShape(18.dp)
            val rimColor = when {
                highContrast -> colors.ink
                isSelected -> colors.specularHighlight
                else -> colors.hairline
            }
            Column(
                modifier = Modifier
                    .width(TileWidth)
                    .settingsTouchTarget()
                    .aetherTactilePress(
                        enabled = true,
                        spec = WallpaperTileTactileSpec,
                        causticColor = colors.specularHighlight,
                    )
                    .selectable(
                        selected = isSelected,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.RadioButton,
                        onClick = { onSelect(preset) },
                    )
                    .testTag(ThemeStudioTestTags.wallpaper(preset)),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .size(width = TileWidth, height = TileHeight)
                        .clip(shape)
                        .border(if (isSelected || highContrast) 2.5.dp else 1.dp, rimColor, shape),
                ) {
                    AetherMeshGradient(
                        modifier = Modifier.fillMaxSize(),
                        colors = preset?.colors(colors.isDark) ?: colors.meshColors,
                        lowPower = lowPower,
                    )
                }
                Text(
                    text = preset?.let { stringResource(it.labelRes()) } ?: appDefaultLabel.orEmpty(),
                    style = AetherTheme.typography.labelSmall,
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 6.dp).size(width = TileWidth, height = MinTouchTarget / 2),
                )
            }
        }
    }
}

private const val APP_DEFAULT_KEY = "app-default"
private val SwatchSize = 56.dp
private val SwatchHaloSize = 64.dp
private val SwatchWidth = 76.dp
private val TileWidth = 84.dp
private val TileHeight = 120.dp

object ThemeStudioTestTags {
    const val HUE_WHEEL = "theme-hue-wheel"
    const val TACTILE_SOUNDS = "theme-tactile-sounds"
    fun palette(palette: AetherPalette) = "theme-palette-${palette.name}"
    fun wallpaper(preset: MeshWallpaperPreset?) = "theme-wallpaper-${preset?.name ?: APP_DEFAULT_KEY}"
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
        SettingsRowDivider()
        SettingsSliderRow(
            title = stringResource(R.string.settings_theme_text_size),
            value = draft.chatTextScale,
            onValueChange = { onDraft(draft.copy(chatTextScale = it)) },
            onValueChangeFinished = { actions.onTextScale(draft.chatTextScale) },
            valueRange = ThemePreferences.MIN_CHAT_TEXT_SCALE..ThemePreferences.MAX_CHAT_TEXT_SCALE,
            valueLabel = stringResource(R.string.settings_value_percent, (draft.chatTextScale * PERCENT).roundToInt()),
        )
        SettingsRowDivider()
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
            lowPower = preferences.lowPowerWallpaper,
        )
        SettingsRowDivider()
        SettingsSliderRow(
            title = stringResource(R.string.settings_theme_wallpaper_blur),
            value = draft.wallpaperBlur,
            onValueChange = { onDraft(draft.copy(wallpaperBlur = it)) },
            onValueChangeFinished = { actions.onWallpaperBlur(draft.wallpaperBlur) },
            valueRange = 0f..1f,
            valueLabel = stringResource(R.string.settings_value_percent, (draft.wallpaperBlur * PERCENT).roundToInt()),
        )
        SettingsRowDivider()
        SettingsSliderRow(
            title = stringResource(R.string.settings_theme_wallpaper_dim),
            value = draft.wallpaperDim,
            onValueChange = { onDraft(draft.copy(wallpaperDim = it)) },
            onValueChangeFinished = { actions.onWallpaperDim(draft.wallpaperDim) },
            valueRange = 0f..ThemePreferences.MAX_WALLPAPER_DIM,
            valueLabel = stringResource(R.string.settings_value_percent, (draft.wallpaperDim * PERCENT).roundToInt()),
        )
        SettingsRowDivider()
        SettingsSwitchRow(
            title = stringResource(R.string.settings_theme_low_power_wallpaper),
            summary = stringResource(R.string.settings_theme_low_power_wallpaper_summary),
            checked = preferences.lowPowerWallpaper,
            onCheckedChange = actions.onLowPowerWallpaper,
        )
    }
}
