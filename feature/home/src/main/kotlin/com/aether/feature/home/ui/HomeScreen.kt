package com.aether.feature.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.BubbleMenu
import com.aether.core.designsystem.controls.BubbleMenuItem
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.controls.IconBead
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.matter.recede
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.model.FolderEditorUi
import com.aether.feature.home.model.FolderRule
import com.aether.feature.home.model.HomeTab
import com.aether.feature.home.model.HomeUiState
import com.aether.feature.home.model.VaultUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

object HomeTestTags {
    const val ROOT = "home"
    const val LIST = "home-list"
    const val TOP_BAR = "home-top-bar"
    const val TITLE = "home-title"
    const val SEARCH = "home-search"
    const val ADD_CONTACT = "home-add-contact"
    const val NEW_CHAT = "home-new-chat"
    const val CALLS = "home-calls"
    const val REQUESTS = "home-requests"
    const val ALL_STORIES = "home-all-stories"
    const val NEW_GROUP = "home-new-group"
    const val NEW_BROADCAST = "home-new-broadcast"
    const val STARRED = "home-starred"
    const val LINKED_DEVICES = "home-linked-devices"
    const val NEW_CHANNEL = "home-new-channel"
    const val NEW_COMMUNITY = "home-new-community"
    const val NEW_CONTACT = "home-new-contact"
    const val SETTINGS = "home-settings"
    const val STORIES = "home-stories"
    const val MY_STORY = "home-my-story"
    const val PINNED_HEADER = "home-pinned"
    const val ARCHIVED = "home-archived"
    const val EMPTY = "home-empty"
    const val EMPTY_ADD = "home-empty-add"
    const val NOTIFICATIONS_OFF = "home-notifications-off"
    const val NOTIFICATIONS_ON = "home-notifications-on"
    const val TABS = "home-tabs"
    const val PEEK = "home-peek"
    const val PEEK_SCRIM = "home-peek-scrim"
    const val PEEK_OPEN = "home-peek-open"
    const val PEEK_CLOSE = "home-peek-close"
    fun peekMessage(id: String) = "home-peek-message-$id"
    fun swipe(id: String) = "home-swipe-$id"
    const val NEW_FOLDER = "home-new-folder"
    const val FOLDER_EDITOR = "home-folder-editor"
    const val FOLDER_NAME = "home-folder-name"
    const val FOLDER_EMOJI = "home-folder-emoji"
    const val FOLDER_SAVE = "home-folder-save"
    const val FOLDER_DELETE = "home-folder-delete"
    const val FOLDER_EMPTY = "home-folder-empty"
    const val VAULT_GATE = "home-vault-gate"
    const val VAULT_PIN = "home-vault-pin"
    const val VAULT_UNLOCK = "home-vault-unlock"
    const val VAULT_ERROR = "home-vault-error"
    const val VAULT_LOCK = "home-vault-lock"
    const val VAULT_ADD = "home-vault-add"
    const val VAULT_PICKER = "home-vault-picker"
    const val VAULT_MOVE = "home-vault-move"
    const val PEEK_UNVAULT = "home-peek-unvault"

    fun vaultCandidate(chatId: String) = "home-vault-candidate-$chatId"
    fun tab(key: String) = "home-tab-$key"
    fun rule(kind: String, rule: FolderRule) = "home-rule-$kind-${rule.name}"
    fun row(id: String) = "home-row-$id"
    fun preview(id: String) = "home-preview-$id"
    fun badge(id: String) = "home-badge-$id"
    fun story(id: String) = "home-story-$id"
}

@Immutable
class HomeActions(
    val onOpenChat: (String) -> Unit,
    val onSearch: () -> Unit,
    val onAddContact: () -> Unit,
    val onSettings: () -> Unit,
    val onMyStory: () -> Unit,
    val onOpenStory: (String) -> Unit,
    val onArchived: () -> Unit,
    val onNewChat: () -> Unit = {},
    val onNewGroup: () -> Unit = {},
    val onNewBroadcast: () -> Unit = {},
    val onStarred: () -> Unit = {},
    val onLinkedDevices: () -> Unit = {},
    val onNewChannel: () -> Unit = {},
    val onNewCommunity: () -> Unit = {},
    val onCalls: () -> Unit = {},
    val onRequests: () -> Unit = {},
    val onAllStories: (() -> Unit)? = null,
)

/** Tab, folder and vault callbacks (Phase 086); navigation stays in [HomeActions]. */
@Immutable
class HomeEvents(
    val onSelectTab: (HomeTab) -> Unit = {},
    val onNewFolder: () -> Unit = {},
    val onEditFolder: (String) -> Unit = {},
    val onEditorChange: (FolderEditorUi) -> Unit = {},
    val onSaveFolder: () -> Unit = {},
    val onDeleteFolder: () -> Unit = {},
    val onDismissEditor: () -> Unit = {},
    val onVaultPin: (String) -> Unit = {},
    val onLockVault: () -> Unit = {},
    val onSwipe: (String, ChatSwipeAction) -> Unit = { _, _ -> },
    val onPeek: (String) -> Unit = {},
    val onClosePeek: () -> Unit = {},
    val onAddToVault: () -> Unit = {},
    val onCloseVaultPicker: () -> Unit = {},
    val onMoveToVault: (List<String>) -> Unit = {},
    val onRemoveFromVault: (String) -> Unit = {},
)

/**
 * The conversations. People with a story float in a pool at the top; below it every chat is a line of plain text next
 * to a bubble. Three controls hang at the bottom, and the film bubble in the middle blows the "new" menu.
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    actions: HomeActions,
    modifier: Modifier = Modifier,
    events: HomeEvents = HomeEvents(),
    listState: LazyListState = rememberLazyListState(),
    header: @Composable () -> Unit = {},
) {
    var menu by rememberSaveable { mutableStateOf(false) }
    val away = menu || state.peek != null || state.vaultPicker != null
    val collapse = collapseOf(listState)
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val tabs = tabsHeight()
    BackHandler(enabled = menu) { menu = false }
    AetherScaffold(
        modifier = modifier.testTag(HomeTestTags.ROOT),
        topBar = {
            HomeTopBar(collapse, actions, Modifier.recede(away)) { HomeTabs(state.tab, state.folders, events) }
        },
        bottomBar = { HomeDock(actions, menuOpen = menu, onMenu = { menu = !menu }, modifier = Modifier.recede(away && !menu)) },
        overlay = {
            NewMenu(menu, actions, onClose = { menu = false })
            state.peek?.let { peek ->
                QuickPeek(
                    peek = peek,
                    onOpen = {
                        events.onClosePeek()
                        actions.onOpenChat(peek.chatId)
                    },
                    onDismiss = events.onClosePeek,
                    onRemoveFromVault = if (peek.inVault) ({ events.onRemoveFromVault(peek.chatId) }) else null,
                )
            }
            state.vaultPicker?.let { candidates -> VaultPicker(candidates, events.onMoveToVault, events.onCloseVaultPicker) }
        },
    ) { insets ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().recede(away).testTag(HomeTestTags.LIST),
            // The header shrinks while the list scrolls; the list itself must not notice.
            contentPadding = PaddingValues(top = status + EXPANDED + tabs + 6.dp, bottom = insets.calculateBottomPadding() + 20.dp),
        ) {
            homeItems(state, actions, events, header)
        }
    }
    state.editor?.let { FolderEditor(it, events) }
}

/** How far the header has shrunk: 0 at the top of the list, 1 once the title has made room. */
@Composable
private fun collapseOf(listState: LazyListState): State<Float> {
    val range = with(LocalDensity.current) { (EXPANDED - COLLAPSED).toPx() }
    return remember(listState, range) {
        derivedStateOf {
            if (listState.firstVisibleItemIndex > 0) 1f else (listState.firstVisibleItemScrollOffset / range).coerceIn(0f, 1f)
        }
    }
}

private fun LazyListScope.homeItems(state: HomeUiState, actions: HomeActions, events: HomeEvents, header: @Composable () -> Unit) {
    item(key = "header") { header() }
    if (state.tab == HomeTab.Vault && state.vault == VaultUi.Unlocked) {
        item(key = "vault-open") { VaultOpenBar(events.onLockVault, events.onAddToVault) }
    }
    if (state.stories.isNotEmpty() || state.self != null) {
        item(key = "stories") {
            StoryPool(state.self, state.stories, onMyStory = actions.onMyStory, onOpenStory = actions.onOpenStory)
        }
    }
    if (state.requestCount > 0) {
        item(key = "requests") {
            HomeLink(
                label = pluralStringResource(R.plurals.home_requests, state.requestCount, state.requestCount),
                icon = AetherIcon.PersonAdd,
                tag = HomeTestTags.REQUESTS,
                onClick = actions.onRequests,
            )
        }
    }
    if (state.pinned.isNotEmpty()) {
        item(key = "pinned-header") {
            SectionTitle(stringResource(R.string.home_pinned), Modifier.testTag(HomeTestTags.PINNED_HEADER))
        }
        rows(state.pinned, actions, events)
        item(key = "all-header") { SectionTitle(stringResource(R.string.home_all_chats)) }
    }
    rows(state.chats, actions, events)
    if (state.archivedCount > 0) {
        item(key = "archived") {
            HomeLink(
                label = stringResource(R.string.home_archived, state.archivedCount),
                icon = AetherIcon.Archive,
                tag = HomeTestTags.ARCHIVED,
                onClick = actions.onArchived,
            )
        }
    }
    when {
        state.showsVaultGate -> item(key = "vault-gate") { VaultGate(state.vault, events.onVaultPin) }
        state.isEmpty && state.tab == HomeTab.All -> item(key = "empty") { NobodyYet(actions.onAddContact) }
        state.isEmpty -> item(key = "empty-filter") { NothingHere(state.tab) }
    }
}

private fun LazyListScope.rows(rows: ImmutableList<ChatRowUi>, actions: HomeActions, events: HomeEvents) {
    items(rows, key = { it.id }, contentType = { "chat" }) { row ->
        val haptics = AetherTheme.haptics
        SwipeableChatRow(
            row = row,
            onClick = { actions.onOpenChat(row.id) },
            onLongClick = {
                haptics.perform(HapticEvent.Lift)
                events.onPeek(row.id)
            },
            onAction = { events.onSwipe(row.id, it) },
            haptics = haptics,
            modifier = Modifier.animateItem(),
        )
    }
}

/** A way to another list: requests above the chats, the archive below them. */
@Composable
private fun HomeLink(label: String, icon: AetherIcon, tag: String, onClick: () -> Unit) {
    AetherRow(
        title = label,
        onClick = onClick,
        modifier = Modifier.testTag(tag),
        leading = { IconBead(icon.image, Modifier.padding(horizontal = 6.dp)) },
        trailing = {
            Icon(AetherIcon.Next.image, contentDescription = null, tint = AetherTheme.colors.inkTertiary, modifier = Modifier.size(18.dp))
        },
    )
}

@Composable
private fun HomeTopBar(collapse: State<Float>, actions: HomeActions, modifier: Modifier, tabs: @Composable () -> Unit) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(modifier.fillMaxWidth().testTag(HomeTestTags.TOP_BAR)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val height = lerp(EXPANDED, COLLAPSED, collapse.value).roundToPx()
                    val row = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                    layout(row.width, height) { row.place(0, (height - row.height) / 2) }
                }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SculptedText(
                text = stringResource(R.string.home_title),
                size = TITLE_SIZE,
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer {
                        scaleX = 1f - collapse.value * TITLE_SHRINK
                        scaleY = scaleX
                        transformOrigin = TransformOrigin(if (rtl) 1f else 0f, 0.5f)
                    }
                    .testTag(HomeTestTags.TITLE),
            )
            HomePebble(AetherIcon.Search, R.string.home_search, HomeTestTags.SEARCH, actions.onSearch)
            HomePebble(AetherIcon.Settings, R.string.home_settings, HomeTestTags.SETTINGS, actions.onSettings)
        }
        tabs()
    }
}

@Composable
private fun HomePebble(icon: AetherIcon, label: Int, tag: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 48.dp) {
    AetherPebble(onClick, contentDescription = stringResource(label), modifier = modifier.testTag(tag), size = size) {
        Icon(icon.image, contentDescription = null, modifier = Modifier.size(size * 0.44f))
    }
}

/** Calls on one side, stories on the other and the bubble that starts something new between them. */
@Composable
private fun HomeDock(actions: HomeActions, menuOpen: Boolean, onMenu: () -> Unit, modifier: Modifier = Modifier) {
    val turn by animateFloatAsState(if (menuOpen) QUARTER_AND_HALF else 0f, AetherTheme.motion.orbBloom(), label = "newTurn")
    Row(
        modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        val sides = Modifier.recede(menuOpen)
        HomePebble(AetherIcon.Calls, R.string.home_calls, HomeTestTags.CALLS, actions.onCalls, sides, DOCK_PEBBLE)
        AetherPebble(
            onClick = onMenu,
            contentDescription = stringResource(R.string.home_new),
            size = 74.dp,
            style = PebbleStyle.Film,
            haptic = HapticEvent.PrimaryTap,
            modifier = Modifier.testTag(HomeTestTags.ADD_CONTACT),
        ) {
            Icon(
                AetherIcon.Add.image,
                contentDescription = null,
                modifier = Modifier.size(30.dp).graphicsLayer { rotationZ = turn },
            )
        }
        val onAllStories = actions.onAllStories
        if (onAllStories == null) {
            Spacer(Modifier.size(DOCK_PEBBLE))
        } else {
            HomePebble(AetherIcon.Stories, R.string.home_all_stories, HomeTestTags.ALL_STORIES, onAllStories, sides, DOCK_PEBBLE)
        }
    }
}

/** What can be started: a chat, a group, a channel, a community, or a new contact; and two places one looks for here. */
@Composable
private fun NewMenu(open: Boolean, actions: HomeActions, onClose: () -> Unit) {
    val entries = listOf(
        Triple(HomeTestTags.LINKED_DEVICES, R.string.home_linked_devices, AetherIcon.ScreenShare) to actions.onLinkedDevices,
        Triple(HomeTestTags.STARRED, R.string.home_starred, AetherIcon.Star) to actions.onStarred,
        Triple(HomeTestTags.NEW_CONTACT, R.string.home_add_contact, AetherIcon.PersonAdd) to actions.onAddContact,
        Triple(HomeTestTags.NEW_COMMUNITY, R.string.home_new_community, AetherIcon.Hash) to actions.onNewCommunity,
        Triple(HomeTestTags.NEW_CHANNEL, R.string.home_new_channel, AetherIcon.Megaphone) to actions.onNewChannel,
        Triple(HomeTestTags.NEW_BROADCAST, R.string.home_new_broadcast, AetherIcon.List) to actions.onNewBroadcast,
        Triple(HomeTestTags.NEW_GROUP, R.string.home_new_group, AetherIcon.Communities) to actions.onNewGroup,
        Triple(HomeTestTags.NEW_CHAT, R.string.home_new_chat, AetherIcon.Chats) to actions.onNewChat,
    )
    val items = entries.map { (entry, _) -> BubbleMenuItem(entry.first, stringResource(entry.second), entry.third.image) }.toImmutableList()
    val close = stringResource(R.string.home_folder_cancel)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        if (open) {
            Spacer(
                Modifier
                    .fillMaxSize()
                    .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = close, onClick = onClose),
            )
        }
        BubbleMenu(
            expanded = open,
            items = items,
            onPick = { picked ->
                onClose()
                entries.first { it.first.first == picked.id }.second()
            },
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = MENU_CLEARANCE)
                .verticalScroll(rememberScrollState(), reverseScrolling = true)
                .padding(horizontal = 16.dp),
            stream = true,
        )
    }
}

@Composable
private fun NobodyYet(onAddContact: () -> Unit) {
    EmptyState(
        icon = AetherIcon.Chats.image,
        title = stringResource(R.string.home_empty_title),
        body = stringResource(R.string.home_empty_body),
        actionLabel = stringResource(R.string.home_add_contact),
        onAction = onAddContact,
        actionModifier = Modifier.testTag(HomeTestTags.EMPTY_ADD),
        modifier = Modifier.testTag(HomeTestTags.EMPTY),
    )
}

@Composable
private fun NothingHere(tab: HomeTab) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        PlayBubble(112.dp, Modifier.padding(bottom = 20.dp), seed = tab.key.length * 0.9f)
        Text(
            text = stringResource(if (tab == HomeTab.Vault) R.string.home_vault_empty else R.string.home_folder_empty),
            style = AetherTheme.typography.body,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag(HomeTestTags.FOLDER_EMPTY),
        )
    }
}

private val EXPANDED = 98.dp
private val COLLAPSED = 58.dp
private val TITLE_SIZE = 54.sp
private const val TITLE_SHRINK = 0.46f
private val DOCK_PEBBLE = 56.dp
private val MENU_CLEARANCE = 104.dp
private const val QUARTER_AND_HALF = 135f
