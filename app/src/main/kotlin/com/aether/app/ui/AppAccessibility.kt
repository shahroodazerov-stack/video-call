package com.aether.app.ui

import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.database.prefs.AccessibilityPreferences
import com.aether.core.database.prefs.AccessibilityPreferencesRepository
import com.aether.core.designsystem.controls.LocalAetherHighContrast
import com.aether.core.designsystem.motion.LocalAetherMotion

/**
 * Applies the in-app accessibility preferences to the whole app, not only to Settings: "Reduce motion" zeroes the
 * motion scheme's duration scale on top of the system setting, "Larger touch targets" raises Material's minimum
 * interactive size, and "High-contrast outlines" makes every glass surface draw an ink edge.
 */
@Composable
fun AppAccessibility(repository: AccessibilityPreferencesRepository, content: @Composable () -> Unit) {
    val preferences by repository.preferences.collectAsStateWithLifecycle(initialValue = AccessibilityPreferences())
    ProvideAppAccessibility(preferences, content)
}

@Composable
fun ProvideAppAccessibility(preferences: AccessibilityPreferences, content: @Composable () -> Unit) {
    val motion = LocalAetherMotion.current
    CompositionLocalProvider(
        LocalAetherMotion provides if (preferences.reduceMotion) motion.copy(animatorDurationScale = 0f) else motion,
        LocalMinimumInteractiveComponentSize provides preferences.minTouchTargetDp.dp,
        LocalAetherHighContrast provides preferences.highContrastOutlines,
        content = content,
    )
}
