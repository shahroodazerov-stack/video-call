package com.aether.feature.home

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.feature.home.data.ChatListActions
import com.aether.feature.home.data.HomeData
import com.aether.feature.home.data.HomeRepository
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.model.FolderEditorUi
import com.aether.feature.home.model.FolderRule
import com.aether.feature.home.model.FolderUi
import com.aether.feature.home.model.HomeTab
import com.aether.feature.home.model.HomeUiState
import com.aether.feature.home.model.PeekMessageUi
import com.aether.feature.home.model.PeekUi
import com.aether.feature.home.model.VaultUi
import com.aether.feature.home.vault.VaultAttempt
import com.aether.feature.home.vault.VaultChats
import com.aether.feature.home.vault.VaultGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Phase 085–087 — the Home hub: pinned section, chat list and story strip observed from Room, filtered by the
 * selected smart tab, custom folder or the PIN-gated Vault. The selected tab survives process death; an open vault
 * never does (it is locked when the tab is left, the app stops, or this ViewModel is cleared).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: HomeRepository,
    private val chatActions: ChatListActions,
    private val vault: VaultGateway,
    private val savedState: SavedStateHandle,
    private val vaultChats: VaultChats,
) : ViewModel() {
    private val tab: StateFlow<HomeTab> = savedState.getStateFlow(KEY_TAB, HomeTab.All.key)
        .map(HomeTab::fromKey)
        .stateIn(viewModelScope, SharingStarted.Eagerly, HomeTab.fromKey(savedState[KEY_TAB]))
    private val vaultUi = MutableStateFlow<VaultUi>(VaultUi.Locked())
    private val vaultFolder = MutableStateFlow<String?>(null)
    private val editor = MutableStateFlow<FolderEditorUi?>(null)
    private val pickerOpen = MutableStateFlow(false)

    /** Chats that can be moved into the open vault: every visible (unlocked, unarchived) chat. */
    private val picker = combine(pickerOpen, vaultFolder) { open, folder -> open && folder != null }
        .flatMapLatest { open -> if (open) repository.observeHome(HomeTab.All).map { it.rows } else flowOf(null) }
    private val overlays = combine(editor, picker, ::Pair)
    private val peekId = MutableStateFlow<String?>(null)
    private val peekMessages = peekId.flatMapLatest { id ->
        id?.let { chatActions.peek(it).map { list -> id to list } } ?: flowOf(null)
    }

    private val content = combine(tab, vaultFolder) { t, folder -> t to folder.takeIf { t == HomeTab.Vault } }
        .flatMapLatest { (t, folder) -> repository.observeHome(t, folder).map { t to it } }

    val state: StateFlow<HomeUiState> = combine(
        content,
        repository.observeFolders(),
        vaultUi,
        overlays,
        peekMessages,
    ) { (t, data), folders, v, (e, candidates), peek ->
        data.toUi(t, folders, v, e).copy(vaultPicker = candidates?.toImmutableList()).withPeek(peek)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), HomeUiState())

    init {
        if (tab.value == HomeTab.Vault) refreshVault()
    }

    fun selectTab(next: HomeTab) {
        val current = tab.value
        if (current == next) return
        if (current == HomeTab.Vault) lockVault()
        savedState[KEY_TAB] = next.key
        if (next == HomeTab.Vault) refreshVault()
    }

    private fun refreshVault() {
        viewModelScope.launch { vaultUi.value = if (vault.isConfigured()) VaultUi.Locked() else VaultUi.NotConfigured }
    }

    /** Creates the vault (first use) or unlocks it; on success the tab lists that profile's chats only. */
    fun submitVaultPin(pin: String) {
        val current = vaultUi.value
        if (pin.length < MIN_PIN || current == VaultUi.Unlocked || (current as? VaultUi.Locked)?.busy == true) return
        vaultUi.value = VaultUi.Locked(busy = true)
        viewModelScope.launch {
            val chars = pin.toCharArray()
            val attempt = if (current == VaultUi.NotConfigured) vault.create(chars) else vault.unlock(chars)
            when (attempt) {
                is VaultAttempt.Opened -> {
                    vaultFolder.value = repository.vaultFolderOf(attempt.profileId)
                    vaultUi.value = VaultUi.Unlocked
                }
                is VaultAttempt.Refused -> vaultUi.value = VaultUi.Locked(
                    error = true,
                    retryAfterSeconds = (attempt.retryAfterMillis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND,
                )
            }
        }
    }

    fun lockVault() {
        vault.lock()
        vaultFolder.value = null
        pickerOpen.value = false
        if (vaultUi.value == VaultUi.Unlocked) vaultUi.value = VaultUi.Locked()
    }

    /** Opens the list of chats that can be hidden in the open vault. */
    fun openVaultPicker() {
        if (vaultFolder.value != null) pickerOpen.value = true
    }

    fun closeVaultPicker() {
        pickerOpen.value = false
    }

    /** Hides [chatIds] in the open vault profile; they disappear from every other list at once. */
    fun moveToVault(chatIds: Collection<String>) {
        val folder = vaultFolder.value ?: return
        pickerOpen.value = false
        if (chatIds.isEmpty()) return
        viewModelScope.launch { vaultChats.moveIn(chatIds, folder) }
    }

    /** Takes a chat out of the open vault back into the regular list. */
    fun removeFromVault(chatId: String) {
        val folder = vaultFolder.value ?: return
        peekId.value = null
        viewModelScope.launch { vaultChats.moveOut(chatId, folder) }
    }

    fun newFolder() {
        editor.value = FolderEditorUi(id = null)
    }

    fun editFolder(id: String) {
        viewModelScope.launch {
            val folder = repository.observeFolders().first().firstOrNull { it.id == id } ?: return@launch
            editor.value = FolderEditorUi(
                id = folder.id,
                name = folder.name,
                emoji = folder.emoji.orEmpty(),
                include = FolderRule.of(folder.include),
                exclude = FolderRule.of(folder.exclude),
            )
        }
    }

    fun updateEditor(next: FolderEditorUi) {
        if (editor.value != null) editor.value = next
    }

    fun dismissEditor() {
        editor.value = null
    }

    fun saveFolder() {
        val draft = editor.value?.takeIf { it.canSave } ?: return
        editor.value = null
        viewModelScope.launch {
            repository.saveFolder(
                FolderUi(
                    id = draft.id.orEmpty(),
                    name = draft.name,
                    emoji = draft.emoji,
                    include = FolderRule.mask(draft.include),
                    exclude = FolderRule.mask(draft.exclude),
                ),
            )
        }
    }

    fun deleteFolder() {
        val id = editor.value?.id ?: return
        editor.value = null
        if (tab.value == HomeTab.Folder(id)) savedState[KEY_TAB] = HomeTab.All.key
        viewModelScope.launch { repository.deleteFolder(id) }
    }

    /** Swipe detent or accessibility action on a row. */
    fun swipe(chatId: String, action: ChatSwipeAction) {
        viewModelScope.launch { chatActions.apply(chatId, action) }
    }

    /** Long-press Quick-Peek. Nothing here marks the chat read, so no read receipt can leave the device. */
    fun peek(chatId: String) {
        peekId.value = chatId
    }

    fun closePeek() {
        peekId.value = null
    }

    override fun onCleared() {
        vault.lock()
    }

    private fun HomeData.toUi(t: HomeTab, folders: List<FolderUi>, v: VaultUi, e: FolderEditorUi?): HomeUiState {
        val all = t == HomeTab.All
        val gated = t == HomeTab.Vault && v != VaultUi.Unlocked
        val visible = if (gated) emptyList() else rows
        return HomeUiState(
            loading = false,
            pinned = visible.filter { it.pinned }.toImmutableList(),
            chats = visible.filterNot { it.pinned }.toImmutableList(),
            stories = if (all) stories.toImmutableList() else persistentListOf(),
            archivedCount = if (all) archivedCount else 0,
            requestCount = if (all) requestCount else 0,
            totalUnread = totalUnread,
            self = if (all) self else null,
            tab = t,
            folders = folders.toImmutableList(),
            vault = v,
            editor = e,
        )
    }

    private fun HomeUiState.withPeek(peek: Pair<String, List<PeekMessageUi>>?): HomeUiState {
        val (id, messages) = peek ?: return this
        val row = (pinned + chats).firstOrNull { it.id == id } ?: return this
        return copy(peek = PeekUi(id, row.title, row.avatar, messages.toImmutableList(), inVault = this.tab == HomeTab.Vault))
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val KEY_TAB = "home.tab"
        const val MIN_PIN = 4
        const val MILLIS_PER_SECOND = 1_000L
    }
}
