package com.aether.feature.calls.history

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.database.entity.CallLogEntity
import com.aether.core.database.model.CallDirection
import com.aether.core.database.model.CallOutcome
import com.aether.core.database.model.CallType
import com.aether.core.database.relation.CallLogWithPeer
import com.aether.core.webrtc.history.CallQualityGrade
import com.aether.core.webrtc.pip.CallBannerModel
import com.aether.core.webrtc.session.CallDirectionKind
import com.aether.core.webrtc.session.CallPhase
import com.aether.feature.calls.engine.CallHistorySource
import com.aether.feature.calls.engine.OneToOneCallEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withTimeoutOrNull

enum class HistoryFilter { ALL, MISSED }

/** One Call History row (Phase 159). [entry] is the Room row, used for the 1-tap call-back. */
@Immutable
data class CallHistoryRowUi(
    val id: String,
    /** Display name, `null` for an unknown caller or a group call (the screen supplies the label). */
    val name: String?,
    /** Avatar monogram seed: the peer's account id. */
    val avatarSeed: String,
    val group: Boolean,
    val video: Boolean,
    val incoming: Boolean,
    val outcome: CallOutcome,
    val timeLabel: String,
    /** `m:ss` / `h:mm:ss` of the connected part, `null` when the call never connected. */
    val duration: String?,
    val quality: CallQualityGrade?,
    val entry: CallLogEntity,
) {
    val missed: Boolean get() = outcome == CallOutcome.MISSED || outcome == CallOutcome.SILENCED
    val canCallBack: Boolean get() = !group && entry.peerUserId != null
}

/**
 * Calls tab (Phase 159): paged history from Room with an All / Missed filter, the missed-call badge (cleared when the
 * tab opens), 1-tap call-back that jumps to the live call, and the ongoing-call banner (Phase 152) at the top.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CallHistoryViewModel @Inject constructor(
    private val source: CallHistorySource,
    private val engine: OneToOneCallEngine,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) : ViewModel() {
    private val _filter = MutableStateFlow(HistoryFilter.ALL)
    val filter: StateFlow<HistoryFilter> = _filter.asStateFlow()
    private val openCall = Channel<String>(Channel.CONFLATED)

    /** Live call to return to (navigates to its screen). */
    val openCallEvents: Flow<String> = openCall.receiveAsFlow()

    val unreadMissed: StateFlow<Int> = source.unreadMissedCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), 0)

    val calls: Flow<PagingData<CallHistoryRowUi>> = _filter.flatMapLatest { filter ->
        Pager(PagingConfig(pageSize = PAGE_SIZE, enablePlaceholders = false)) {
            if (filter == HistoryFilter.MISSED) source.missed() else source.all()
        }.flow.map { paging -> paging.map { row(it, clock.nowMillis()) } }
    }.cachedIn(viewModelScope + dispatchers.default) // rows format dates: keep that off the main thread

    val banner: StateFlow<CallBannerModel?> = engine.state.flatMapLatest { call ->
        if (call == null) {
            flowOf<CallBannerModel?>(null)
        } else {
            flow<CallBannerModel?> {
                while (true) {
                    emit(CallBannerModel.of(call, clock.nowMillis()))
                    if (call.phase != CallPhase.CONNECTED) break
                    delay(TICK_MS)
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    init {
        viewModelScope.launch { source.markAllRead() }
    }

    fun setFilter(filter: HistoryFilter) {
        _filter.value = filter
    }

    fun callBack(row: CallHistoryRowUi) {
        if (!row.canCallBack || !source.callBack(row.entry)) return
        viewModelScope.launch {
            val call = withTimeoutOrNull(CALL_START_TIMEOUT_MS) {
                engine.state.filterNotNull().first { it.direction == CallDirectionKind.OUTGOING && it.isActive }
            } ?: return@launch
            openCall.send(call.callId)
        }
    }

    companion object {
        private const val PAGE_SIZE = 40
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val TICK_MS = 1_000L
        private const val CALL_START_TIMEOUT_MS = 10_000L

        fun row(
            item: CallLogWithPeer,
            nowMillis: Long,
            zone: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): CallHistoryRowUi {
            val call = item.call
            val group = call.type == CallType.GROUP_VOICE || call.type == CallType.GROUP_VIDEO
            val seconds = call.durationSeconds
            return CallHistoryRowUi(
                id = call.id.toString(),
                name = item.peer?.displayName,
                avatarSeed = call.peerUserId ?: call.callId,
                group = group,
                video = call.type == CallType.VIDEO || call.type == CallType.GROUP_VIDEO,
                incoming = call.direction == CallDirection.INCOMING,
                outcome = call.outcome,
                timeLabel = timeLabel(call.startedAt.toEpochMilli(), nowMillis, zone, locale),
                duration = if (call.connectedAt != null && seconds > 0) CallBannerModel.elapsed(seconds * MILLIS) else null,
                quality = CallQualityGrade.of(call.qualityScore),
                entry = call,
            )
        }

        /** Time only for calls today; date and time otherwise (both in the user's locale and zone). */
        fun timeLabel(atMillis: Long, nowMillis: Long, zone: ZoneId, locale: Locale): String {
            val at = Instant.ofEpochMilli(atMillis).atZone(zone)
            val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
            val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
            return if (at.toLocalDate() == now.toLocalDate()) {
                at.format(time)
            } else {
                at.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale))
            }
        }

        private const val MILLIS = 1_000L
    }
}
