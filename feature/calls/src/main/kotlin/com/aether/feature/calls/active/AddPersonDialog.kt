package com.aether.feature.calls.active

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextButton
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
    AetherDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.call_add_title)) },
        text = {
            if (contacts?.isEmpty() == true) Text(stringResource(R.string.call_add_empty))
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(contacts.orEmpty(), key = { it.id }) { contact ->
                    AetherRow(
                        title = contact.name,
                        onClick = { onPick(contact) },
                        leading = {
                            AetherAvatar(
                                AvatarUiModel(id = contact.id, displayName = contact.name),
                                size = 44.dp,
                                contentDescription = null,
                            )
                        },
                    )
                }
            }
        },
        confirmButton = { AetherTextButton(onClick = onDismiss) { Text(stringResource(R.string.call_add_cancel)) } },
    )
}
