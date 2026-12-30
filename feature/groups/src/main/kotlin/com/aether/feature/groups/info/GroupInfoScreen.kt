package com.aether.feature.groups.info

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.automirrored.rounded.Message
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.aether.core.database.model.GroupRole
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.OrbStyle
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.sheet.AetherBottomSheet
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.GroupLimits
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupAvatar
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsHeaderOrbAction
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTextField
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.RoleBadge
import com.aether.feature.groups.common.SectionHeader
import com.aether.feature.groups.common.rememberGroupsSheet
import com.aether.feature.groups.create.ContactUi
import kotlinx.collections.immutable.ImmutableList

private val MemberCardShape = RoundedCornerShape(20.dp)

/** Navigation out of the group profile (routed by the graph through `AetherNavigator`). */
class GroupInfoNavigation(
    val onBack: () -> Unit,
    val onOpenChat: (chatId: String) -> Unit,
    val onLeft: () -> Unit,
    val onPermissions: () -> Unit,
    val onInvite: () -> Unit,
    val onCommunity: (communityId: String) -> Unit,
    val onReport: (userId: String) -> Unit,
)

/** Extra rows contributed by later phases (mute, export, admin log…), rendered in the actions card. */
typealias GroupInfoExtraRows = @Composable (header: GroupHeaderUi) -> Unit

@Composable
fun GroupInfoRoute(
    navigation: GroupInfoNavigation,
    extraRows: GroupInfoExtraRows = {},
    viewModel: GroupInfoViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val members = viewModel.members.collectAsLazyPagingItems()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(viewModel) {
        viewModel.oneShotEvents.collect { event ->
            when (event) {
                is GroupInfoEvent.OpenChat -> navigation.onOpenChat(event.chatId)
                GroupInfoEvent.Left -> navigation.onLeft()
            }
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(viewModel::onIconPicked) }
    GroupInfoScreen(
        state = state,
        members = members,
        actions = viewModel,
        navigation = navigation,
        snackbar = snackbar,
        onPickIcon = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        extraRows = extraRows,
    )
}

/** What the group profile screen can ask for (implemented by [GroupInfoViewModel]; fakes in tests). */
interface GroupInfoActions {
    fun onMemberClick(member: MemberUi)

    fun onDismissMember()

    fun onMessageMember(member: MemberUi)

    fun onSetRole(member: MemberUi, role: GroupRole)

    fun onRemoveMember(member: MemberUi)

    fun onSaveInfo(name: String, description: String)

    fun onAddMembers(userIds: List<String>)

    fun onLeave()
}

/** Stateless group profile: header, actions card, virtualized member list, member sheet and dialogs. */
@Composable
fun GroupInfoScreen(
    state: GroupInfoUiState,
    members: LazyPagingItems<MemberUi>,
    actions: GroupInfoActions,
    navigation: GroupInfoNavigation,
    snackbar: SnackbarHostState,
    onPickIcon: () -> Unit,
    extraRows: GroupInfoExtraRows = {},
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var addingMembers by rememberSaveable { mutableStateOf(false) }
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    AetherScaffold(
        topBar = { GroupsTopBar(title = state.header?.name.orEmpty(), onBack = navigation.onBack) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        val header = state.header
        if (header == null) {
            Column(Modifier.padding(padding)) { repeat(SKELETON_ROWS) { ChatListItemSkeleton() } }
            return@AetherScaffold
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item(key = "header") { Header(header, onEdit = { editing = true }) }
            item(key = "actions") {
                GroupsCard {
                    if (header.canEditInfo) {
                        GroupsRow(stringResource(R.string.groups_edit_info), icon = Icons.Rounded.Edit, onClick = { editing = true })
                        GroupsRow(
                            stringResource(R.string.groups_change_icon),
                            icon = Icons.Rounded.Image,
                            onClick = onPickIcon,
                        )
                    }
                    if (header.isAdmin) {
                        GroupsRow(
                            stringResource(R.string.groups_permissions),
                            subtitle = stringResource(R.string.groups_permissions_hint),
                            icon = Icons.Rounded.AdminPanelSettings,
                            onClick = navigation.onPermissions,
                        )
                    }
                    if (header.isMember) {
                        GroupsRow(
                            stringResource(R.string.groups_invite_link),
                            subtitle = if (header.pendingJoinRequests > 0) {
                                pluralStringResource(
                                    R.plurals.groups_pending_requests,
                                    header.pendingJoinRequests,
                                    header.pendingJoinRequests,
                                )
                            } else {
                                null
                            },
                            icon = Icons.Rounded.Shield,
                            onClick = navigation.onInvite,
                        )
                    }
                    extraRows(header)
                }
            }
            membersSection(header, members, onAdd = { addingMembers = true }, onClick = actions::onMemberClick)
            item(key = "leave") {
                Spacer(Modifier.height(20.dp))
                if (header.isMember) {
                    GroupsCard {
                        GroupsRow(
                            stringResource(R.string.groups_leave),
                            icon = Icons.AutoMirrored.Rounded.ExitToApp,
                            destructive = true,
                            onClick = { confirmLeave = true },
                        )
                    }
                }
                Spacer(Modifier.height(32.dp))
            }
        }
        if (editing) {
            EditInfoDialog(
                header,
                onDismiss = { editing = false },
                onSave = { n, d -> actions.onSaveInfo(n, d).also { editing = false } },
            )
        }
        if (confirmLeave) {
            LeaveDialog(header.name, onDismiss = { confirmLeave = false }, onConfirm = {
                confirmLeave = false
                actions.onLeave()
            })
        }
        MemberSheet(state, actions, navigation.onReport)
        AddMembersSheet(
            visible = addingMembers,
            candidates = state.addCandidates,
            onDismiss = { addingMembers = false },
            onAdd = {
                addingMembers = false
                actions.onAddMembers(it)
            },
        )
    }
}

@Composable
private fun Header(header: GroupHeaderUi, onEdit: () -> Unit) {
    val colors = AetherTheme.colors
    GroupsCard(Modifier.padding(top = 8.dp, bottom = 12.dp), elevated = true) {
        Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            GroupAvatar(header.avatar, size = 104.dp)
            Spacer(Modifier.height(14.dp))
            Text(
                header.name,
                style = AetherTheme.typography.headline,
                color = colors.ink,
                textAlign = TextAlign.Center,
                modifier = Modifier.then(if (header.canEditInfo) Modifier.clickable(role = Role.Button, onClick = onEdit) else Modifier),
            )
            Text(
                pluralStringResource(R.plurals.groups_member_count, header.memberCount, header.memberCount),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
            )
            header.description?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, style = AetherTheme.typography.body, color = colors.ink, textAlign = TextAlign.Center)
            }
            if (!header.isMember) {
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.groups_not_member), style = AetherTheme.typography.caption, color = colors.alert)
            }
        }
    }
}

private fun LazyListScope.membersSection(
    header: GroupHeaderUi,
    members: LazyPagingItems<MemberUi>,
    onAdd: () -> Unit,
    onClick: (MemberUi) -> Unit,
) {
    item(key = "members_header") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionHeader(pluralStringResource(R.plurals.groups_member_count, header.memberCount, header.memberCount), Modifier.weight(1f))
            if (header.canAddMembers) {
                GroupsHeaderOrbAction(
                    icon = Icons.Rounded.PersonAdd,
                    contentDescription = stringResource(R.string.groups_add_members),
                    onClick = onAdd,
                    style = OrbStyle.TurquoiseCrystal,
                    modifier = Modifier.padding(end = 16.dp, top = 12.dp).testTag(GroupInfoTags.ADD_MEMBERS),
                )
            }
        }
    }
    items(count = members.itemCount, key = members.itemKey { it.userId }, contentType = { "member" }) { index ->
        val member = members[index]
        if (member == null) ChatListItemSkeleton() else MemberRow(member, onClick = { onClick(member) })
    }
}

object GroupInfoTags {
    const val ADD_MEMBERS = "group_info_add_members"
    fun member(id: String) = "group_info_member_$id"
}

@Composable
internal fun MemberRow(member: MemberUi, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    AetherCeramicCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .aetherTactilePress(enabled = !member.isSelf, causticColor = colors.specularHighlight),
        shape = MemberCardShape,
        elevated = false,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = !member.isSelf, role = Role.Button, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .testTag(GroupInfoTags.member(member.userId)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AetherAvatar(AvatarUiModel(member.userId, member.name, member.avatarPath), size = 44.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (member.isSelf) stringResource(R.string.groups_you) else member.name,
                    style = AetherTheme.typography.bodyEmphasis,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                member.username?.let { Text("@$it", style = AetherTheme.typography.bodySmall, color = colors.inkSecondary, maxLines = 1) }
            }
            RoleBadge(member.role)
        }
    }
}

@Composable
private fun MemberSheet(state: GroupInfoUiState, viewModel: GroupInfoActions, onReport: (userId: String) -> Unit) {
    val selected = state.selectedMember
    val sheet = rememberGroupsSheet(visible = selected != null)
    AetherBottomSheet(state = sheet, onDismissRequest = viewModel::onDismissMember) {
        val actions = selected ?: return@AetherBottomSheet
        val member = actions.member
        Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            AetherAvatar(AvatarUiModel(member.userId, member.name, member.avatarPath), size = 52.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(member.name, style = AetherTheme.typography.title, color = AetherTheme.colors.ink)
                RoleBadge(member.role)
            }
        }
        GroupsRow(
            stringResource(R.string.groups_message_member, member.name),
            icon = Icons.AutoMirrored.Rounded.Message,
            onClick = { viewModel.onMessageMember(member) },
        )
        actions.assignableRoles.forEach { role ->
            GroupsRow(
                stringResource(roleActionLabel(member.role, role)),
                icon = Icons.Rounded.AdminPanelSettings,
                onClick = { viewModel.onSetRole(member, role) },
            )
        }
        if (actions.canRemove) {
            GroupsRow(
                stringResource(R.string.groups_remove_member),
                icon = Icons.Rounded.PersonRemove,
                destructive = true,
                onClick = { viewModel.onRemoveMember(member) },
            )
        }
        GroupsRow(
            stringResource(R.string.groups_report_member, member.name),
            icon = Icons.Rounded.Flag,
            destructive = true,
            onClick = {
                viewModel.onDismissMember()
                onReport(member.userId)
            },
        )
        Spacer(Modifier.height(16.dp))
    }
}

private fun roleActionLabel(current: GroupRole, target: GroupRole): Int = when (target) {
    GroupRole.ADMIN -> R.string.groups_make_admin
    GroupRole.MODERATOR -> if (current == GroupRole.ADMIN) R.string.groups_demote_to_moderator else R.string.groups_make_moderator
    else -> R.string.groups_demote_to_member
}

@Composable
private fun EditInfoDialog(header: GroupHeaderUi, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(header.name) }
    var description by rememberSaveable { mutableStateOf(header.description.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AetherTheme.colors.surfaceElevated,
        title = { Text(stringResource(R.string.groups_edit_info)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                GroupsTextField(
                    value = name,
                    onValueChange = { name = it.take(GroupLimits.MAX_NAME_LENGTH) },
                    label = stringResource(R.string.groups_name),
                )
                GroupsTextField(
                    value = description,
                    onValueChange = { description = it.take(GroupLimits.MAX_DESCRIPTION_LENGTH) },
                    label = stringResource(R.string.groups_description_optional),
                    singleLine = false,
                    minLines = 2,
                    maxLines = 6,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name, description) },
                enabled = GroupLimits.validName(name),
            ) { Text(stringResource(R.string.groups_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.groups_cancel)) } },
    )
}

@Composable
internal fun LeaveDialog(name: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AetherTheme.colors.surfaceElevated,
        title = { Text(stringResource(R.string.groups_leave_title, name)) },
        text = { Text(stringResource(R.string.groups_leave_body)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.groups_leave), color = AetherTheme.colors.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.groups_cancel)) } },
    )
}

@Composable
internal fun AddMembersSheet(visible: Boolean, candidates: ImmutableList<ContactUi>, onDismiss: () -> Unit, onAdd: (List<String>) -> Unit) {
    val sheet = rememberGroupsSheet(visible = visible, detent = SheetDetent.Expanded)
    var chosen by remember(visible) { mutableStateOf(emptySet<String>()) }
    AetherBottomSheet(state = sheet, onDismissRequest = onDismiss) {
        Text(
            stringResource(R.string.groups_add_members),
            style = AetherTheme.typography.title,
            color = AetherTheme.colors.ink,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 8.dp)) {
            items(candidates, key = { it.userId }) { contact ->
                val selected = contact.userId in chosen
                GroupsRow(
                    title = contact.name,
                    subtitle = contact.username?.let { "@$it" },
                    onClick = { chosen = if (selected) chosen - contact.userId else chosen + contact.userId },
                    trailing = {
                        if (selected) Text("✓", style = AetherTheme.typography.title, color = AetherTheme.colors.accent)
                    },
                )
            }
        }
        PrimaryPillButton(
            text = pluralStringResource(R.plurals.groups_add_count, chosen.size, chosen.size),
            onClick = { onAdd(chosen.toList()) },
            enabled = chosen.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
    }
}

private const val SKELETON_ROWS = 6
