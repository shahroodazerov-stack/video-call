package com.aether.feature.groups.device

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.designsystem.controls.AetherCrystalSwitch
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.chat.ChatHistoryEraser
import com.aether.core.sync.chat.ChatRepository
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsRow
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * What a group's profile controls on this device only: screen security, clearing the history, and deleting the
 * whole chat once the user has left it.
 */
@HiltViewModel
class GroupDeviceViewModel @Inject constructor(
    private val eraser: ChatHistoryEraser,
    private val chats: ChatRepository,
) : ViewModel() {
    private val deletedEvents = Channel<Unit>(Channel.CONFLATED)

    /** Fires once the chat is gone, so the screen can leave a profile that no longer exists. */
    val deleted: Flow<Unit> = deletedEvents.receiveAsFlow()

    fun observeScreenSecure(chatId: String): Flow<Boolean> {
        val id = Ulid.parseOrNull(chatId) ?: return flowOf(false)
        return chats.observeChat(id).map { it?.chat?.isScreenSecure == true }
    }

    fun setScreenSecure(chatId: String, secure: Boolean) {
        val id = Ulid.parseOrNull(chatId) ?: return
        viewModelScope.launch { chats.setScreenSecure(id, secure) }
    }

    fun clear(chatId: String) {
        val id = Ulid.parseOrNull(chatId) ?: return
        viewModelScope.launch { eraser.clearHistory(id) }
    }

    fun delete(chatId: String) {
        val id = Ulid.parseOrNull(chatId) ?: return
        viewModelScope.launch { if (eraser.deleteChat(id)) deletedEvents.send(Unit) }
    }
}

private enum class EraseAction { CLEAR, DELETE }

/**
 * Screen security and "Clear history" for every group; "Delete group" only after leaving (members would just
 * receive it again).
 */
@Composable
fun GroupDeviceRows(
    chatId: String,
    isMember: Boolean,
    onDeleted: () -> Unit,
    viewModel: GroupDeviceViewModel = hiltViewModel(),
) {
    var confirm by rememberSaveable { mutableStateOf<EraseAction?>(null) }
    LaunchedEffect(viewModel) { viewModel.deleted.collect { onDeleted() } }
    val secure by remember(chatId) { viewModel.observeScreenSecure(chatId) }.collectAsStateWithLifecycle(false)
    GroupsRow(
        title = stringResource(R.string.groups_info_screen_secure),
        icon = Icons.Rounded.Security,
        subtitle = stringResource(R.string.groups_info_screen_secure_body),
        onClick = { viewModel.setScreenSecure(chatId, !secure) },
        modifier = Modifier.testTag("group-info-screen-secure"),
    ) {
        AetherCrystalSwitch(
            checked = secure,
            onCheckedChange = { viewModel.setScreenSecure(chatId, it) },
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
    GroupsRow(
        title = stringResource(R.string.groups_info_clear_history),
        icon = Icons.Rounded.DeleteSweep,
        destructive = true,
        onClick = { confirm = EraseAction.CLEAR },
        modifier = Modifier.testTag("group-info-clear"),
    )
    if (!isMember) {
        GroupsRow(
            title = stringResource(R.string.groups_info_delete),
            icon = Icons.Rounded.Delete,
            destructive = true,
            onClick = { confirm = EraseAction.DELETE },
            modifier = Modifier.testTag("group-info-delete"),
        )
    }
    val action = confirm ?: return
    val clear = action == EraseAction.CLEAR
    AlertDialog(
        onDismissRequest = { confirm = null },
        containerColor = AetherTheme.colors.surfaceElevated,
        title = { Text(stringResource(if (clear) R.string.groups_info_clear_title else R.string.groups_info_delete_title)) },
        text = { Text(stringResource(if (clear) R.string.groups_info_clear_body else R.string.groups_info_delete_body)) },
        confirmButton = {
            TextButton(
                onClick = {
                    confirm = null
                    if (clear) viewModel.clear(chatId) else viewModel.delete(chatId)
                },
                modifier = Modifier.testTag("group-erase-confirm"),
            ) {
                Text(
                    stringResource(if (clear) R.string.groups_info_clear_confirm else R.string.groups_info_delete_confirm),
                    color = AetherTheme.colors.error,
                )
            }
        },
        dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.groups_cancel)) } },
    )
}
