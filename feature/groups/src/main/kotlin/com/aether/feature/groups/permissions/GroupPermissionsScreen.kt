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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.SnackbarHost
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
import com.aether.core.designsystem.controls.AetherCrystalSwitch
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.AdminAction
import com.aether.core.sync.groups.GroupAction
import com.aether.core.sync.groups.SlowMode
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.SectionHeader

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
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_permissions_title), subtitle = state.groupName, onBack = onBack) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        if (state.loading) {
            Column(Modifier.padding(padding)) { repeat(SKELETON_ROWS) { ChatListItemSkeleton() } }
            return@AetherScaffold
        }
        val enabled = state.canEdit && !state.working
        LazyColumn(Modifier.fillMaxSize().testTag(PermissionsTags.LIST), contentPadding = padding) {
            if (!state.canEdit) {
                item(key = "readonly") {
                    Text(
                        stringResource(R.string.groups_permissions_read_only),
                        style = AetherTheme.typography.bodySmall,
                        color = AetherTheme.colors.inkSecondary,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    )
                }
            }
            item(key = "toggles") {
                SectionHeader(stringResource(R.string.groups_permissions_members_can))
                GroupsCard {
                    state.toggles.forEach { toggle ->
                        SwitchRow(
                            title = stringResource(toggle.action.label()),
                            checked = toggle.enabled,
                            enabled = enabled,
                            tag = PermissionsTags.toggle(toggle.action),
                            onChange = { actions.onToggle(toggle.action, it) },
                        )
                    }
                }
            }
            item(key = "slow") {
                SectionHeader(stringResource(R.string.groups_slow_mode))
                GroupsCard {
                    Text(
                        stringResource(R.string.groups_slow_mode_hint),
                        style = AetherTheme.typography.bodySmall,
                        color = AetherTheme.colors.inkSecondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                    SlowModePicker(state.slowMode, enabled, actions::onSlowMode)
                }
            }
            item(key = "approval") {
                SectionHeader(stringResource(R.string.groups_joining))
                GroupsCard {
                    SwitchRow(
                        title = stringResource(R.string.groups_join_approval),
                        subtitle = stringResource(R.string.groups_join_approval_hint),
                        checked = state.joinApproval,
                        enabled = enabled,
                        tag = PermissionsTags.APPROVAL,
                        onChange = actions::onJoinApproval,
                    )
                }
            }
            if (state.canEdit) adminLog(state)
        }
    }
}

private fun LazyListScope.adminLog(state: GroupPermissionsUiState) {
    item(key = "log-header") {
        SectionHeader(stringResource(R.string.groups_admin_log))
        GroupsCard {
            GroupsRow(
                stringResource(R.string.groups_admin_log_hint),
                icon = Icons.Rounded.Lock,
                subtitle = if (state.log.isEmpty()) stringResource(R.string.groups_admin_log_empty) else null,
            )
        }
    }
    items(state.log, key = { it.id }) { row ->
        GroupsCard(Modifier.padding(vertical = 3.dp).testTag(PermissionsTags.LOG_ROW), elevated = false) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(row.sentence(), style = AetherTheme.typography.body, color = AetherTheme.colors.ink)
                Text(row.time, style = AetherTheme.typography.caption, color = AetherTheme.colors.inkTertiary)
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    tag: String,
    onChange: (Boolean) -> Unit,
    subtitle: String? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .aetherTactilePress(enabled = enabled, causticColor = AetherTheme.colors.specularHighlight)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .testTag(tag)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
            if (subtitle != null) Text(subtitle, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary)
        }
        AetherCrystalSwitch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
private fun SlowModePicker(selected: SlowMode, enabled: Boolean, onSelect: (SlowMode) -> Unit) {
    val colors = AetherTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SlowMode.entries.forEach { mode ->
            val isSelected = mode == selected
            val borderColor = if (isSelected) colors.specularHighlight.copy(alpha = 0.55f) else colors.hairline
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp)
                    .aetherTactilePress(
                        enabled = enabled,
                        causticColor = if (isSelected) colors.causticGlow else colors.specularHighlight,
                    )
                    .clip(shape)
                    .background(if (isSelected) colors.outgoingBubbleEnd else colors.surface)
                    .border(0.75.dp, borderColor, shape)
                    .selectable(selected = isSelected, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(mode) })
                    .testTag(PermissionsTags.slowMode(mode)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(mode.label()),
                    style = AetherTheme.typography.label,
                    color = if (isSelected) colors.onOutgoingBubble else colors.ink,
                )
            }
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

private const val SKELETON_ROWS = 6
