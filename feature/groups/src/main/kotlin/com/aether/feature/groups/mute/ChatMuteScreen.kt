package com.aether.feature.groups.mute

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.designsystem.controls.AetherCrystalSwitch
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatMuteRepository
import com.aether.core.sync.chat.MuteDuration
import com.aether.core.sync.chat.MuteState
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.SectionHeader
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Which option is selected: null = notifications on. */
@Immutable
data class ChatMuteUiState(
    val selected: MuteDuration? = null,
    /** Formatted end of a timed mute ("until Fri 9:41 AM"), null when unmuted or muted always. */
    val until: String? = null,
    val notifyOnMentions: Boolean = false,
)

interface ChatMuteActions {
    fun onUnmute()
    fun onMute(duration: MuteDuration)
    fun onMentionOverride(enabled: Boolean)
}

@HiltViewModel
class ChatMuteViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val mutes: ChatMuteRepository,
    private val clock: Clock,
) : ViewModel(), ChatMuteActions {
    private val chatId: Ulid? = Ulid.parseOrNull(savedState.toRoute<AetherDestination.ChatMute>().chatId)
    private var pendingOverride = false

    val state: StateFlow<ChatMuteUiState> = (chatId?.let(mutes::observe) ?: emptyFlow())
        .map(::toUi)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), ChatMuteUiState())

    override fun onUnmute() = launch { mutes.unmute(it) }

    /** Picking a window keeps the current override (or the one chosen while unmuted). */
    override fun onMute(duration: MuteDuration) = launch {
        val override = if (state.value.selected != null) state.value.notifyOnMentions else pendingOverride
        mutes.mute(it, duration, override)
    }

    override fun onMentionOverride(enabled: Boolean) {
        pendingOverride = enabled
        launch { mutes.setMentionOverride(it, enabled) }
    }

    private fun launch(block: suspend (Ulid) -> Unit) {
        val chat = chatId ?: return
        viewModelScope.launch { block(chat) }
    }

    private fun toUi(state: MuteState): ChatMuteUiState {
        if (!state.muted) return ChatMuteUiState(notifyOnMentions = pendingOverride)
        val until = state.mutedUntil
        val selected = if (state.forever || until == null) MuteDuration.ALWAYS else closest(until.toEpochMilli() - clock.nowMillis())
        return ChatMuteUiState(
            selected = selected,
            until = if (state.forever) null else until?.let(UNTIL::format),
            notifyOnMentions = state.notifyOnMentions,
        )
    }

    /** The shortest window that still covers the remaining time (a 1 h mute with 20 min left stays "1 hour"). */
    private fun closest(remainingMillis: Long): MuteDuration = MuteDuration.entries.firstOrNull { d ->
        val window = d.duration
        window != null && remainingMillis <= window.toMillis()
    } ?: MuteDuration.ALWAYS

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
        val UNTIL: DateTimeFormatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
    }
}

@Composable
fun ChatMuteRoute(onBack: () -> Unit, onCustomAlerts: () -> Unit, viewModel: ChatMuteViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ChatMuteScreen(state, viewModel, onBack, onCustomAlerts)
}

/** Phase 117 — per-chat mute (1 h, 8 h, 1 week, always) with the "still notify on @mentions and replies" override. */
@Composable
fun ChatMuteScreen(state: ChatMuteUiState, actions: ChatMuteActions, onBack: () -> Unit, onCustomAlerts: () -> Unit) {
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_mute_title), subtitle = null, onBack = onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GroupsCard(horizontalMargin = 0.dp) {
                Option(
                    title = stringResource(R.string.groups_mute_off),
                    subtitle = null,
                    selected = state.selected == null,
                    tag = MuteTags.OFF,
                    onClick = actions::onUnmute,
                )
                MuteDuration.entries.forEach { duration ->
                    val selected = state.selected == duration
                    Option(
                        title = stringResource(duration.label()),
                        subtitle = if (selected) state.until?.let { stringResource(R.string.groups_mute_until, it) } else null,
                        selected = selected,
                        tag = MuteTags.duration(duration),
                        onClick = { actions.onMute(duration) },
                    )
                }
            }
            SectionHeader(stringResource(R.string.groups_mute_exceptions))
            GroupsCard(horizontalMargin = 0.dp) {
                GroupsRow(
                    title = stringResource(R.string.groups_mute_mentions),
                    subtitle = stringResource(R.string.groups_mute_mentions_hint),
                    icon = Icons.Rounded.AlternateEmail,
                    tactile = true,
                    modifier = Modifier
                        .toggleable(state.notifyOnMentions, role = Role.Switch, onValueChange = actions::onMentionOverride)
                        .testTag(MuteTags.MENTIONS),
                ) {
                    AetherCrystalSwitch(
                        checked = state.notifyOnMentions,
                        onCheckedChange = actions::onMentionOverride,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
            GroupsCard(horizontalMargin = 0.dp) {
                GroupsRow(
                    title = stringResource(R.string.groups_mute_custom_alerts),
                    subtitle = stringResource(R.string.groups_mute_custom_alerts_hint),
                    icon = Icons.Rounded.MusicNote,
                    onClick = onCustomAlerts,
                    modifier = Modifier.testTag(MuteTags.CUSTOM_ALERTS),
                )
            }
        }
    }
}

@Composable
private fun Option(title: String, subtitle: String?, selected: Boolean, tag: String, onClick: () -> Unit) {
    GroupsRow(
        title = title,
        subtitle = subtitle,
        icon = if (tag == MuteTags.OFF) Icons.Rounded.Notifications else Icons.Rounded.NotificationsOff,
        tactile = true,
        modifier = Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick).testTag(tag),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(selectedColor = AetherTheme.colors.accent),
        )
    }
}

private fun MuteDuration.label(): Int = when (this) {
    MuteDuration.HOUR_1 -> R.string.groups_mute_1h
    MuteDuration.HOURS_8 -> R.string.groups_mute_8h
    MuteDuration.WEEK_1 -> R.string.groups_mute_week
    MuteDuration.ALWAYS -> R.string.groups_mute_always
}

object MuteTags {
    const val OFF = "mute-off"
    const val MENTIONS = "mute-mentions"
    const val CUSTOM_ALERTS = "mute-custom-alerts"

    fun duration(duration: MuteDuration) = "mute-${duration.name}"
}
