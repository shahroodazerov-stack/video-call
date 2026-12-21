package com.aether.feature.settings.security

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.time.Clock
import com.aether.core.database.prefs.SecurityPreferencesRepository
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.settings.R
import com.aether.feature.settings.ui.SettingsPrimaryButton
import com.aether.feature.settings.ui.SettingsSecondaryButton
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** When the periodic two-step PIN check is due (Settings → Security → "PIN reminders"). */
object PinReminderPolicy {
    val INTERVAL_MILLIS: Long = TimeUnit.DAYS.toMillis(7)

    fun isDue(status: TwoStepPinStatus, remindersOn: Boolean, nowMillis: Long): Boolean =
        remindersOn && status.enabled && status.lockedUntilMillis <= nowMillis && nowMillis - status.lastVerifiedAtMillis >= INTERVAL_MILLIS
}

@Immutable
data class PinReminderUiState(val due: Boolean = false, val wrongAttemptsLeft: Int? = null, val checking: Boolean = false)

/**
 * Asks for the two-step PIN once a week so it isn't forgotten before it's needed to re-register. A correct entry
 * resets the clock; "Later" hides it until the next launch. Wrong entries count toward the same lockout as everywhere.
 */
@HiltViewModel
class PinReminderViewModel @Inject constructor(
    private val pins: TwoStepPinManager,
    preferences: SecurityPreferencesRepository,
    private val clock: Clock,
) : ViewModel() {
    private val snoozed = MutableStateFlow(false)
    private val attempt = MutableStateFlow(PinReminderUiState())

    init {
        viewModelScope.launch { pins.refresh() }
    }

    val state: StateFlow<PinReminderUiState> = combine(pins.status, preferences.preferences, snoozed, attempt) { status, prefs, snooze, a ->
        a.copy(due = !snooze && PinReminderPolicy.isDue(status, prefs.twoStepPinReminders, clock.nowMillis()))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), PinReminderUiState())

    fun later() {
        snoozed.value = true
    }

    fun verify(pin: CharArray) {
        attempt.value = attempt.value.copy(checking = true)
        viewModelScope.launch {
            val result = try {
                pins.verify(pin)
            } finally {
                pin.fill('\u0000')
            }
            attempt.value = when (result) {
                is PinVerification.Wrong -> PinReminderUiState(wrongAttemptsLeft = result.attemptsRemainingBeforeLockout)
                // Correct refreshes lastVerified (the reminder closes); a lockout or a disabled PIN also ends it.
                else -> PinReminderUiState().also { if (result !is PinVerification.Correct) snoozed.value = true }
            }
        }
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

/** Mounted once above the app's screens; draws nothing unless the reminder is due. */
@Composable
fun PinReminderHost(viewModel: PinReminderViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    if (state.due) PinReminderDialog(state, onLater = viewModel::later, onVerify = viewModel::verify)
}

@Composable
fun PinReminderDialog(state: PinReminderUiState, onLater: () -> Unit, onVerify: (CharArray) -> Unit) {
    var pin by rememberSaveable { mutableStateOf("") }
    val colors = AetherTheme.colors
    AlertDialog(
        onDismissRequest = onLater,
        shape = RoundedCornerShape(28.dp),
        containerColor = colors.surfaceElevated,
        modifier = Modifier.testTag(PinReminderTags.DIALOG),
        title = { Text(stringResource(R.string.settings_pin_reminder_title), style = AetherTheme.typography.title, color = colors.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.settings_pin_reminder_body),
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                )
                PinField(
                    pin,
                    { pin = it.filter(Char::isDigit).take(TwoStepPinManager.PIN_LENGTH) },
                    stringResource(R.string.settings_security_current_pin),
                    PinReminderTags.FIELD,
                )
                state.wrongAttemptsLeft?.let { left ->
                    Text(
                        pluralStringResource(R.plurals.settings_pin_reminder_wrong, left, left),
                        style = AetherTheme.typography.bodySmall,
                        color = colors.error,
                        modifier = Modifier.testTag(PinReminderTags.WRONG),
                    )
                }
            }
        },
        confirmButton = {
            SettingsPrimaryButton(
                text = stringResource(R.string.settings_pin_reminder_check),
                enabled = !state.checking && TwoStepPinManager.isValidPin(pin.toCharArray()),
                onClick = {
                    onVerify(pin.toCharArray())
                    pin = ""
                },
                modifier = Modifier.testTag(PinReminderTags.CHECK),
            )
        },
        dismissButton = { SettingsSecondaryButton(text = stringResource(R.string.settings_pin_reminder_later), onClick = onLater) },
    )
}

object PinReminderTags {
    const val DIALOG = "pin-reminder"
    const val FIELD = "pin-reminder-field"
    const val CHECK = "pin-reminder-check"
    const val WRONG = "pin-reminder-wrong"
}
