package com.aether.feature.settings.theme

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.prefs.ThemeMode
import com.aether.core.designsystem.theme.prefs.ThemePreferences
import com.aether.core.designsystem.theme.prefs.ThemePreferencesRepository
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Theme Studio state is [ThemePreferences] itself (already `@Immutable`); every write goes through
 * [ThemePreferencesRepository], so the whole app re-themes on the next frame.
 */
@HiltViewModel
class ThemeStudioViewModel @Inject constructor(private val repository: ThemePreferencesRepository) : ViewModel() {

    val preferences: StateFlow<ThemePreferences> = repository.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), ThemePreferences())

    fun setMode(mode: ThemeMode) = launch { repository.setMode(mode) }
    fun setPalette(palette: AetherPalette) = launch { repository.setPalette(palette) }
    fun setDynamicColor(enabled: Boolean) = launch { repository.setDynamicColor(enabled) }
    fun setAccentHue(hue: Float?) = launch { repository.setAccentHue(hue) }
    fun setBubbleCornerRadius(radius: Float) = launch { repository.setBubbleCornerRadius(radius) }
    fun setChatTextScale(scale: Float) = launch { repository.setChatTextScale(scale) }
    fun setHighContrastBubbles(enabled: Boolean) = launch { repository.setHighContrastBubbles(enabled) }
    fun setMeshWallpaper(preset: MeshWallpaperPreset) = launch { repository.setMeshWallpaper(preset) }
    fun setWallpaperBlur(blur: Float) = launch { repository.setWallpaperBlur(blur) }
    fun setWallpaperDim(dim: Float) = launch { repository.setWallpaperDim(dim) }
    fun setLowPowerWallpaper(enabled: Boolean) = launch { repository.setLowPowerWallpaper(enabled) }
    fun setTactileSoundsEnabled(enabled: Boolean) = launch { repository.setTactileSoundsEnabled(enabled) }
    fun reset() = launch { repository.reset() }

    private fun launch(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
