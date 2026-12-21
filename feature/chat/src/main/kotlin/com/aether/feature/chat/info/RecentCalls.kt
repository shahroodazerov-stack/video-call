package com.aether.feature.chat.info

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import com.aether.core.designsystem.glass.AetherGlassSurface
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
    val colors = AetherTheme.colors
    val formatters = rememberChatFormatters()
    AetherGlassSurface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.testTag("info-calls")) {
            Text(
                stringResource(R.string.chat_info_calls),
                style = AetherTheme.typography.labelSmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
            )
            state.calls.forEach { call -> CallRow(call, formatters) { onNavigate(AetherDestination.StartCall(chatId, call.video)) } }
        }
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
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.chat_info_call_back), onClick = onCallBack)
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .testTag("info-call-${call.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            when {
                call.missed -> Icons.AutoMirrored.Rounded.CallMissed
                call.incoming -> Icons.AutoMirrored.Rounded.CallReceived
                else -> Icons.AutoMirrored.Rounded.CallMade
            },
            contentDescription = null,
            tint = if (call.missed) colors.error else colors.inkSecondary,
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = AetherTheme.typography.body, color = if (call.missed) colors.error else colors.ink)
            val detail = formatters.dateTime(call.atMillis) +
                if (call.durationSeconds > 0) " · " + ChatFormatters.duration(call.durationSeconds * MILLIS) else ""
            Text(detail, style = AetherTheme.typography.caption, color = colors.inkSecondary)
        }
        Icon(if (call.video) Icons.Rounded.Videocam else Icons.Rounded.Call, contentDescription = null, tint = colors.inkSecondary)
    }
}

private const val MILLIS = 1_000L
