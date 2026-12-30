package com.aether.feature.settings.accessibility

import android.content.Intent
import android.provider.Settings
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.database.prefs.AccessibilityPreferences
import com.aether.core.database.prefs.AccessibilityPreferencesRepository
import com.aether.core.designsystem.controls.LocalAetherHighContrast
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.motion.LocalAetherMotion
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.LocalSettingsVisuals
import com.aether.feature.settings.ui.SettingsInfoRow
import com.aether.feature.settings.ui.SettingsNavigationRow
import com.aether.feature.settings.ui.SettingsScreenScaffold
import com.aether.feature.settings.ui.SettingsSection
import com.aether.feature.settings.ui.SettingsSwitchRow
import com.aether.feature.settings.ui.SettingsVisuals
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class AccessibilityViewModel @Inject constructor(private val repository: AccessibilityPreferencesRepository) : ViewModel() {
    val preferences: StateFlow<AccessibilityPreferences> =
        repository.preferences.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), AccessibilityPreferences())

    fun setHighContrastOutlines(enabled: Boolean) = launch { repository.setHighContrastOutlines(enabled) }

    fun setReduceMotion(enabled: Boolean) = launch { repository.setReduceMotion(enabled) }

    fun setLargeTouchTargets(enabled: Boolean) = launch { repository.setLargeTouchTargets(enabled) }

    private fun launch(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

/**
 * Applies the app accessibility preferences to everything below: [LocalSettingsVisuals] (outlines, touch target),
 * [LocalAetherHighContrast], and [LocalAetherMotion] (reduce motion adds to, never overrides, the system
 * animator-duration scale).
 */
@Composable
fun SettingsEnvironment(viewModel: AccessibilityViewModel = hiltViewModel(), content: @Composable () -> Unit) {
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    ProvideSettingsAccessibility(preferences, content)
}

@Composable
fun ProvideSettingsAccessibility(preferences: AccessibilityPreferences, content: @Composable () -> Unit) {
    val motion = LocalAetherMotion.current
    CompositionLocalProvider(
        LocalSettingsVisuals provides SettingsVisuals(
            highContrastOutlines = preferences.highContrastOutlines,
            minTouchTarget = preferences.minTouchTargetDp.dp,
        ),
        LocalMinimumInteractiveComponentSize provides preferences.minTouchTargetDp.dp,
        LocalAetherHighContrast provides preferences.highContrastOutlines,
        LocalAetherMotion provides if (preferences.reduceMotion) motion.copy(animatorDurationScale = 0f) else motion,
        content = content,
    )
}

@Stable
class AccessibilityActions(
    val onHighContrastOutlines: (Boolean) -> Unit,
    val onReduceMotion: (Boolean) -> Unit,
    val onLargeTouchTargets: (Boolean) -> Unit,
    val onOpenSystemSettings: () -> Unit,
)

@Immutable
data class AccessibilityUiState(val preferences: AccessibilityPreferences, val systemReducedMotion: Boolean)

@Composable
fun AccessibilityRoute(onBack: () -> Unit, viewModel: AccessibilityViewModel = hiltViewModel()) {
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val systemReduced = AetherTheme.motion.reducedMotion && !preferences.reduceMotion
    AccessibilityScreen(
        state = AccessibilityUiState(preferences, systemReduced),
        onBack = onBack,
        actions = AccessibilityActions(
            onHighContrastOutlines = viewModel::setHighContrastOutlines,
            onReduceMotion = viewModel::setReduceMotion,
            onLargeTouchTargets = viewModel::setLargeTouchTargets,
            onOpenSystemSettings = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },
        ),
    )
}

@Composable
fun AccessibilityScreen(state: AccessibilityUiState, onBack: () -> Unit, actions: AccessibilityActions) {
    // Preview the choices on this screen immediately, even before the graph-level environment recomposes.
    ProvideSettingsAccessibility(state.preferences) {
        SettingsScreenScaffold(title = stringResource(R.string.settings_accessibility_title), onBack = onBack) {
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_a11y_section_vision),
                    footer = stringResource(R.string.settings_a11y_vision_footer),
                ) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_a11y_high_contrast),
                        summary = stringResource(R.string.settings_a11y_high_contrast_summary),
                        checked = state.preferences.highContrastOutlines,
                        onCheckedChange = actions.onHighContrastOutlines,
                        modifier = Modifier.testTag(AccessibilityTestTags.HIGH_CONTRAST),
                    )
                }
            }
            item {
                SettingsSection(title = stringResource(R.string.settings_a11y_section_motion)) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_a11y_reduce_motion),
                        summary = stringResource(R.string.settings_a11y_reduce_motion_summary),
                        checked = state.preferences.reduceMotion,
                        onCheckedChange = actions.onReduceMotion,
                        modifier = Modifier.testTag(AccessibilityTestTags.REDUCE_MOTION),
                    )
                    if (state.systemReducedMotion) {
                        SettingsInfoRow(
                            title = stringResource(R.string.settings_a11y_system_motion),
                            value = stringResource(R.string.settings_a11y_system_motion_off),
                        )
                    }
                }
            }
            item {
                SettingsSection(
                    title = stringResource(R.string.settings_a11y_section_interaction),
                    footer = stringResource(R.string.settings_a11y_interaction_footer),
                ) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.settings_a11y_large_targets),
                        summary = stringResource(R.string.settings_a11y_large_targets_summary),
                        checked = state.preferences.largeTouchTargets,
                        onCheckedChange = actions.onLargeTouchTargets,
                        modifier = Modifier.testTag(AccessibilityTestTags.LARGE_TARGETS),
                    )
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_a11y_system),
                        summary = stringResource(R.string.settings_a11y_system_summary),
                        icon = AetherIcon.Settings.image,
                        onClick = actions.onOpenSystemSettings,
                    )
                }
            }
        }
    }
}

object AccessibilityTestTags {
    const val HIGH_CONTRAST = "a11y-high-contrast"
    const val REDUCE_MOTION = "a11y-reduce-motion"
    const val LARGE_TARGETS = "a11y-large-targets"
}
