package com.aether.feature.groups.permissions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.AetherSwitch
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.AdminAction
import com.aether.core.sync.groups.GroupAction
import com.aether.core.sync.groups.SlowMode
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsRow

@Composable
fun GroupPermissionsRoute(onBack: () -> Unit, viewModel: GroupPermissionsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    GroupPermissionsScreen(state = state, actions = viewModel, onBack = onBack, snackbar = snackbar)
}

/** Phase 111 — permission toggles, Slow Mode, join approval and (admins only) the encrypted Admin Action Log. */
@Composable
fun GroupPermissionsScreen(
    state: GroupPermissionsUiState,
    actions: GroupPermissionsActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
) {
    AetherPage(
        title = stringResource(R.string.groups_permissions_title),
        subtitle = state.groupName,
        onBack = onBack,
        listModifier = Modifier.testTag(PermissionsTags.LIST),
        overlay = { AetherSnackbarHost(snackbar) },
    ) {
        if (state.loading) return@AetherPage loadingRows()
        val enabled = state.canEdit && !state.working
        if (!state.canEdit) item(key = "readonly") { PageNote(stringResource(R.string.groups_permissions_read_only)) }
        item(key = "toggles") {
            Column {
                SectionTitle(stringResource(R.string.groups_permissions_members_can))
                state.toggles.forEach { toggle ->
                    SwitchRow(
                        title = stringResource(toggle.action.label()),
                        checked = toggle.enabled,
                        enabled = enabled,
                        onChange = { actions.onToggle(toggle.action, it) },
                        modifier = Modifier.testTag(PermissionsTags.toggle(toggle.action)),
                    )
                }
            }
        }
        item(key = "slow") {
            Column {
                SectionTitle(stringResource(R.string.groups_slow_mode))
                PageNote(stringResource(R.string.groups_slow_mode_hint))
                SlowModePicker(state.slowMode, enabled, actions::onSlowMode)
            }
        }
        item(key = "approval") {
            Column {
                SectionTitle(stringResource(R.string.groups_joining))
                SwitchRow(
                    title = stringResource(R.string.groups_join_approval),
                    subtitle = stringResource(R.string.groups_join_approval_hint),
                    checked = state.joinApproval,
                    enabled = enabled,
                    onChange = actions::onJoinApproval,
                    modifier = Modifier.testTag(PermissionsTags.APPROVAL),
                )
            }
        }
        if (state.canEdit) adminLog(state)
    }
}

private fun LazyListScope.adminLog(state: GroupPermissionsUiState) {
    item(key = "log-header") {
        Column {
            SectionTitle(stringResource(R.string.groups_admin_log))
            PageNote(stringResource(if (state.log.isEmpty()) R.string.groups_admin_log_empty else R.string.groups_admin_log_hint))
        }
    }
    items(state.log, key = { it.id }) { row ->
        AetherRow(title = row.sentence(), subtitle = row.time, modifier = Modifier.testTag(PermissionsTags.LOG_ROW))
    }
}

/** How long members wait between two messages. The names are short, so the choices stay in one line that scrolls. */
@Composable
private fun SlowModePicker(selected: SlowMode, enabled: Boolean, onSelect: (SlowMode) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = PageMargin, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SlowMode.entries.forEach { mode ->
            AetherChip(
                label = stringResource(mode.label()),
                selected = mode == selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = { onSelect(mode) },
                modifier = Modifier.testTag(PermissionsTags.slowMode(mode)),
            )
        }
    }
}

@Composable
private fun LogPersonUi.display(asObject: Boolean = false): String = when {
    isSelf -> stringResource(if (asObject) R.string.groups_log_you_object else R.string.groups_log_you)
    name == null -> stringResource(if (asObject) R.string.groups_log_former_member_object else R.string.groups_log_former_member)
    else -> name
}

@Composable
private fun AdminLogRowUi.sentence(): String {
    val actorName = actor.display()
    val targetNames = targets.map { it.display(asObject = true) }.joinToString(", ")
    return when (action) {
        AdminAction.GROUP_CREATED -> stringResource(R.string.groups_log_created, actorName)
        AdminAction.MEMBERS_ADDED -> stringResource(R.string.groups_log_added, actorName, targetNames)
        AdminAction.MEMBER_REMOVED -> stringResource(R.string.groups_log_removed, actorName, targetNames)
        AdminAction.ROLE_CHANGED -> stringResource(R.string.groups_log_role, actorName, targetNames)
        AdminAction.INFO_CHANGED -> stringResource(R.string.groups_log_info, actorName)
        AdminAction.POLICY_CHANGED -> stringResource(R.string.groups_log_policy, actorName)
        AdminAction.JOIN_APPROVED -> stringResource(R.string.groups_log_approved, actorName, targetNames)
        AdminAction.INVITE_LINK_RESET -> stringResource(R.string.groups_log_invite, actorName)
        AdminAction.OTHER -> stringResource(R.string.groups_log_other, actorName)
    }
}

private fun GroupAction.label(): Int = when (this) {
    GroupAction.SEND_MESSAGES -> R.string.groups_perm_send_messages
    GroupAction.SEND_MEDIA -> R.string.groups_perm_send_media
    GroupAction.CREATE_POLLS -> R.string.groups_perm_create_polls
    GroupAction.EDIT_GROUP_INFO -> R.string.groups_perm_edit_info
    GroupAction.ADD_MEMBERS -> R.string.groups_perm_add_members
    GroupAction.APPROVE_JOIN_REQUESTS -> R.string.groups_perm_approve_requests
}

private fun SlowMode.label(): Int = when (this) {
    SlowMode.OFF -> R.string.groups_slow_mode_off
    SlowMode.TEN_SECONDS -> R.string.groups_slow_mode_10s
    SlowMode.THIRTY_SECONDS -> R.string.groups_slow_mode_30s
    SlowMode.ONE_MINUTE -> R.string.groups_slow_mode_1m
    SlowMode.FIVE_MINUTES -> R.string.groups_slow_mode_5m
}

/** Test tags of the permissions screen. */
object PermissionsTags {
    const val LIST = "permissions_list"
    const val APPROVAL = "permissions_join_approval"
    const val LOG_ROW = "permissions_log_row"

    fun toggle(action: GroupAction) = "permissions_toggle_${action.name}"

    fun slowMode(mode: SlowMode) = "permissions_slow_${mode.name}"
}
