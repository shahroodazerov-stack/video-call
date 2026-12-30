package com.aether.core.designsystem.theme.prefs

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.aether.core.common.log.SafeLogger
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.wallpaper.MeshWallpaperPreset
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** JSON DataStore serializer for [ThemePreferences] (independent of `:core:proto`). */
object ThemePreferencesSerializer : Serializer<ThemePreferences> {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    override val defaultValue: ThemePreferences = ThemePreferences()

    override suspend fun readFrom(input: InputStream): ThemePreferences = try {
        json.decodeFromString(ThemePreferences.serializer(), input.readBytes().decodeToString()).sanitized()
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable theme preferences", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Invalid theme preferences", e)
    }

    override suspend fun writeTo(t: ThemePreferences, output: OutputStream) {
        output.write(json.encodeToString(ThemePreferences.serializer(), t.sanitized()).encodeToByteArray())
    }
}

/**
 * Single source of truth for personalisation. [preferences] drives [com.aether.core.designsystem.theme.AetherTheme]
 * directly, so a write re-themes the whole UI on the next frame without recreating any Activity.
 */
class ThemePreferencesRepository(private val dataStore: DataStore<ThemePreferences>) {

    val preferences: Flow<ThemePreferences> = dataStore.data
        .catch { e ->
            if (e is IOException) {
                SafeLogger.w(TAG, e) { "Theme preferences unreadable; using defaults" }
                emit(ThemePreferencesSerializer.defaultValue)
            } else {
                throw e
            }
        }
        .map { it.sanitized() }
        .distinctUntilChanged()

    suspend fun update(transform: (ThemePreferences) -> ThemePreferences) {
        dataStore.updateData { transform(it).sanitized() }
    }

    suspend fun setMode(mode: ThemeMode) = update { it.copy(mode = mode) }

    /** Assigns [palette] to the light or dark slot matching its own brightness. */
    suspend fun setPalette(palette: AetherPalette) = update {
        if (palette.isDark) it.copy(darkPalette = palette) else it.copy(lightPalette = palette)
    }

    suspend fun setDynamicColor(enabled: Boolean) = update { it.copy(useDynamicColor = enabled) }
    suspend fun setAccentHue(hue: Float?) = update { it.copy(accentHue = hue) }
    suspend fun setBubbleCornerRadius(radiusDp: Float) = update { it.copy(bubbleCornerRadiusDp = radiusDp) }
    suspend fun setHighContrastBubbles(enabled: Boolean) = update { it.copy(highContrastBubbles = enabled) }
    suspend fun setWallpaperBlur(blur: Float) = update { it.copy(wallpaperBlur = blur) }
    suspend fun setWallpaperDim(dim: Float) = update { it.copy(wallpaperDim = dim) }
    suspend fun setLowPowerWallpaper(enabled: Boolean) = update { it.copy(lowPowerWallpaper = enabled) }
    suspend fun setHapticsEnabled(enabled: Boolean) = update { it.copy(hapticsEnabled = enabled) }
    suspend fun setTactileSoundsEnabled(enabled: Boolean) = update { it.copy(tactileSoundsEnabled = enabled) }
    suspend fun setChatTextScale(scale: Float) = update { it.copy(chatTextScale = scale) }
    suspend fun setMeshWallpaper(preset: MeshWallpaperPreset) = update { it.copy(meshWallpaper = preset) }
    suspend fun reset() = update { ThemePreferences() }

    companion object {
        private const val TAG = "ThemePrefs"
        const val FILE_NAME = "aether_theme_preferences.json"

        /**
         * Builds the process-wide store. [scope] must run on an I/O dispatcher (e.g. `AetherDispatchers.io` +
         * `SupervisorJob()`) and live as long as the application; create exactly one instance per process.
         */
        fun create(context: Context, scope: CoroutineScope): ThemePreferencesRepository = ThemePreferencesRepository(
            DataStoreFactory.create(
                serializer = ThemePreferencesSerializer,
                corruptionHandler = ReplaceFileCorruptionHandler { ThemePreferencesSerializer.defaultValue },
                scope = scope,
                produceFile = { context.applicationContext.dataStoreFile(FILE_NAME) },
            ),
        )
    }
}
