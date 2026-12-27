package com.aether.feature.chat.info

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.filter
import androidx.paging.map
import coil3.compose.AsyncImage
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.time.Clock
import com.aether.core.database.model.MessageType
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatHistoryEraser
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.MessageRepository
import com.aether.core.sync.chat.MessageRules
import com.aether.feature.chat.R
import com.aether.feature.chat.model.MessageUiMapper
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.sheets.ChatSheet
import com.aether.feature.chat.sheets.SheetRow
import com.aether.feature.chat.sheets.SheetTitle
import com.aether.feature.chat.ui.ChatFormatters
import com.aether.feature.chat.ui.ChatTopBar
import com.aether.feature.chat.ui.EmptyNote
import com.aether.feature.chat.ui.rememberChatFormatters
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.time.Instant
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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

/** Tabs of the shared-media drawer (Phase 098). */
enum class SharedTab(val label: Int, val types: List<MessageType>) {
    MEDIA(R.string.chat_info_tab_media, listOf(MessageType.IMAGE, MessageType.VIDEO, MessageType.GIF, MessageType.ALBUM)),
    DOCS(R.string.chat_info_tab_docs, listOf(MessageType.DOCUMENT)),
    LINKS(R.string.chat_info_tab_links, listOf(MessageType.TEXT)),
    VOICE(R.string.chat_info_tab_voice, listOf(MessageType.VOICE_NOTE, MessageType.VIDEO_CIRCLE)),
}

@Immutable
data class ContactInfoUiState(
    val userId: String = "",
    val name: String = "",
    val username: String? = null,
    val about: String? = null,
    val avatarPath: String? = null,
    val isVerified: Boolean = false,
    val chatId: String? = null,
    val disappearingSeconds: Long? = null,
    val tab: SharedTab = SharedTab.MEDIA,
    val isBlocked: Boolean = false,
    val isScreenSecure: Boolean = false,
    val groupsInCommon: ImmutableList<CommonGroupUi> = persistentListOf(),
)

@Immutable
data class CommonGroupUi(val chatId: String, val name: String)

/** Phase 098 — contact profile with safety-number card, per-chat overrides, disappearing timer and shared media. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ContactInfoViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val chats: ChatRepository,
    private val messages: MessageRepository,
    private val clock: Clock,
    private val eraser: ChatHistoryEraser,
    dispatchers: AetherDispatchers,
) : ViewModel() {
    private val deletedEvents = Channel<Unit>(Channel.CONFLATED)

    /** Fires once the chat is gone: the conversation underneath this profile no longer exists. */
    val deleted: Flow<Unit> = deletedEvents.receiveAsFlow()
    private val destinationEvents = Channel<AetherDestination>(Channel.CONFLATED)
    val destinations: Flow<AetherDestination> = destinationEvents.receiveAsFlow()
    private val userId: String = requireNotNull(savedStateHandle.get<String>(ARG_USER_ID))
    private val tab = MutableStateFlow(SharedTab.MEDIA)
    private val chatId = MutableStateFlow<Ulid?>(null)

    init {
        viewModelScope.launch { chatId.value = chats.directChatWith(userId) }
    }

    val state: StateFlow<ContactInfoUiState> = combine(
        chats.observeUser(userId),
        chatId.flatMapLatest { id -> id?.let(chats::observeChat) ?: flowOf(null) },
        tab,
        chats.observeGroupsInCommon(userId),
    ) { user, snap, t, common ->
        ContactInfoUiState(
            userId = userId,
            name = user?.displayName ?: userId,
            username = user?.username,
            about = user?.about,
            avatarPath = user?.avatarLocalPath,
            isVerified = user?.identityVerified == true,
            chatId = snap?.chat?.id?.toString(),
            disappearingSeconds = snap?.chat?.disappearingTimerSeconds,
            tab = t,
            isBlocked = user?.isBlocked == true,
            isScreenSecure = snap?.chat?.isScreenSecure == true,
            groupsInCommon = common.map { CommonGroupUi(it.chatId.toString(), it.name) }.toImmutableList(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), ContactInfoUiState(userId = userId))

    val shared: Flow<PagingData<MessageUiModel>> = combine(chatId, tab, ::Pair).flatMapLatest { (id, t) ->
        if (id == null) return@flatMapLatest emptyFlow()
        val mapper = MessageUiMapper(chats.selfUserId()) { Instant.ofEpochMilli(clock.nowMillis()) }
        messages.sharedMedia(id, t.types).map { page ->
            val mapped = page.map(mapper::map)
            if (t == SharedTab.LINKS) mapped.filter { it.linkPreview != null } else mapped
        }
    }.cachedIn(viewModelScope + dispatchers.default)

    fun selectTab(value: SharedTab) {
        tab.value = value
    }

    /** Goes to what [destination] makes of the 1:1 chat, which is created if there is none yet. */
    fun openChat(destination: (chatId: String) -> AetherDestination) {
        viewModelScope.launch { destinationEvents.send(destination(chats.openDirectChat(userId).toString())) }
    }

    fun setDisappearing(seconds: Long?) {
        val id = chatId.value ?: return
        viewModelScope.launch { chats.setDisappearingTimer(id, seconds) }
    }

    fun setBlocked(blocked: Boolean) {
        viewModelScope.launch { chats.setBlocked(userId, blocked) }
    }

    fun setScreenSecure(secure: Boolean) {
        val id = chatId.value ?: return
        viewModelScope.launch { chats.setScreenSecure(id, secure) }
    }

    /** Deletes every message and media file of the 1:1 chat on this device; the chat itself stays. */
    fun clearHistory() {
        val id = chatId.value ?: return
        viewModelScope.launch { eraser.clearHistory(id) }
    }

    /** Removes the 1:1 chat from this device entirely (the contact is kept). */
    fun deleteChat() {
        val id = chatId.value ?: return
        viewModelScope.launch { if (eraser.deleteChat(id)) deletedEvents.send(Unit) }
    }

    companion object {
        const val ARG_USER_ID = "userId"
        private const val STOP_MILLIS = 5_000L
    }
}

@Composable
fun ContactInfoRoute(
    onNavigate: (AetherDestination) -> Unit,
    onBack: () -> Unit,
    onChatDeleted: () -> Unit = onBack,
    viewModel: ContactInfoViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val shared = viewModel.shared.collectAsLazyPagingItems()
    LaunchedEffect(viewModel) { viewModel.deleted.collect { onChatDeleted() } }
    LaunchedEffect(viewModel) { viewModel.destinations.collect(onNavigate) }
    ContactInfoScreen(
        state,
        shared,
        onNavigate,
        viewModel::selectTab,
        viewModel::setDisappearing,
        onBack,
        viewModel::setBlocked,
        onErase = { clear -> if (clear) viewModel.clearHistory() else viewModel.deleteChat() },
        onScreenSecure = viewModel::setScreenSecure,
        recentCalls = { RecentCallsRoute(onNavigate) },
        onOpenChat = viewModel::openChat,
    )
}

@Composable
fun ContactInfoScreen(
    state: ContactInfoUiState,
    shared: LazyPagingItems<MessageUiModel>,
    onNavigate: (AetherDestination) -> Unit,
    onTab: (SharedTab) -> Unit,
    onDisappearing: (Long?) -> Unit,
    onBack: () -> Unit,
    onBlock: (Boolean) -> Unit = {},
    onErase: (clear: Boolean) -> Unit = {},
    onScreenSecure: (Boolean) -> Unit = {},
    recentCalls: @Composable () -> Unit = {},
    onOpenChat: ((chatId: String) -> AetherDestination) -> Unit = {},
) {
    val formatters = rememberChatFormatters()
    var timerSheet by rememberSaveable { mutableStateOf(false) }
    var blockSheet by rememberSaveable { mutableStateOf(false) }
    var eraseSheet by rememberSaveable { mutableStateOf<Boolean?>(null) }
    AetherScaffold(
        modifier = Modifier.testTag("contact-info"),
        topBar = { ChatTopBar(stringResource(R.string.chat_info_title), onBack) },
        overlay = {
            ChatSheet(visible = timerSheet, onDismiss = { timerSheet = false }) {
                TimerPicker(state.disappearingSeconds, formatters) {
                    onDisappearing(it)
                    timerSheet = false
                }
            }
            ChatSheet(visible = blockSheet, onDismiss = { blockSheet = false }) {
                BlockConfirm(state.name, state.isBlocked) {
                    onBlock(!state.isBlocked)
                    blockSheet = false
                }
            }
            ChatSheet(visible = eraseSheet != null, onDismiss = { eraseSheet = null }) {
                val clear = eraseSheet ?: true
                EraseConfirm(clear) {
                    onErase(clear)
                    eraseSheet = null
                }
            }
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 16.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "header") { ProfileHeader(state, onOpenChat) }
            item(key = "cards") { SettingsCards(state, formatters, onNavigate, onScreenSecure) { timerSheet = true } }
            item(key = "calls") { recentCalls() }
            item(key = "block") {
                BlockCard(
                    state.isBlocked,
                    state.name,
                    hasChat = state.chatId != null,
                    onErase = { eraseSheet = it },
                    onReport = { onNavigate(AetherDestination.Report(state.userId, state.chatId)) },
                ) { blockSheet = true }
            }
            if (state.groupsInCommon.isNotEmpty()) {
                item(key = "common-groups") { GroupsInCommon(state.groupsInCommon, onNavigate) }
            }
            item(key = "tabs") { SharedTabs(state.tab, onTab) }
            sharedItems(state.chatId, state.tab, shared, formatters, onNavigate)
        }
    }
}

@Composable
private fun GroupsInCommon(groups: ImmutableList<CommonGroupUi>, onNavigate: (AetherDestination) -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("info-common-groups")) {
        Text(
            stringResource(R.string.chat_info_common_groups, groups.size),
            style = AetherTheme.typography.labelSmall,
            color = AetherTheme.colors.accent,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        groups.forEach { group ->
            SheetRow(Icons.Rounded.Group, group.name, { onNavigate(AetherDestination.Chat(group.chatId)) })
        }
    }
}

@Composable
private fun ProfileHeader(state: ContactInfoUiState, onOpenChat: ((chatId: String) -> AetherDestination) -> Unit) {
    val colors = AetherTheme.colors
    val avatar = AvatarUiModel(state.userId, state.name, imageUrl = state.avatarPath)
    Box(Modifier.fillMaxWidth().height(260.dp)) {
        // Full-bleed blurred avatar backdrop (blur needs API 31; older devices show it dimmed instead).
        val blur = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Modifier.blur(40.dp)
        } else {
            Modifier.graphicsLayer { alpha = BACKDROP_ALPHA }
        }
        if (state.avatarPath != null) {
            AsyncImage(
                File(state.avatarPath),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().then(blur),
            )
        } else {
            AetherAvatar(avatar, size = 260.dp, contentDescription = null, modifier = Modifier.align(Alignment.Center).then(blur))
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            AetherAvatar(avatar, size = 96.dp)
            Spacer(Modifier.height(8.dp))
            Text(state.name, style = AetherTheme.typography.headline, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            state.username?.let { Text(
                stringResource(R.string.chat_info_username, it),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
            ) }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        HeaderAction(Icons.AutoMirrored.Rounded.Chat, stringResource(R.string.chat_info_message)) {
            onOpenChat { AetherDestination.Chat(it) }
        }
        HeaderAction(Icons.Rounded.Call, stringResource(R.string.chat_voice_call)) {
            onOpenChat { AetherDestination.StartCall(it, video = false) }
        }
        HeaderAction(Icons.Rounded.Videocam, stringResource(R.string.chat_video_call)) {
            onOpenChat { AetherDestination.StartCall(it, video = true) }
        }
    }
    state.about?.takeIf { it.isNotBlank() }?.let {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
            Text(stringResource(R.string.chat_info_about), style = AetherTheme.typography.labelSmall, color = colors.inkSecondary)
            Text(it, style = AetherTheme.typography.body, color = colors.ink)
        }
    }
}

@Composable
private fun HeaderAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        AetherGlassSurface(Modifier.size(52.dp), shape = RoundedCornerShape(18.dp)) {
            IconButton(onClick = onClick, modifier = Modifier.align(Alignment.Center)) {
                Icon(icon, contentDescription = label, tint = AetherTheme.colors.accent)
            }
        }
        Text(label, style = AetherTheme.typography.caption, color = AetherTheme.colors.inkSecondary)
    }
}

@Composable
private fun SettingsCards(
    state: ContactInfoUiState,
    formatters: ChatFormatters,
    onNavigate: (AetherDestination) -> Unit,
    onScreenSecure: (Boolean) -> Unit,
    onTimer: () -> Unit,
) {
    val colors = AetherTheme.colors
    AetherGlassSurface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), shape = RoundedCornerShape(22.dp)) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { onNavigate(AetherDestination.SafetyNumber(state.userId)) }
                    .padding(horizontal = 20.dp, vertical = 14.dp)
                    .testTag("info-safety"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Security, contentDescription = null, tint = if (state.isVerified) colors.online else colors.ink)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.chat_info_safety), style = AetherTheme.typography.body, color = colors.ink)
                    Text(
                        if (state.isVerified) stringResource(R.string.chat_info_safety_verified) else stringResource(
                            R.string.chat_info_safety_unverified,
                            state.name,
                        ),
                        style = AetherTheme.typography.caption,
                        color = if (state.isVerified) colors.online else colors.inkSecondary,
                    )
                }
            }
            val chatId = state.chatId
            if (chatId != null) {
                SheetRow(
                    Icons.Rounded.Search,
                    stringResource(R.string.chat_info_search),
                    { onNavigate(AetherDestination.Search(chatId)) },
                    tag = "info-search",
                )
                SheetRow(
                    Icons.Rounded.Palette,
                    stringResource(R.string.chat_info_appearance),
                    { onNavigate(AetherDestination.ChatAppearance(chatId)) },
                )
                SheetRow(
                    Icons.Rounded.Notifications,
                    stringResource(R.string.chat_info_notifications),
                    { onNavigate(AetherDestination.ChatMute(chatId)) },
                )
                val timer = state.disappearingSeconds?.let(formatters::timer) ?: stringResource(R.string.chat_info_off)
                SheetRow(Icons.Rounded.Timer, stringResource(R.string.chat_info_disappearing) + " · " + timer, onTimer, tag = "info-timer")
                ScreenSecurityRow(state.isScreenSecure, onScreenSecure)
                SheetRow(
                    Icons.Rounded.IosShare,
                    stringResource(R.string.chat_info_export),
                    { onNavigate(AetherDestination.ChatExport(chatId)) },
                    tag = "info-export",
                )
            } else {
                Text(
                    stringResource(R.string.chat_info_no_chat),
                    style = AetherTheme.typography.caption,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(20.dp),
                )
            }
            SheetRow(Icons.Rounded.Star, stringResource(R.string.chat_info_starred), { onNavigate(AetherDestination.StarredMessages) })
        }
    }
}

@Composable
private fun BlockCard(
    blocked: Boolean,
    name: String,
    hasChat: Boolean,
    onErase: (clear: Boolean) -> Unit,
    onReport: () -> Unit,
    onClick: () -> Unit,
) {
    AetherGlassSurface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), shape = RoundedCornerShape(22.dp)) {
        Column {
            if (hasChat) {
                val clear = stringResource(R.string.chat_info_clear)
                SheetRow(Icons.Rounded.DeleteSweep, clear, { onErase(true) }, destructive = true, tag = "info-clear")
                val delete = stringResource(R.string.chat_info_delete)
                SheetRow(Icons.Rounded.Delete, delete, { onErase(false) }, destructive = true, tag = "info-delete")
            }
            val label = if (blocked) stringResource(R.string.chat_info_unblock, name) else stringResource(R.string.chat_info_block, name)
            SheetRow(Icons.Rounded.Block, label, onClick, destructive = !blocked, tag = "info-block")
            SheetRow(Icons.Rounded.Flag, stringResource(R.string.chat_info_report, name), onReport, destructive = true, tag = "info-report")
        }
    }
}

@Composable
private fun ScreenSecurityRow(secure: Boolean, onChange: (Boolean) -> Unit) {
    val colors = AetherTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(secure, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .testTag("info-screen-secure"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Security, contentDescription = null, tint = colors.ink)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.chat_info_screen_secure), style = AetherTheme.typography.body, color = colors.ink)
            Text(stringResource(R.string.chat_info_screen_secure_body), style = AetherTheme.typography.caption, color = colors.inkSecondary)
        }
        Switch(checked = secure, onCheckedChange = null)
    }
}

@Composable
private fun EraseConfirm(clear: Boolean, onConfirm: () -> Unit) {
    SheetTitle(stringResource(if (clear) R.string.chat_info_clear_title else R.string.chat_info_delete_title))
    Text(
        stringResource(if (clear) R.string.chat_info_clear_body else R.string.chat_info_delete_body),
        style = AetherTheme.typography.body,
        color = AetherTheme.colors.inkSecondary,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
    )
    SheetRow(
        if (clear) Icons.Rounded.DeleteSweep else Icons.Rounded.Delete,
        stringResource(if (clear) R.string.chat_info_clear else R.string.chat_info_delete),
        onConfirm,
        destructive = true,
        tag = "info-erase-confirm",
    )
}

@Composable
private fun BlockConfirm(name: String, blocked: Boolean, onConfirm: () -> Unit) {
    SheetTitle(if (blocked) stringResource(R.string.chat_info_unblock, name) else stringResource(R.string.chat_info_block, name))
    Text(
        stringResource(if (blocked) R.string.chat_info_unblock_body else R.string.chat_info_block_body),
        style = AetherTheme.typography.body,
        color = AetherTheme.colors.inkSecondary,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
    )
    SheetRow(
        Icons.Rounded.Block,
        stringResource(if (blocked) R.string.chat_info_unblock_confirm else R.string.chat_info_block_confirm),
        onConfirm,
        destructive = !blocked,
        tag = "info-block-confirm",
    )
}

@Composable
private fun TimerPicker(current: Long?, formatters: ChatFormatters, onPick: (Long?) -> Unit) {
    SheetTitle(stringResource(R.string.chat_info_disappearing))
    val options = listOf<Long?>(null) + MessageRules.DISAPPEARING_TIMERS
    options.forEach { seconds ->
        val label = seconds?.let(formatters::timer) ?: stringResource(R.string.chat_info_off)
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { onPick(seconds) }.padding(
                horizontal = 20.dp,
                vertical = 12.dp,
            ).testTag("timer-${seconds ?: 0}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = AetherTheme.typography.body, color = AetherTheme.colors.ink, modifier = Modifier.weight(1f))
            if (seconds == current) Icon(Icons.Rounded.Check, contentDescription = null, tint = AetherTheme.colors.accent)
        }
    }
}

@Composable
internal fun SharedTabs(selected: SharedTab, onTab: (SharedTab) -> Unit) {
    val colors = AetherTheme.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SharedTab.entries.forEach { tab ->
            val active = tab == selected
            Text(
                stringResource(tab.label),
                style = AetherTheme.typography.labelSmall,
                color = if (active) colors.onAccent else colors.ink,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (active) colors.accent else colors.surfaceElevated)
                    .clickable(role = Role.Tab) { onTab(tab) }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("tab-${tab.name}"),
            )
        }
    }
}

/** The shared media / docs / links / voice list of one chat, used by contact info and the chat's media screen. */
internal fun LazyListScope.sharedItems(
    chatId: String?,
    tab: SharedTab,
    shared: LazyPagingItems<MessageUiModel>,
    formatters: ChatFormatters,
    onNavigate: (AetherDestination) -> Unit,
) {
    if (shared.itemCount == 0) {
        item(key = "shared-empty") { EmptyNote(stringResource(R.string.chat_info_tab_empty)) }
        return
    }
    if (tab == SharedTab.MEDIA) {
        val rows = (shared.itemCount + GRID - 1) / GRID
        items(count = rows, key = { "row-$it" }) { row ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (col in 0 until GRID) {
                    val index = row * GRID + col
                    val message = if (index < shared.itemCount) shared[index] else null
                    Box(Modifier.weight(1f).aspectRatio(1f)) {
                        if (message != null) MediaTile(message) { chatId?.let { onNavigate(
                            AetherDestination.MediaViewer(it, message.id),
                        ) } }
                    }
                }
            }
        }
    } else {
        items(count = shared.itemCount, key = { index -> shared.peek(index)?.id ?: "pending-$index" }) { index ->
            val message = shared[index] ?: return@items
            val title = when (tab) {
                SharedTab.DOCS -> message.attachments.firstOrNull()?.fileName ?: stringResource(R.string.chat_document)
                SharedTab.LINKS -> message.linkPreview?.title ?: message.linkPreview?.url.orEmpty()
                else -> stringResource(R.string.chat_voice_message) + " · " + ChatFormatters.duration(
                    message.attachments.firstOrNull()?.durationMs ?: 0,
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { chatId?.let { onNavigate(AetherDestination.Chat(it, message.id)) } }
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("shared-${message.id}"),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = AetherTheme.typography.body,
                        color = AetherTheme.colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        formatters.dateTime(message.timestampMillis),
                        style = AetherTheme.typography.caption,
                        color = AetherTheme.colors.inkSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun MediaTile(message: MessageUiModel, onClick: () -> Unit) {
    val attachment = message.attachments.firstOrNull()
    val isVideo = attachment?.mimeType?.startsWith("video/") == true
    val label = stringResource(if (isVideo) R.string.chat_video else R.string.chat_photo)
    val tile = Modifier.fillMaxSize()
        .semantics { contentDescription = label }
        .clip(RoundedCornerShape(6.dp))
        .background(AetherTheme.colors.surfaceElevated)
        .clickable(role = Role.Image, onClick = onClick)
        .testTag("media-${message.id}")
    Box(tile) {
        attachment?.thumbHash?.let { ThumbHashImage(it, Modifier.fillMaxSize()) }
        attachment?.localPath?.let { AsyncImage(
            File(it),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        ) }
    }
}

private const val GRID = 3
private const val BACKDROP_ALPHA = 0.35f
