package com.aether.feature.groups.broadcast

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.BroadcastLists
import com.aether.core.sync.chat.ChatHistoryEraser
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.groups.GroupRepository
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTextField
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.create.ContactPicker
import com.aether.feature.groups.create.ContactUi
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class BroadcastListUiState(
    val isNew: Boolean = true,
    val name: String = "",
    val query: String = "",
    val contacts: ImmutableList<ContactUi> = persistentListOf(),
    val selected: ImmutableList<ContactUi> = persistentListOf(),
    val busy: Boolean = false,
    val failed: Boolean = false,
    val savedChatId: String? = null,
    val deleted: Boolean = false,
) {
    val canSave: Boolean get() = name.isNotBlank() && selected.isNotEmpty() && !busy
}

/** Creates a broadcast list, or renames it, changes who gets it and deletes it. */
@HiltViewModel
class BroadcastListViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val lists: BroadcastLists,
    private val chats: ChatRepository,
    private val eraser: ChatHistoryEraser,
    groups: GroupRepository,
) : ViewModel() {
    private val chatId: Ulid? = savedState.get<String>("chatId")?.let(Ulid::parseOrNull)
    private val form = MutableStateFlow(BroadcastListUiState(isNew = chatId == null, busy = chatId != null))

    val state: StateFlow<BroadcastListUiState> = combine(form, groups.observeContacts()) { current, contacts ->
        val needle = current.query.trim()
        val shown = contacts.filter { it.displayName.contains(needle, true) || it.username?.contains(needle, true) == true }
        current.copy(contacts = shown.map { ContactUi(it.userId, it.displayName, it.username, it.avatarPath) }.toImmutableList())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), form.value)

    init {
        chatId?.let { id -> viewModelScope.launch { load(id) } }
    }

    private suspend fun load(id: Ulid) {
        val list = lists.get(id) ?: return form.update { it.copy(deleted = true) }
        val members = list.members.map { user ->
            val known = chats.observeUser(user).first()
            ContactUi(user, known?.displayName ?: user, known?.username, known?.avatarLocalPath)
        }
        form.update { it.copy(name = list.name, selected = members.toImmutableList(), busy = false) }
    }

    fun onNameChange(name: String) = form.update { it.copy(name = name.take(BroadcastLists.MAX_NAME_LENGTH)) }

    fun onQueryChange(query: String) = form.update { it.copy(query = query) }

    fun onToggle(contact: ContactUi) = form.update { current ->
        val rest = current.selected.filterNot { it.userId == contact.userId }
        val selected = when {
            rest.size < current.selected.size -> rest
            rest.size < BroadcastLists.MAX_MEMBERS -> rest + contact
            else -> return@update current
        }
        current.copy(selected = selected.toImmutableList())
    }

    fun onSave() {
        val current = form.value
        if (!current.canSave) return
        change { it.copy(savedChatId = lists.save(chatId, current.name, current.selected.map { c -> c.userId }).toString()) }
    }

    /** Messages already sent stay in the 1:1 chats. */
    fun onDelete() {
        val id = chatId ?: return
        change { it.copy(deleted = eraser.deleteChat(id)) }
    }

    fun onErrorShown() = form.update { it.copy(failed = false) }

    private fun change(block: suspend (BroadcastListUiState) -> BroadcastListUiState) {
        form.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val done = block(form.value)
                form.update { done.copy(busy = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w("BroadcastList", e) { "list not changed" }
                form.update { it.copy(busy = false, failed = true) }
            }
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

object BroadcastListTags {
    const val NAME = "broadcast_name"
    const val SAVE = "broadcast_save"
    const val DELETE = "broadcast_delete"
}

@Composable
fun BroadcastListRoute(
    onBack: () -> Unit,
    onSaved: (chatId: String) -> Unit,
    onDeleted: () -> Unit,
    viewModel: BroadcastListViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(state.savedChatId) { state.savedChatId?.let { if (state.isNew) onSaved(it) else onBack() } }
    LaunchedEffect(state.deleted) { if (state.deleted) onDeleted() }
    LaunchedEffect(state.failed) {
        if (state.failed) {
            snackbar.showSnackbar(context.getString(R.string.groups_broadcast_failed))
            viewModel.onErrorShown()
        }
    }
    AetherScaffold(
        topBar = {
            GroupsTopBar(
                title = stringResource(if (state.isNew) R.string.groups_broadcast_new else R.string.groups_broadcast_edit),
                subtitle = pluralStringResource(
                    R.plurals.groups_selected_count,
                    state.selected.size,
                    state.selected.size,
                    BroadcastLists.MAX_MEMBERS,
                ),
                onBack = onBack,
            )
        },
        bottomBar = {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                PrimaryPillButton(
                    text = stringResource(if (state.isNew) R.string.groups_broadcast_create else R.string.groups_save),
                    onClick = viewModel::onSave,
                    enabled = state.canSave,
                    busy = state.busy,
                    modifier = Modifier.fillMaxWidth().testTag(BroadcastListTags.SAVE),
                )
            }
        },
        overlay = { AetherSnackbarHost(snackbar) },
    ) { padding ->
        ContactPicker(state.query, state.contacts, state.selected, viewModel::onQueryChange, viewModel::onToggle, padding) {
            item(key = "name") {
                GroupsCard(Modifier.padding(vertical = 6.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        GroupsTextField(
                            value = state.name,
                            onValueChange = viewModel::onNameChange,
                            label = stringResource(R.string.groups_broadcast_name),
                            fieldTag = BroadcastListTags.NAME,
                        )
                        Text(
                            stringResource(R.string.groups_broadcast_note),
                            style = AetherTheme.typography.caption,
                            color = AetherTheme.colors.inkTertiary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
            if (!state.isNew) {
                item(key = "delete") {
                    GroupsCard(Modifier.padding(vertical = 4.dp)) {
                        GroupsRow(
                            title = stringResource(R.string.groups_broadcast_delete),
                            icon = AetherIcon.Delete.image,
                            destructive = true,
                            onClick = viewModel::onDelete,
                            modifier = Modifier.testTag(BroadcastListTags.DELETE),
                        )
                    }
                }
            }
        }
    }
}
