package com.aether.feature.groups.share

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherMomentDrums
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.share.RsvpResponse
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.PageButton
import com.aether.feature.groups.common.PageMargin
import com.aether.feature.groups.common.PageNote
import com.aether.feature.groups.common.PersonRow
import java.time.LocalDate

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
    AetherPage(
        title = stringResource(R.string.groups_share_contact_title),
        onBack = onBack,
        listModifier = Modifier.testTag(ShareTags.CONTACT_LIST),
        overlay = { AetherSnackbarHost(snackbar) },
        below = {
            if (state.picked == null) {
                AetherTextField(
                    state.query,
                    actions::onQuery,
                    placeholder = stringResource(R.string.groups_share_contact_search),
                    leading = { Icon(AetherIcon.Search.image, contentDescription = null, tint = AetherTheme.colors.inkSecondary) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 6.dp).testTag(ShareTags.CONTACT_SEARCH),
                )
            }
        },
    ) {
        val picked = state.picked
        if (picked != null) {
            item(key = "picked") { PickedContactPreview(picked, state.working, actions) }
            return@AetherPage
        }
        item(key = "phone") {
            GroupsRow(
                title = stringResource(R.string.groups_share_contact_phone),
                subtitle = stringResource(R.string.groups_share_contact_phone_hint),
                icon = AetherIcon.ContactCard.image,
                onClick = onPickPhoneContact,
                modifier = Modifier.testTag(ShareTags.PICK_PHONE),
            )
        }
        item(key = "header") { SectionTitle(stringResource(R.string.groups_share_contact_aether)) }
        if (state.contacts.isEmpty()) {
            item(key = "empty") {
                EmptyState(
                    icon = AetherIcon.Person.image,
                    title = stringResource(R.string.groups_share_contact_empty),
                    body = stringResource(R.string.groups_share_contact_aether_hint),
                )
            }
        }
        items(state.contacts, key = { it.userId }) { contact ->
            PersonRow(
                id = contact.userId,
                name = contact.displayName,
                username = contact.username,
                avatarPath = null,
                enabled = !state.working,
                onClick = { actions.onShareAether(contact) },
                modifier = Modifier.animateItem().testTag(ShareTags.contact(contact.userId)),
            )
        }
    }
}

@Composable
private fun PickedContactPreview(picked: PickedContactUi, working: Boolean, actions: ShareContactActions) {
    val colors = AetherTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(top = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        AetherAvatar(AvatarUiModel(picked.displayName, picked.displayName, null), size = 132.dp, contentDescription = null)
        Text(
            picked.displayName,
            style = AetherTheme.typography.headline,
            color = colors.ink,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 14.dp).semantics { heading() },
        )
        picked.organization?.let { Text(it, style = AetherTheme.typography.body, color = colors.inkSecondary) }
        picked.phoneNumbers.forEach { Text("\u2068$it\u2069", style = AetherTheme.typography.body, color = colors.ink) }
        picked.emails.forEach { Text(it, style = AetherTheme.typography.body, color = colors.inkSecondary) }
        PageNote(stringResource(R.string.groups_share_contact_privacy), Modifier.padding(top = 14.dp))
        PageButton(
            text = stringResource(R.string.groups_share_contact_send),
            onClick = actions::onSendPicked,
            busy = working,
            modifier = Modifier.testTag(ShareTags.SEND_CONTACT),
        )
        AetherQuietButton(
            text = stringResource(R.string.groups_cancel),
            onClick = actions::onClearPicked,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin),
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
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CreateEventScreen(
    state: CreateEventUiState,
    actions: CreateEventActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
) {
    AetherPage(
        title = stringResource(R.string.groups_event_create_title),
        onBack = onBack,
        spacing = 14.dp,
        overlay = { AetherSnackbarHost(snackbar) },
    ) {
        item(key = "title") {
            AetherTextField(
                state.title,
                actions::onTitle,
                label = stringResource(R.string.groups_event_title),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin).testTag(ShareTags.EVENT_TITLE),
            )
        }
        item(key = "length") {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = PageMargin),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EventLength.entries.forEach { length ->
                    AetherChip(
                        label = stringResource(length.label()),
                        selected = state.length == length,
                        role = Role.RadioButton,
                        onClick = { actions.onLength(length) },
                        modifier = Modifier.testTag(ShareTags.length(length)),
                    )
                }
            }
        }
        item(key = "moment") {
            val today = remember { LocalDate.now() }
            AetherMomentDrums(
                day = state.date,
                time = state.time.takeIf { state.length != EventLength.ALL_DAY },
                onChange = { day, time ->
                    if (day != state.date) actions.onDate(day)
                    if (time != null && time != state.time) actions.onTime(time)
                },
                first = minOf(today, state.date),
                days = DAYS_AHEAD,
                modifier = Modifier.padding(horizontal = PageMargin).testTag(ShareTags.EVENT_MOMENT),
            )
        }
        item(key = "place") {
            AetherTextField(
                state.location,
                actions::onLocation,
                label = stringResource(R.string.groups_event_location),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin).testTag(ShareTags.EVENT_LOCATION),
            )
        }
        item(key = "notes") {
            AetherTextField(
                state.notes,
                actions::onNotes,
                label = stringResource(R.string.groups_event_notes),
                singleLine = false,
                minLines = 2,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin).testTag(ShareTags.EVENT_NOTES),
            )
        }
        item(key = "send") {
            PageButton(
                text = stringResource(R.string.groups_event_send),
                onClick = actions::onSend,
                enabled = state.canSend,
                busy = state.working,
                modifier = Modifier.testTag(ShareTags.EVENT_SEND),
            )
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
    val colors = AetherTheme.colors
    AetherPage(
        title = stringResource(R.string.groups_event_title_bar),
        subtitle = state.organizer,
        onBack = onBack,
        listModifier = Modifier.testTag(ShareTags.EVENT_LIST),
    ) {
        if (!state.loading && state.title.isEmpty()) {
            item(key = "missing") { EmptyState(AetherIcon.CalendarOff.image, stringResource(R.string.groups_event_missing)) }
            return@AetherPage
        }
        item(key = "summary") {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(state.title, style = AetherTheme.typography.headline, color = colors.ink)
                Text(state.whenText, style = AetherTheme.typography.body, color = colors.ink)
                state.location?.let { Text(it, style = AetherTheme.typography.body, color = colors.inkSecondary) }
                state.notes?.let { Text(it, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary) }
            }
        }
        item(key = "rsvp") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RsvpResponse.entries.forEach { response ->
                    AetherChip(
                        label = stringResource(response.label(), response.count(state)),
                        selected = state.mine == response,
                        role = Role.RadioButton,
                        onClick = { actions.onRespond(response) },
                        modifier = Modifier.testTag(ShareTags.rsvp(response)),
                    )
                }
            }
        }
        item(key = "add") {
            GroupsRow(
                title = stringResource(R.string.groups_event_add_to_calendar),
                icon = AetherIcon.Calendar.image,
                onClick = onAddToCalendar,
                modifier = Modifier.testTag(ShareTags.ADD_TO_CALENDAR),
            )
        }
        if (state.responses.isNotEmpty()) item(key = "who") { SectionTitle(stringResource(R.string.groups_event_responses)) }
        items(state.responses, key = { it.userId }) { row ->
            AetherRow(
                title = row.name,
                subtitle = stringResource(row.response.answer()),
                leading = { AetherAvatar(AvatarUiModel(row.userId, row.name, null), size = 48.dp, contentDescription = null) },
            )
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
    const val EVENT_MOMENT = "event-moment"
    const val EVENT_LOCATION = "event-location"
    const val EVENT_NOTES = "event-notes"
    const val EVENT_SEND = "event-send"
    const val EVENT_LIST = "event-list"
    const val ADD_TO_CALENDAR = "event-add-to-calendar"

    fun contact(userId: String) = "share-contact-$userId"
    fun length(length: EventLength) = "event-length-${length.name}"
    fun rsvp(response: RsvpResponse) = "event-rsvp-${response.name}"
}

/** An event can be set for any day of the coming year. */
private const val DAYS_AHEAD = 366

// endregion
