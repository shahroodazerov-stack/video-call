package com.aether.feature.groups.share

import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.database.dao.UserDao
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.groups.GroupRepository
import com.aether.core.sync.share.CalendarEvent
import com.aether.core.sync.share.CalendarRepository
import com.aether.core.sync.share.DeviceContactReader
import com.aether.core.sync.share.EventDetails
import com.aether.core.sync.share.PickedContact
import com.aether.core.sync.share.RsvpResponse
import com.aether.feature.groups.R
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val STOP_TIMEOUT_MILLIS = 5_000L

// region Contact cards

@Immutable
data class ShareableContact(val userId: String, val displayName: String, val username: String?)

@Immutable
data class PickedContactUi(
    val displayName: String,
    val phoneNumbers: ImmutableList<String>,
    val emails: ImmutableList<String>,
    val organization: String?,
)

@Immutable
data class ShareContactUiState(
    val contacts: ImmutableList<ShareableContact> = persistentListOf(),
    val query: String = "",
    val picked: PickedContactUi? = null,
    val working: Boolean = false,
    @StringRes val message: Int? = null,
)

interface ShareContactActions {
    fun onQuery(value: String)
    fun onShareAether(contact: ShareableContact)
    fun onPhoneContactPicked(uri: Uri?)
    fun onSendPicked()
    fun onClearPicked()
}

/** Phase 116 — share an Aether contact (1-tap "Message on Aether") or a phone contact as a full vCard. */
@HiltViewModel
class ShareContactViewModel @Inject constructor(
    savedState: SavedStateHandle,
    groups: GroupRepository,
    private val messages: MessageRepository,
    private val reader: DeviceContactReader,
) : ViewModel(), ShareContactActions {
    private val chatId: Ulid? = Ulid.parseOrNull(savedState.toRoute<AetherDestination.ShareContact>().chatId)
    private val local = MutableStateFlow(ShareContactUiState())
    private val done = Channel<Unit>(Channel.BUFFERED)
    private var pickedContact: PickedContact? = null

    val sent: Flow<Unit> = done.receiveAsFlow()

    val state: StateFlow<ShareContactUiState> = combine(local, groups.observeContacts()) { ui, contacts ->
        val query = ui.query.trim()
        ui.copy(
            contacts = contacts
                .filter { c -> query.isEmpty() || c.displayName.contains(query, true) || c.username?.contains(query, true) == true }
                .map { ShareableContact(it.userId, it.displayName, it.username) }
                .toImmutableList(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), local.value)

    override fun onQuery(value: String) = local.update { it.copy(query = value) }

    /** Aether contacts are shared by account and name only: their phone number never leaves this device. */
    override fun onShareAether(contact: ShareableContact) =
        send(OutgoingContent.Contact(contact.displayName, emptyList(), aetherUserId = contact.userId))

    override fun onPhoneContactPicked(uri: Uri?) {
        uri ?: return
        viewModelScope.launch {
            val contact = reader.read(uri)
            pickedContact = contact
            local.update {
                it.copy(
                    picked = contact?.let { c ->
                        PickedContactUi(c.displayName, c.phoneNumbers.toImmutableList(), c.emails.toImmutableList(), c.organization)
                    },
                    message = if (contact == null) R.string.groups_share_contact_unreadable else null,
                )
            }
        }
    }

    override fun onSendPicked() {
        val contact = pickedContact ?: return
        send(OutgoingContent.Contact(contact.displayName, contact.phoneNumbers, contact.emails, organization = contact.organization))
    }

    override fun onClearPicked() {
        pickedContact = null
        local.update { it.copy(picked = null) }
    }

    fun onMessageShown() = local.update { it.copy(message = null) }

    private fun send(content: OutgoingContent.Contact) {
        val chat = chatId ?: return
        if (local.value.working) return
        local.update { it.copy(working = true) }
        viewModelScope.launch {
            val ok = runCatching { messages.send(chat, content) }.isSuccess
            local.update { it.copy(working = false, message = if (ok) null else R.string.groups_share_failed) }
            if (ok) done.send(Unit)
        }
    }
}

// endregion
// region Calendar invites

enum class EventLength(val duration: Duration?) {
    MINUTES_30(Duration.ofMinutes(30)),
    HOUR_1(Duration.ofHours(1)),
    HOURS_2(Duration.ofHours(2)),
    ALL_DAY(null),
}

@Immutable
data class CreateEventUiState(
    val title: String = "",
    val date: LocalDate,
    val time: LocalTime,
    val length: EventLength = EventLength.HOUR_1,
    val location: String = "",
    val notes: String = "",
    val working: Boolean = false,
    @StringRes val message: Int? = null,
) {
    val canSend: Boolean get() = title.isNotBlank() && !working
}

interface CreateEventActions {
    fun onTitle(value: String)
    fun onDate(date: LocalDate)
    fun onTime(time: LocalTime)
    fun onLength(length: EventLength)
    fun onLocation(value: String)
    fun onNotes(value: String)
    fun onSend()
}

/** Phase 116 — compose a calendar invite (sent as RFC 5545 text, RSVP-able by every member). */
@HiltViewModel
class CreateEventViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val calendar: CalendarRepository,
    private val clock: Clock,
) : ViewModel(), CreateEventActions {
    private val chatId: Ulid? = Ulid.parseOrNull(savedState.toRoute<AetherDestination.CreateEvent>().chatId)
    private val zone: ZoneId = ZoneId.systemDefault()
    private val local = MutableStateFlow(initial())
    private val done = Channel<Unit>(Channel.BUFFERED)

    val sent: Flow<Unit> = done.receiveAsFlow()
    val state: StateFlow<CreateEventUiState> = local

    override fun onTitle(value: String) = local.update { it.copy(title = value.take(MAX_TITLE)) }

    override fun onDate(date: LocalDate) = local.update { it.copy(date = date) }

    override fun onTime(time: LocalTime) = local.update { it.copy(time = time) }

    override fun onLength(length: EventLength) = local.update { it.copy(length = length) }

    override fun onLocation(value: String) = local.update { it.copy(location = value.take(MAX_TEXT)) }

    override fun onNotes(value: String) = local.update { it.copy(notes = value.take(MAX_TEXT)) }

    override fun onSend() {
        val chat = chatId ?: return
        val form = local.value
        if (!form.canSend) return
        local.update { it.copy(working = true) }
        viewModelScope.launch {
            val event = toEvent(form)
            val ok = runCatching { calendar.send(chat, event) }.isSuccess
            local.update { it.copy(working = false, message = if (ok) null else R.string.groups_share_failed) }
            if (ok) done.send(Unit)
        }
    }

    fun onMessageShown() = local.update { it.copy(message = null) }

    private fun toEvent(form: CreateEventUiState): CalendarEvent {
        val duration = form.length.duration
        val start = if (duration == null) form.date.atStartOfDay(zone) else form.date.atTime(form.time).atZone(zone)
        val end = if (duration == null) start.plusDays(1) else start.plus(duration)
        return CalendarEvent(
            uid = "${UUID.randomUUID()}@aether",
            title = form.title.trim(),
            start = start.toInstant(),
            end = end.toInstant(),
            allDay = duration == null,
            location = form.location.trim().ifEmpty { null },
            description = form.notes.trim().ifEmpty { null },
            zone = zone,
        )
    }

    private fun initial(): CreateEventUiState {
        val now = Instant.ofEpochMilli(clock.nowMillis()).atZone(zone)
        val nextHour = now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        return CreateEventUiState(
            date = nextHour.toLocalDate(),
            time = nextHour.toLocalTime(),
        )
    }

    private companion object {
        const val MAX_TITLE = 120
        const val MAX_TEXT = 1_000
    }
}

@Immutable
data class RsvpRowUi(val userId: String, val name: String, val response: RsvpResponse)

@Immutable
data class EventUiState(
    val loading: Boolean = true,
    val title: String = "",
    val whenText: String = "",
    val location: String? = null,
    val notes: String? = null,
    val organizer: String? = null,
    val isOrganizer: Boolean = false,
    val mine: RsvpResponse? = null,
    val going: Int = 0,
    val maybe: Int = 0,
    val declined: Int = 0,
    val responses: ImmutableList<RsvpRowUi> = persistentListOf(),
)

/** The parts of an event the platform "Add to calendar" insert intent needs. */
data class CalendarInsert(
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val allDay: Boolean,
    val location: String?,
    val notes: String?,
)

interface EventActions {
    fun onRespond(response: RsvpResponse)
}

/** Phase 116 — the invite card's detail: RSVP, everyone's answers and "Add to calendar". */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class EventViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val calendar: CalendarRepository,
    users: UserDao,
) : ViewModel(), EventActions {
    private val route = savedState.toRoute<AetherDestination.CalendarEvent>()
    private val chatId: Ulid? = Ulid.parseOrNull(route.chatId)
    private val messageId: Ulid? = Ulid.parseOrNull(route.messageId)
    private val details: Flow<EventDetails?> = messageId?.let { calendar.observe(it) } ?: flowOf(null)

    val state: StateFlow<EventUiState> = details.flatMapLatest { d ->
        if (d == null) {
            flowOf(EventUiState(loading = false))
        } else {
            flow {
                val ids = (d.responses.keys + listOfNotNull(d.organizerUserId)).toList()
                emit(toUi(d, users.getAll(ids).associate { it.id to it.displayName }))
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), EventUiState())

    /** Current event for the platform calendar insert, or null while loading. */
    fun insert(): CalendarInsert? = latest?.event?.let {
        CalendarInsert(it.title, it.start.toEpochMilli(), it.end.toEpochMilli(), it.allDay, it.location, it.description)
    }

    private var latest: EventDetails? = null

    override fun onRespond(response: RsvpResponse) {
        val chat = chatId ?: return
        val id = messageId ?: return
        val uid = latest?.event?.uid ?: return
        viewModelScope.launch { calendar.respond(chat, id, uid, response) }
    }

    private fun toUi(details: EventDetails, names: Map<String, String>): EventUiState {
        latest = details
        val counts = details.responses.values.groupingBy { it }.eachCount()
        return EventUiState(
            loading = false,
            title = details.event.title,
            whenText = whenText(details.event),
            location = details.event.location,
            notes = details.event.description,
            organizer = details.organizerUserId?.let { names[it] ?: it },
            isOrganizer = details.isOrganizer,
            mine = details.mine,
            going = counts[RsvpResponse.GOING] ?: 0,
            maybe = counts[RsvpResponse.MAYBE] ?: 0,
            declined = counts[RsvpResponse.DECLINED] ?: 0,
            responses = details.responses.entries
                .map { (user, response) -> RsvpRowUi(user, names[user] ?: user, response) }
                .sortedWith(compareBy({ it.response.ordinal }, { it.name.lowercase() }))
                .toImmutableList(),
        )
    }

    companion object {
        /** "Sat, Dec 19, 2026 · 9:00 PM – 11:30 PM" in the device zone; all-day events show dates only. */
        fun whenText(event: CalendarEvent, zone: ZoneId = ZoneId.systemDefault()): String {
            val start = event.start.atZone(if (event.allDay) event.zone else zone)
            val end = event.end.atZone(if (event.allDay) event.zone else zone)
            val day = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)
            val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
            return if (event.allDay) {
                val last = end.minusDays(1)
                if (last.toLocalDate() <= start.toLocalDate()) day.format(start) else "${day.format(start)} – ${day.format(last)}"
            } else if (start.toLocalDate() == end.toLocalDate()) {
                "${day.format(start)} · ${time.format(start)} – ${time.format(end)}"
            } else {
                "${day.format(start)} ${time.format(start)} – ${day.format(end)} ${time.format(end)}"
            }
        }
    }
}

// endregion
