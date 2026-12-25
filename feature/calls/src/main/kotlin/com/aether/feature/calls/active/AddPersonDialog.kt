package com.aether.feature.calls.active

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.feature.calls.R
import com.aether.feature.calls.engine.CallContact
import com.aether.feature.calls.engine.CallTargetResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

@HiltViewModel
class AddPersonViewModel @Inject constructor(targets: CallTargetResolver) : ViewModel() {
    /** `null` until read. */
    val contacts: StateFlow<ImmutableList<CallContact>?> =
        targets.contacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** Picks the contact who is rung into the call. */
@Composable
internal fun AddPersonDialog(onAdd: (userId: ByteArray) -> Unit, onDismiss: () -> Unit, viewModel: AddPersonViewModel = hiltViewModel()) {
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    AddPersonDialog(
        contacts = contacts,
        onPick = { contact ->
            contact.userId?.let(onAdd)
            onDismiss()
        },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun AddPersonDialog(contacts: ImmutableList<CallContact>?, onPick: (CallContact) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.call_add_title)) },
        text = {
            if (contacts?.isEmpty() == true) Text(stringResource(R.string.call_add_empty))
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(contacts.orEmpty(), key = { it.id }) { contact ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button) { onPick(contact) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AetherAvatar(AvatarUiModel(id = contact.id, displayName = contact.name), size = 40.dp, contentDescription = null)
                        Text(contact.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.call_add_cancel)) } },
    )
}
