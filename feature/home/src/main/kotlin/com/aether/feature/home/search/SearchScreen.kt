package com.aether.feature.home.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherChip
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.BackPebble
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.matter.swell
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.ui.kindLabel

object SearchTestTags {
    const val FIELD = "search-field"
    const val LIST = "search-list"
    const val IDLE = "search-idle"
    const val EMPTY = "search-empty"
    fun chip(filter: SearchFilter) = "search-chip-${filter.name}"
    fun person(id: String) = "search-person-$id"
    fun chat(id: String) = "search-chat-$id"
    fun message(id: String) = "search-message-$id"
    fun snippet(id: String) = "search-snippet-$id"
}

@Immutable
class SearchActions(
    val onBack: () -> Unit,
    val onQuery: (String) -> Unit,
    val onFilter: (SearchFilter) -> Unit,
    val onOpenChat: (chatId: String, messageId: String?) -> Unit,
    val onOpenPerson: (userId: String, chatId: String?) -> Unit,
)

/** Looks through people, chats and messages on this phone while the query is being typed. */
@Composable
fun SearchScreen(state: SearchUiState, actions: SearchActions, modifier: Modifier = Modifier, autoFocus: Boolean = true) {
    val focus = remember { FocusRequester() }
    if (autoFocus) LaunchedEffect(Unit) { focus.requestFocus() }
    AetherScaffold(modifier = modifier, topBar = { SearchHeader(state, actions, focus) }) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag(SearchTestTags.LIST),
            contentPadding = PaddingValues(top = insets.calculateTopPadding() + 8.dp, bottom = insets.calculateBottomPadding() + 28.dp),
        ) {
            when {
                state.idle -> item(key = "idle") { Hint(AetherIcon.Search, stringResource(R.string.search_idle), SearchTestTags.IDLE) }
                state.noResults -> item(key = "empty") {
                    Hint(AetherIcon.Help, stringResource(R.string.search_empty, state.query.trim()), SearchTestTags.EMPTY)
                }
                else -> results(state, actions)
            }
        }
    }
}

@Composable
private fun SearchHeader(state: SearchUiState, actions: SearchActions, focus: FocusRequester) {
    val placeholder = state.scopedTitle?.let { stringResource(R.string.search_in_chat, it) } ?: stringResource(R.string.search_placeholder)
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BackPebble(actions.onBack, contentDescription = stringResource(R.string.search_back))
            AetherTextField(
                value = state.query,
                onValueChange = actions.onQuery,
                placeholder = placeholder,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                leading = { Icon(AetherIcon.Search.image, contentDescription = null, modifier = Modifier.size(20.dp)) },
                modifier = Modifier.weight(1f).focusRequester(focus).testTag(SearchTestTags.FIELD),
            )
        }
        // Once something is typed the hint is gone, but it still matters that only one chat is searched.
        if (state.scopedTitle != null && state.query.isNotEmpty()) {
            Text(
                placeholder,
                style = AetherTheme.typography.caption,
                color = AetherTheme.colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 84.dp, end = 16.dp, bottom = 6.dp),
            )
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchFilter.entries.forEach { filter ->
                AetherChip(
                    label = filterLabel(filter),
                    selected = state.filter == filter,
                    onClick = { actions.onFilter(filter) },
                    bare = true,
                    role = Role.Checkbox,
                    modifier = Modifier.testTag(SearchTestTags.chip(filter)),
                )
            }
        }
    }
}

private fun LazyListScope.results(state: SearchUiState, actions: SearchActions) {
    if (state.people.isNotEmpty()) {
        item(key = "people-header") { SectionTitle(stringResource(R.string.search_people)) }
        items(state.people, key = { "p-${it.userId}" }) { person ->
            AetherRow(
                title = person.name,
                subtitle = person.username?.let { "@$it" },
                subtitleLines = 1,
                onClick = { actions.onOpenPerson(person.userId, person.chatId) },
                modifier = Modifier.testTag(SearchTestTags.person(person.userId)),
                leading = { AetherAvatar(person.avatar, size = 50.dp, contentDescription = null) },
            )
        }
    }
    if (state.chats.isNotEmpty()) {
        item(key = "chats-header") { SectionTitle(stringResource(R.string.search_chats)) }
        items(state.chats, key = { "c-${it.chatId}" }) { chat ->
            AetherRow(
                title = chat.title,
                onClick = { actions.onOpenChat(chat.chatId, null) },
                modifier = Modifier.testTag(SearchTestTags.chat(chat.chatId)),
                leading = { AetherAvatar(chat.avatar, size = 50.dp, contentDescription = null) },
            )
        }
    }
    if (state.messages.isNotEmpty()) {
        item(key = "messages-header") { SectionTitle(stringResource(R.string.search_messages)) }
        items(state.messages, key = { "m-${it.id}" }) { MessageResult(it, actions) }
    }
}

@Composable
private fun MessageResult(message: MessageResultUi, actions: SearchActions, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val press = rememberPress()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .squish(press, give = Give.Stiff)
            .swell(press)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button) {
                actions.onOpenChat(message.chatId, message.id)
            }
            .testTag(SearchTestTags.message(message.id))
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = message.chatTitle,
                style = AetherTheme.typography.bodyEmphasis,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            Text(text = message.time, style = AetherTheme.typography.timestamp, color = colors.inkSecondary)
        }
        Text(
            text = highlighted(message),
            style = AetherTheme.typography.bodySmall,
            color = colors.inkSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(SearchTestTags.snippet(message.id)),
        )
    }
}

@Composable
private fun highlighted(message: MessageResultUi): AnnotatedString {
    val colors = AetherTheme.colors
    val body = message.text.ifBlank { kindLabel(message.kind) }
    val prefix = message.sender?.let { "$it: " }.orEmpty()
    val match = SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.ink, background = colors.accent.copy(alpha = MATCH_ALPHA))
    return buildAnnotatedString {
        if (prefix.isNotEmpty()) {
            pushStyle(SpanStyle(color = colors.ink))
            append(prefix)
            pop()
        }
        append(body)
        if (message.text.isNotBlank()) {
            message.matches.forEach { range ->
                if (range.first >= 0 && range.last < body.length) {
                    addStyle(match, prefix.length + range.first, prefix.length + range.last + 1)
                }
            }
        }
    }
}

@Composable
private fun Hint(icon: AetherIcon, text: String, tag: String) {
    Column(Modifier.fillMaxWidth().padding(36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        PlayBubble(120.dp, Modifier.padding(bottom = 22.dp), seed = icon.ordinal * 0.6f) {
            Icon(icon.image, contentDescription = null, tint = AetherTheme.colors.ink, modifier = Modifier.size(34.dp))
        }
        Text(
            text = text,
            style = AetherTheme.typography.body,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag(tag),
        )
    }
}

@Composable
private fun filterLabel(filter: SearchFilter): String = stringResource(
    when (filter) {
        SearchFilter.Photos -> R.string.search_filter_photos
        SearchFilter.Videos -> R.string.search_filter_videos
        SearchFilter.Links -> R.string.search_filter_links
        SearchFilter.Documents -> R.string.search_filter_documents
        SearchFilter.Audio -> R.string.search_filter_audio
        SearchFilter.Unread -> R.string.search_filter_unread
    },
)

private const val MATCH_ALPHA = 0.24f
