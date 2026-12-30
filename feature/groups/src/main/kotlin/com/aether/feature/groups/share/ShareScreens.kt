package com.aether.feature.groups.share

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.EventAvailable
import androidx.compose.material.icons.rounded.EventBusy
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.share.RsvpResponse
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsEmptyState
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTextField
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.SectionHeader
import java.time.LocalDate
import java.time.LocalTime

// region Contact cards

@Composable
fun ShareContactRoute(onBack: () -> Unit, viewModel: ShareContactViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        viewModel.onPhoneContactPicked(result.data?.data)
    }
    LaunchedEffect(viewModel) { viewModel.sent.collect { onBack() } }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    ShareContactScreen(state, viewModel, onBack, snackbar, onPickPhoneContact = {
        runCatching {
            picker.launch(Intent(Intent.ACTION_PICK).setType(ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE))
        }.onFailure { if (it !is ActivityNotFoundException) throw it }
    })
}

@Composable
fun ShareContactScreen(
    state: ShareContactUiState,
    actions: ShareContactActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
    onPickPhoneContact: () -> Unit,
) {
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_share_contact_title), subtitle = null, onBack = onBack) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        val picked = state.picked
        if (picked != null) {
            PickedContactPreview(picked, state.working, actions, Modifier.padding(padding))
            return@AetherScaffold
        }
        LazyColumn(Modifier.fillMaxSize().testTag(ShareTags.CONTACT_LIST), contentPadding = padding) {
            item(key = "search") {
                GroupsTextField(
                    state.query,
                    actions::onQuery,
                    stringResource(R.string.groups_share_contact_search),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    fieldTag = ShareTags.CONTACT_SEARCH,
                )
            }
            item(key = "phone") {
                GroupsCard(Modifier.padding(vertical = 4.dp)) {
                    GroupsRow(
                        title = stringResource(R.string.groups_share_contact_phone),
                        subtitle = stringResource(R.string.groups_share_contact_phone_hint),
                        icon = Icons.Rounded.Contacts,
                        onClick = onPickPhoneContact,
                        modifier = Modifier.testTag(ShareTags.PICK_PHONE),
                    )
                }
            }
            item(key = "header") { SectionHeader(stringResource(R.string.groups_share_contact_aether)) }
            if (state.contacts.isEmpty()) {
                item(key = "empty") {
                    GroupsEmptyState(
                        stringResource(R.string.groups_share_contact_empty),
                        stringResource(R.string.groups_share_contact_aether_hint),
                    )
                }
            }
            items(state.contacts, key = { it.userId }) { contact ->
                GroupsCard(Modifier.padding(vertical = 3.dp), elevated = false) {
                    GroupsRow(
                        title = contact.displayName,
                        subtitle = contact.username?.let { "@$it" },
                        icon = Icons.Rounded.Person,
                        onClick = if (state.working) null else ({ actions.onShareAether(contact) }),
                        modifier = Modifier.testTag(ShareTags.contact(contact.userId)),
                    )
                }
            }
        }
    }
}

@Composable
private fun PickedContactPreview(picked: PickedContactUi, working: Boolean, actions: ShareContactActions, modifier: Modifier) {
    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GroupsCard(horizontalMargin = 0.dp) {
            GroupsRow(title = picked.displayName, subtitle = picked.organization, icon = Icons.Rounded.Person)
            val detail = Modifier.padding(horizontal = 66.dp, vertical = 4.dp)
            picked.phoneNumbers.forEach { Text(it, style = AetherTheme.typography.body, color = AetherTheme.colors.ink, modifier = detail) }
            picked.emails.forEach {
                Text(it, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary, modifier = detail)
            }
            Spacer(Modifier.size(8.dp))
        }
        Text(
            stringResource(R.string.groups_share_contact_privacy),
            style = AetherTheme.typography.caption,
            color = AetherTheme.colors.inkTertiary,
        )
        PrimaryPillButton(
            text = stringResource(R.string.groups_share_contact_send),
            onClick = actions::onSendPicked,
            busy = working,
            modifier = Modifier.fillMaxWidth().testTag(ShareTags.SEND_CONTACT),
        )
        AetherSecondaryCeramicButton(
            text = stringResource(R.string.groups_cancel),
            onClick = actions::onClearPicked,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// endregion
// region Calendar invites

@Composable
fun CreateEventRoute(onBack: () -> Unit, viewModel: CreateEventViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(viewModel) { viewModel.sent.collect { onBack() } }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    CreateEventScreen(
        state = state,
        actions = viewModel,
        onBack = onBack,
        snackbar = snackbar,
        onPickDate = {
            val date = state.date
            val onSet = DatePickerDialog.OnDateSetListener { _, y, m, d -> viewModel.onDate(LocalDate.of(y, m + 1, d)) }
            DatePickerDialog(context, onSet, date.year, date.monthValue - 1, date.dayOfMonth)
                .show()
        },
        onPickTime = {
            val is24 = DateFormat.is24HourFormat(context)
            TimePickerDialog(context, { _, h, min -> viewModel.onTime(LocalTime.of(h, min)) }, state.time.hour, state.time.minute, is24)
                .show()
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateEventScreen(
    state: CreateEventUiState,
    actions: CreateEventActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
) {
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_event_create_title), subtitle = null, onBack = onBack) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GroupsTextField(state.title, actions::onTitle, stringResource(R.string.groups_event_title), fieldTag = ShareTags.EVENT_TITLE)
            GroupsCard(horizontalMargin = 0.dp) {
                GroupsRow(
                    title = state.dateLabel,
                    icon = Icons.Rounded.CalendarMonth,
                    onClick = onPickDate,
                    modifier = Modifier.testTag(ShareTags.EVENT_DATE),
                )
                if (state.length != EventLength.ALL_DAY) {
                    GroupsRow(
                        title = state.timeLabel,
                        icon = Icons.Rounded.Schedule,
                        onClick = onPickTime,
                        modifier = Modifier.testTag(ShareTags.EVENT_TIME),
                    )
                }
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EventLength.entries.forEach { length ->
                        FilterChip(
                            selected = state.length == length,
                            onClick = { actions.onLength(length) },
                            label = { Text(stringResource(length.label())) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = AetherTheme.colors.accent.copy(alpha = 0.18f),
                                selectedLabelColor = AetherTheme.colors.ink,
                                labelColor = AetherTheme.colors.inkSecondary,
                            ),
                            modifier = Modifier.testTag(ShareTags.length(length)),
                        )
                    }
                }
            }
            GroupsTextField(
                state.location,
                actions::onLocation,
                stringResource(R.string.groups_event_location),
                fieldTag = ShareTags.EVENT_LOCATION,
            )
            GroupsTextField(
                state.notes,
                actions::onNotes,
                stringResource(R.string.groups_event_notes),
                singleLine = false,
                minLines = 2,
                fieldTag = ShareTags.EVENT_NOTES,
            )
            PrimaryPillButton(
                text = stringResource(R.string.groups_event_send),
                onClick = actions::onSend,
                enabled = state.canSend,
                busy = state.working,
                modifier = Modifier.fillMaxWidth().testTag(ShareTags.EVENT_SEND),
            )
            Spacer(Modifier.size(24.dp))
        }
    }
}

@Composable
fun EventRoute(onBack: () -> Unit, viewModel: EventViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    EventScreen(state, viewModel, onBack, onAddToCalendar = {
        viewModel.insert()?.let { insert ->
            val intent = Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, insert.title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, insert.startMillis)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, insert.endMillis)
                .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, insert.allDay)
            insert.location?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
            insert.notes?.let { intent.putExtra(CalendarContract.Events.DESCRIPTION, it) }
            runCatching { context.startActivity(intent) }.onFailure { if (it !is ActivityNotFoundException) throw it }
        }
    })
}

@Composable
fun EventScreen(state: EventUiState, actions: EventActions, onBack: () -> Unit, onAddToCalendar: () -> Unit) {
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_event_title_bar), subtitle = state.organizer, onBack = onBack) },
    ) { padding ->
        if (!state.loading && state.title.isEmpty()) {
            GroupsEmptyState(stringResource(R.string.groups_event_missing), "", Modifier.padding(padding))
            return@AetherScaffold
        }
        LazyColumn(Modifier.fillMaxSize().testTag(ShareTags.EVENT_LIST), contentPadding = padding) {
            item(key = "summary") {
                GroupsCard(Modifier.padding(top = 8.dp, bottom = 10.dp), elevated = true) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(state.title, style = AetherTheme.typography.title, color = AetherTheme.colors.ink)
                        Text(state.whenText, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
                        state.location?.let { Text(it, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary) }
                        state.notes?.let { Text(it, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkTertiary) }
                    }
                }
            }
            item(key = "rsvp") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RsvpResponse.entries.forEach { response ->
                        FilterChip(
                            selected = state.mine == response,
                            onClick = { actions.onRespond(response) },
                            label = { Text(stringResource(response.label(), response.count(state))) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = AetherTheme.colors.accent.copy(alpha = 0.18f),
                                selectedLabelColor = AetherTheme.colors.ink,
                                labelColor = AetherTheme.colors.inkSecondary,
                            ),
                            modifier = Modifier.testTag(ShareTags.rsvp(response)),
                        )
                    }
                }
            }
            item(key = "add") {
                GroupsCard(Modifier.padding(vertical = 12.dp)) {
                    GroupsRow(
                        title = stringResource(R.string.groups_event_add_to_calendar),
                        icon = Icons.Rounded.EventAvailable,
                        onClick = onAddToCalendar,
                        modifier = Modifier.testTag(ShareTags.ADD_TO_CALENDAR),
                    )
                }
            }
            if (state.responses.isNotEmpty()) item(key = "who") { SectionHeader(stringResource(R.string.groups_event_responses)) }
            items(state.responses, key = { it.userId }) { row ->
                GroupsCard(Modifier.padding(vertical = 3.dp), elevated = false) {
                    GroupsRow(
                        title = row.name,
                        subtitle = stringResource(row.response.answer()),
                        icon = when (row.response) {
                            RsvpResponse.GOING -> Icons.Rounded.EventAvailable
                            RsvpResponse.MAYBE -> Icons.AutoMirrored.Rounded.HelpOutline
                            RsvpResponse.DECLINED -> Icons.Rounded.EventBusy
                        },
                    )
                }
            }
        }
    }
}

private fun EventLength.label(): Int = when (this) {
    EventLength.MINUTES_30 -> R.string.groups_event_30m
    EventLength.HOUR_1 -> R.string.groups_event_1h
    EventLength.HOURS_2 -> R.string.groups_event_2h
    EventLength.ALL_DAY -> R.string.groups_event_all_day
}

private fun RsvpResponse.label(): Int = when (this) {
    RsvpResponse.GOING -> R.string.groups_event_going_count
    RsvpResponse.MAYBE -> R.string.groups_event_maybe_count
    RsvpResponse.DECLINED -> R.string.groups_event_declined_count
}

private fun RsvpResponse.answer(): Int = when (this) {
    RsvpResponse.GOING -> R.string.groups_event_going
    RsvpResponse.MAYBE -> R.string.groups_event_maybe
    RsvpResponse.DECLINED -> R.string.groups_event_declined
}

private fun RsvpResponse.count(state: EventUiState): Int = when (this) {
    RsvpResponse.GOING -> state.going
    RsvpResponse.MAYBE -> state.maybe
    RsvpResponse.DECLINED -> state.declined
}

object ShareTags {
    const val CONTACT_LIST = "share-contact-list"
    const val CONTACT_SEARCH = "share-contact-search"
    const val PICK_PHONE = "share-contact-phone"
    const val SEND_CONTACT = "share-contact-send"
    const val EVENT_TITLE = "event-title"
    const val EVENT_DATE = "event-date"
    const val EVENT_TIME = "event-time"
    const val EVENT_LOCATION = "event-location"
    const val EVENT_NOTES = "event-notes"
    const val EVENT_SEND = "event-send"
    const val EVENT_LIST = "event-list"
    const val ADD_TO_CALENDAR = "event-add-to-calendar"

    fun contact(userId: String) = "share-contact-$userId"
    fun length(length: EventLength) = "event-length-${length.name}"
    fun rsvp(response: RsvpResponse) = "event-rsvp-${response.name}"
}

// endregion
