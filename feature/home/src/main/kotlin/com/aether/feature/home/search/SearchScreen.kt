package com.aether.feature.home.search

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.glass.aetherGlassSource
import com.aether.core.designsystem.glass.rememberAetherGlassState
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.ui.ChatSlabShape
import com.aether.feature.home.ui.SmartFilterPill
import com.aether.feature.home.ui.kindLabel
import com.aether.feature.home.ui.orbIconTint
import com.aether.feature.home.ui.scrollDepthParallax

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

/** Phase 088 — global instant search: a recessed smoked-glass capsule and filter pills over carved-ceramic result slabs. */
@Composable
fun SearchScreen(state: SearchUiState, actions: SearchActions, modifier: Modifier = Modifier, autoFocus: Boolean = true) {
    val colors = AetherTheme.colors
    val haze = rememberAetherGlassState()
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val focus = remember { FocusRequester() }
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val parallaxEnabled = !AetherTheme.motion.reducedMotion && !AetherTheme.ecoMode
    var barHeight by remember { mutableStateOf(BAR_HEIGHT) }
    if (autoFocus) LaunchedEffect(Unit) { focus.requestFocus() }
    CompositionLocalProvider(LocalAetherHazeState provides haze) {
        Box(modifier.fillMaxSize().background(colors.canvas)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().aetherGlassSource(haze).testTag(SearchTestTags.LIST),
                contentPadding = PaddingValues(top = barHeight + 8.dp, bottom = insets.calculateBottomPadding() + 28.dp),
            ) {
                when {
                    state.idle -> item(key = "idle") { Hint(stringResource(R.string.search_idle), SearchTestTags.IDLE) }
                    state.noResults -> item(key = "empty") {
                        Hint(stringResource(R.string.search_empty, state.query.trim()), SearchTestTags.EMPTY)
                    }
                    else -> results(state, actions, listState, parallaxEnabled)
                }
            }
            SearchHeaderBar(
                state = state,
                actions = actions,
                topInset = insets.calculateTopPadding(),
                focusRequester = focus,
                onMeasured = { barHeight = with(density) { it.toDp() } },
            )
        }
    }
}

@Composable
private fun SearchHeaderBar(
    state: SearchUiState,
    actions: SearchActions,
    topInset: Dp,
    focusRequester: FocusRequester,
    onMeasured: (Int) -> Unit,
) {
    val colors = AetherTheme.colors
    val placeholder = state.scopedTitle?.let { stringResource(R.string.search_in_chat, it) }
        ?: stringResource(R.string.search_placeholder)
    AetherGlassSurface(
        modifier = Modifier.fillMaxWidth().onSizeChanged { onMeasured(it.height) },
        shape = RectangleShape,
        tint = colors.surfaceGlass,
        spec = SearchHeaderGlassSpec,
    ) {
        Column(Modifier.padding(top = topInset)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AetherOrbButton(
                    onClick = actions.onBack,
                    contentDescription = stringResource(R.string.search_back),
                    size = SEARCH_BACK_ORB_SIZE,
                    style = OrbStyle.SmokedGlass,
                    haptic = HapticEvent.CeramicTap,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = null,
                        tint = orbIconTint(colors),
                        modifier = Modifier.size(20.dp),
                    )
                }
                SearchInputCapsule(
                    query = state.query,
                    placeholder = placeholder,
                    onQuery = actions.onQuery,
                    focusRequester = focusRequester,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SearchFilter.entries.forEach { chip ->
                    SmartFilterPill(
                        label = filterLabel(chip),
                        selected = state.filter == chip,
                        tag = SearchTestTags.chip(chip),
                        onClick = { actions.onFilter(chip) },
                        role = Role.Checkbox,
                        selectable = true,
                    )
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(0.75.dp)
                    .background(colors.specularHighlight.copy(alpha = SEARCH_HEADER_RIM_ALPHA)),
            )
        }
    }
}

@Composable
private fun SearchInputCapsule(
    query: String,
    placeholder: String,
    onQuery: (String) -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val colors = AetherTheme.colors
    var focused by remember { mutableStateOf(false) }
    AetherGlassSurface(
        modifier = modifier,
        shape = CircleShape,
        tint = colors.surface,
        hazeState = null,
        spec = SearchCapsuleGlassSpec,
        border = if (focused) colors.specularHighlight.copy(alpha = SEARCH_FOCUS_RIM_ALPHA) else colors.hairline,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = SEARCH_CAPSULE_HEIGHT)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = if (focused) colors.accent else colors.inkSecondary,
                modifier = Modifier.size(18.dp),
            )
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = AetherTheme.typography.body.copy(color = colors.ink),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = placeholder }
                    .testTag(SearchTestTags.FIELD),
                decorationBox = { innerTextField ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = AetherTheme.typography.body,
                                color = colors.inkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
        }
    }
}

private fun LazyListScope.results(
    state: SearchUiState,
    actions: SearchActions,
    listState: LazyListState,
    parallaxEnabled: Boolean,
) {
    if (state.people.isNotEmpty()) {
        item(key = "people-header") { Section(R.string.search_people) }
        items(state.people, key = { "p-${it.userId}" }) { person ->
            val key = "p-${person.userId}"
            ResultRow(
                title = person.name,
                subtitle = person.username?.let { "@$it" },
                avatar = { AetherAvatar(person.avatar, size = 46.dp, contentDescription = null) },
                tag = SearchTestTags.person(person.userId),
                onClick = { actions.onOpenPerson(person.userId, person.chatId) },
                modifier = Modifier.scrollDepthParallax(key, listState, parallaxEnabled),
            )
        }
    }
    if (state.chats.isNotEmpty()) {
        item(key = "chats-header") { Section(R.string.search_chats) }
        items(state.chats, key = { "c-${it.chatId}" }) { chat ->
            val key = "c-${chat.chatId}"
            ResultRow(
                title = chat.title,
                subtitle = null,
                avatar = { AetherAvatar(chat.avatar, size = 46.dp, contentDescription = null) },
                tag = SearchTestTags.chat(chat.chatId),
                onClick = { actions.onOpenChat(chat.chatId, null) },
                modifier = Modifier.scrollDepthParallax(key, listState, parallaxEnabled),
            )
        }
    }
    if (state.messages.isNotEmpty()) {
        item(key = "messages-header") { Section(R.string.search_messages) }
        items(state.messages, key = { "m-${it.id}" }) { message ->
            MessageResult(
                message = message,
                actions = actions,
                modifier = Modifier.scrollDepthParallax("m-${message.id}", listState, parallaxEnabled),
            )
        }
    }
}

@Composable
private fun Section(title: Int) {
    Text(
        text = stringResource(title),
        style = AetherTheme.typography.labelSmall,
        color = AetherTheme.colors.inkSecondary,
        modifier = Modifier
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp)
            .semantics { heading() },
    )
}

@Composable
private fun ResultRow(
    title: String,
    subtitle: String?,
    avatar: @Composable () -> Unit,
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AetherCeramicCard(
        onClick = onClick,
        shape = ChatSlabShape,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag(tag),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            avatar()
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = AetherTheme.typography.bodyEmphasis,
                    color = AetherTheme.colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                subtitle?.let {
                    Text(
                        text = it,
                        style = AetherTheme.typography.bodySmall,
                        color = AetherTheme.colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageResult(message: MessageResultUi, actions: SearchActions, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherCeramicCard(
        onClick = { actions.onOpenChat(message.chatId, message.id) },
        shape = ChatSlabShape,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag(SearchTestTags.message(message.id)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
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
                Text(
                    text = message.time,
                    style = AetherTheme.typography.timestamp,
                    color = colors.inkSecondary,
                )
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
private fun Hint(text: String, tag: String) {
    AetherCeramicCard(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 18.dp),
    ) {
        Text(
            text = text,
            style = AetherTheme.typography.body,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 26.dp)
                .testTag(tag),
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

private val BAR_HEIGHT = 132.dp
private val SEARCH_BACK_ORB_SIZE = 42.dp
private val SEARCH_CAPSULE_HEIGHT = 46.dp
private const val MATCH_ALPHA = 0.24f
private const val SEARCH_FOCUS_RIM_ALPHA = 0.56f
private const val SEARCH_HEADER_RIM_ALPHA = 0.16f

private val SearchHeaderGlassSpec = GlassSpec(
    blurRadius = 26.dp,
    noiseAlpha = 0.035f,
    highlightAlpha = 0.18f,
    hairlineWidth = 0.75.dp,
)

private val SearchCapsuleGlassSpec = GlassSpec(
    blurRadius = 14.dp,
    noiseAlpha = 0.025f,
    highlightAlpha = 0.14f,
    hairlineWidth = 0.75.dp,
)
