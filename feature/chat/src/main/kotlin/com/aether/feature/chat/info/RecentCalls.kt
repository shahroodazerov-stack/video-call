package com.aether.feature.chat.info

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.database.dao.CallLogDao
import com.aether.core.database.model.CallDirection
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.CallType
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.IconBead
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatRepository
import com.aether.feature.chat.R
import com.aether.feature.chat.ui.ChatFormatters
import com.aether.feature.chat.ui.rememberChatFormatters
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** One row of a contact's recent calls. */
@Immutable
data class RecentCallUi(
    val id: String,
    val incoming: Boolean,
    val missed: Boolean,
    val video: Boolean,
    val atMillis: Long,
    val durationSeconds: Long,
)

@Immutable
data class RecentCallsUi(val chatId: String? = null, val calls: ImmutableList<RecentCallUi> = persistentListOf())

/** Phase 159 — the last few calls with a contact, on their profile, with a one-tap call back. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class RecentCallsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    chats: ChatRepository,
    callLogs: CallLogDao,
) : ViewModel() {
    private val userId: String = requireNotNull(savedStateHandle.get<String>(ContactInfoViewModel.ARG_USER_ID))

    val state: StateFlow<RecentCallsUi> = flow { emit(chats.directChatWith(userId)) }
        .flatMapLatest { chatId ->
            if (chatId == null) {
                flowOf(RecentCallsUi())
            } else {
                callLogs.observeForChat(chatId, LIMIT).map { rows ->
                    RecentCallsUi(
                        chatId.toString(),
                        rows.map { row ->
                            val call = row.call
                            RecentCallUi(
                                id = call.id.toString(),
                                incoming = call.direction == CallDirection.INCOMING,
                                missed = call.outcome == CallOutcome.MISSED,
                                video = call.type == CallType.VIDEO,
                                atMillis = call.startedAt.toEpochMilli(),
                                durationSeconds = call.durationSeconds,
                            )
                        }.toImmutableList(),
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), RecentCallsUi())

    private companion object {
        const val LIMIT = 5
        const val STOP_MILLIS = 5_000L
    }
}

@Composable
fun RecentCallsRoute(onNavigate: (AetherDestination) -> Unit, viewModel: RecentCallsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    RecentCallsCard(state, onNavigate)
}

/** Nothing is shown until there is at least one call with the contact. */
@Composable
fun RecentCallsCard(state: RecentCallsUi, onNavigate: (AetherDestination) -> Unit) {
    val chatId = state.chatId ?: return
    if (state.calls.isEmpty()) return
    val formatters = rememberChatFormatters()
    Column(Modifier.testTag("info-calls")) {
        SectionTitle(stringResource(R.string.chat_info_calls))
        state.calls.forEach { call -> CallRow(call, formatters) { onNavigate(AetherDestination.StartCall(chatId, call.video)) } }
    }
}

@Composable
private fun CallRow(call: RecentCallUi, formatters: ChatFormatters, onCallBack: () -> Unit) {
    val colors = AetherTheme.colors
    val label = stringResource(
        when {
            call.missed -> R.string.chat_info_call_missed
            call.incoming -> R.string.chat_info_call_incoming
            else -> R.string.chat_info_call_outgoing
        },
    )
    val icon = when {
        call.missed -> AetherIcon.CallMissed
        call.incoming -> AetherIcon.CallIn
        else -> AetherIcon.CallOut
    }
    val callBack = stringResource(R.string.chat_info_call_back)
    val length = if (call.durationSeconds > 0) " · " + ChatFormatters.duration(call.durationSeconds * MILLIS) else ""
    AetherRow(
        title = label,
        titleColor = if (call.missed) colors.error else colors.ink,
        subtitle = formatters.dateTime(call.atMillis) + length,
        onClick = onCallBack,
        leading = { IconBead(icon.image, tint = if (call.missed) colors.error else colors.onControl) },
        trailing = {
            Icon(
                if (call.video) AetherIcon.VideoOn.image else AetherIcon.Calls.image,
                contentDescription = callBack,
                tint = colors.inkSecondary,
                modifier = Modifier.size(22.dp),
            )
        },
        modifier = Modifier.testTag("info-call-${call.id}"),
    )
}

private const val MILLIS = 1_000L
