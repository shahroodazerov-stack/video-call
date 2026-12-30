package com.aether.feature.home.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherOrbButton
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.glass.aetherGlassSource
import com.aether.core.designsystem.glass.rememberAetherGlassState
import com.aether.core.designsystem.haptics.AetherHaptics
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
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
 * The Home hub. Sculpted carved-ceramic chat slabs scroll with subtle 3D depth parallax under a smoked-glass
 * collapsing header whose champagne-gold title settles cleanly beside spherical action orbs and smart-folder pills.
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
    val colors = AetherTheme.colors
    val haze = rememberAetherGlassState()
    val density = LocalDensity.current
    val parallaxEnabled = !AetherTheme.motion.reducedMotion && !AetherTheme.ecoMode
    val collapseRange = with(density) { (EXPANDED - COLLAPSED).toPx() }
    val collapse by remember(listState, collapseRange) {
        derivedStateOf {
            if (listState.firstVisibleItemIndex > 0) 1f else (listState.firstVisibleItemScrollOffset / collapseRange).coerceIn(0f, 1f)
        }
    }
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val pills = pillsHeight()
    val haptics = AetherTheme.haptics
    CompositionLocalProvider(LocalAetherHazeState provides haze) {
        Box(modifier.fillMaxSize().background(colors.canvas).testTag(HomeTestTags.ROOT)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().aetherGlassSource(haze).testTag(HomeTestTags.LIST),
                contentPadding = PaddingValues(
                    top = insets.calculateTopPadding() + EXPANDED + pills + 4.dp,
                    bottom = insets.calculateBottomPadding() + 28.dp,
                ),
            ) {
                item(key = "header") { header() }
                if (state.tab == HomeTab.Vault && state.vault == VaultUi.Unlocked) {
                    item(key = "vault-open") { VaultOpenBar(events.onLockVault, events.onAddToVault) }
                }
                if (state.stories.isNotEmpty() || state.self != null) {
                    item(key = "stories") {
                        StoryStrip(
                            self = state.self,
                            stories = state.stories,
                            onMyStory = actions.onMyStory,
                            onOpenStory = actions.onOpenStory,
                            modifier = Modifier.padding(vertical = 8.dp),
                            onAllStories = actions.onAllStories,
                        )
                    }
                }
                if (state.requestCount > 0) {
                    item(key = "requests") {
                        HomeUtilitySlab(
                            label = pluralStringResource(R.plurals.home_requests, state.requestCount, state.requestCount),
                            tag = HomeTestTags.REQUESTS,
                            onClick = actions.onRequests,
                        )
                    }
                }
                if (state.pinned.isNotEmpty()) {
                    item(key = "pinned-header") {
                        SectionHeader(stringResource(R.string.home_pinned), Modifier.testTag(HomeTestTags.PINNED_HEADER))
                    }
                    rows(state.pinned, listState, parallaxEnabled, actions, events, haptics)
                    item(key = "all-header") { SectionHeader(stringResource(R.string.home_all_chats)) }
                }
                rows(state.chats, listState, parallaxEnabled, actions, events, haptics)
                if (state.archivedCount > 0) {
                    item(key = "archived") {
                        HomeUtilitySlab(
                            label = stringResource(R.string.home_archived, state.archivedCount),
                            tag = HomeTestTags.ARCHIVED,
                            onClick = actions.onArchived,
                        )
                    }
                }
                when {
                    state.showsVaultGate -> item(key = "vault-gate") { VaultGate(state.vault, events.onVaultPin) }
                    state.isEmpty && state.tab == HomeTab.All -> item(key = "empty") { EmptyState(actions.onAddContact) }
                    state.isEmpty -> item(key = "empty-filter") { FilterEmpty(state.tab) }
                }
            }
            TopBar(collapse, insets.calculateTopPadding(), pills, actions) {
                HomeTabs(state.tab, state.folders, events)
            }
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
        }
    }
    state.editor?.let { FolderEditor(it, events) }
}

private fun LazyListScope.rows(
    rows: ImmutableList<ChatRowUi>,
    listState: LazyListState,
    parallaxEnabled: Boolean,
    actions: HomeActions,
    events: HomeEvents,
    haptics: AetherHaptics,
) {
    items(rows, key = { it.id }, contentType = { "chat" }) { row ->
        SwipeableChatRow(
            row = row,
            onClick = { actions.onOpenChat(row.id) },
            onLongClick = {
                haptics.onOrbLift()
                events.onPeek(row.id)
            },
            onAction = { events.onSwipe(row.id, it) },
            haptics = haptics,
            modifier = Modifier
                .animateItem()
                .scrollDepthParallax(itemKey = row.id, listState = listState, enabled = parallaxEnabled),
        )
    }
}

@Composable
private fun HomeUtilitySlab(label: String, tag: String, onClick: () -> Unit) {
    AetherCeramicCard(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag(tag),
    ) {
        Text(
            text = label,
            style = AetherTheme.typography.label,
            color = AetherTheme.colors.accent,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
        )
    }
}

@Composable
private fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = AetherTheme.typography.labelSmall,
        color = AetherTheme.colors.inkSecondary,
        modifier = modifier
            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 6.dp)
            .semantics { heading() },
    )
}

@Composable
private fun TopBar(collapse: Float, topInset: Dp, pills: Dp, actions: HomeActions, tabs: @Composable () -> Unit) {
    val type = AetherTheme.typography
    val colors = AetherTheme.colors
    val height = lerp(EXPANDED, COLLAPSED, collapse)
    val totalHeight = topInset + height + pills
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(totalHeight)
            .testTag(HomeTestTags.TOP_BAR),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(colors.canvas.copy(alpha = (1f - collapse * 0.40f).coerceIn(0f, 1f))),
        )
        if (collapse > COLLAPSE_GLASS_THRESHOLD) {
            AetherGlassSurface(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = collapse },
                shape = RectangleShape,
                tint = colors.surfaceGlass,
                spec = TopBarGlassSpec,
                content = {},
            )
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(0.75.dp)
                    .background(colors.specularHighlight.copy(alpha = TOP_BAR_RIM_ALPHA * collapse)),
            )
        }
        Box(Modifier.fillMaxSize().padding(top = topInset, bottom = pills)) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 14.dp, top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BarAction(Icons.Filled.Search, stringResource(R.string.home_search), HomeTestTags.SEARCH, actions.onSearch)
                BarAction(Icons.Filled.Call, stringResource(R.string.home_calls), HomeTestTags.CALLS, actions.onCalls)
                NewMenu(actions)
                BarAction(Icons.Filled.Settings, stringResource(R.string.home_settings), HomeTestTags.SETTINGS, actions.onSettings)
            }
            // Interpolate the size only: the two styles mix em and sp letter spacing, which TextStyle.lerp rejects.
            val style: TextStyle = type.display.copy(
                fontSize = lerp(type.display.fontSize, type.title.fontSize, collapse),
                lineHeight = TextUnit.Unspecified,
            )
            Text(
                text = stringResource(R.string.home_title),
                style = style,
                color = homeTitleColor(colors),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp, bottom = lerp(10.dp, 16.dp, collapse))
                    .semantics { heading() }
                    .testTag(HomeTestTags.TITLE),
            )
        }
        Box(Modifier.align(Alignment.BottomStart)) { tabs() }
    }
}

@Composable
private fun FilterEmpty(tab: HomeTab) {
    AetherCeramicCard(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Text(
            text = stringResource(if (tab == HomeTab.Vault) R.string.home_vault_empty else R.string.home_folder_empty),
            style = AetherTheme.typography.body,
            color = AetherTheme.colors.inkSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp)
                .testTag(HomeTestTags.FOLDER_EMPTY),
        )
    }
}

/**
 * "+" opens what can be started: a chat with a contact, a group, a channel, the communities list (which also creates
 * one), or adding someone new.
 */
@Composable
private fun NewMenu(actions: HomeActions) {
    val colors = AetherTheme.colors
    var open by remember { mutableStateOf(false) }
    Box {
        BarAction(Icons.Filled.Add, stringResource(R.string.home_new), HomeTestTags.ADD_CONTACT) { open = true }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = colors.surfaceElevated,
            border = BorderStroke(0.75.dp, colors.hairline),
        ) {
            listOf(
                Triple(R.string.home_new_chat, HomeTestTags.NEW_CHAT, actions.onNewChat),
                Triple(R.string.home_new_group, HomeTestTags.NEW_GROUP, actions.onNewGroup),
                Triple(R.string.home_new_broadcast, HomeTestTags.NEW_BROADCAST, actions.onNewBroadcast),
                Triple(R.string.home_new_channel, HomeTestTags.NEW_CHANNEL, actions.onNewChannel),
                Triple(R.string.home_new_community, HomeTestTags.NEW_COMMUNITY, actions.onNewCommunity),
                Triple(R.string.home_add_contact, HomeTestTags.NEW_CONTACT, actions.onAddContact),
                Triple(R.string.home_starred, HomeTestTags.STARRED, actions.onStarred),
                Triple(R.string.home_linked_devices, HomeTestTags.LINKED_DEVICES, actions.onLinkedDevices),
            ).forEach { (label, tag, action) ->
                DropdownMenuItem(
                    text = { Text(stringResource(label), style = AetherTheme.typography.bodySmall, color = colors.ink) },
                    onClick = {
                        open = false
                        action()
                    },
                    modifier = Modifier.testTag(tag),
                )
            }
        }
    }
}

@Composable
private fun BarAction(icon: ImageVector, label: String, tag: String, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    AetherOrbButton(
        onClick = onClick,
        contentDescription = label,
        size = ACTION_ORB_SIZE,
        style = OrbStyle.SmokedGlass,
        haptic = HapticEvent.CeramicTap,
        modifier = Modifier.testTag(tag),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = orbIconTint(colors),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun EmptyState(onAddContact: () -> Unit) {
    val colors = AetherTheme.colors
    AetherCeramicCard(
        shape = RoundedCornerShape(26.dp),
        elevated = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag(HomeTestTags.EMPTY),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AetherGlassSurface(
                modifier = Modifier.size(60.dp),
                shape = CircleShape,
                tint = colors.surfaceGlass,
                hazeState = null,
                border = colors.hairline,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = AetherIcons.vector(AetherIcon.Chats),
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
            Text(
                text = stringResource(R.string.home_empty_title),
                style = AetherTheme.typography.title,
                color = homeTitleColor(colors),
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(R.string.home_empty_body),
                style = AetherTheme.typography.body,
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
            )
            AetherCrystalButton(
                text = stringResource(R.string.home_add_contact),
                onClick = onAddContact,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .testTag(HomeTestTags.EMPTY_ADD),
            )
        }
    }
}

private val EXPANDED = 114.dp
private val COLLAPSED = 66.dp
private val ACTION_ORB_SIZE = 42.dp
private const val COLLAPSE_GLASS_THRESHOLD = 0.02f
private const val TOP_BAR_RIM_ALPHA = 0.18f

private val TopBarGlassSpec = GlassSpec(
    blurRadius = 26.dp,
    noiseAlpha = 0.035f,
    highlightAlpha = 0.18f,
    hairlineWidth = 0.75.dp,
)
