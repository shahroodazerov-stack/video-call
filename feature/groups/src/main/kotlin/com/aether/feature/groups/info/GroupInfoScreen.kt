package com.aether.feature.groups.info

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.aether.core.database.model.GroupRole
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherDialog
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.Give
import com.aether.core.designsystem.matter.rememberPress
import com.aether.core.designsystem.matter.squish
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.sheet.AetherSheet
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.SheetTitle
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.groups.GroupLimits
import com.aether.feature.groups.R
import com.aether.feature.groups.common.ConfirmLoss
import com.aether.feature.groups.common.GroupAvatar
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.PageButton
import com.aether.feature.groups.common.PageMargin
import com.aether.feature.groups.common.PersonRow
import com.aether.feature.groups.common.RoleBadge
import com.aether.feature.groups.common.loadingRows
import com.aether.feature.groups.create.ContactUi
import kotlinx.collections.immutable.ImmutableList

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

/** Extra rows contributed by later phases (mute, export, admin log…), shown with the other actions. */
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

/** Stateless group profile: header, actions, virtualized member list, member sheet and dialogs. */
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
    val header = state.header
    val listState = rememberLazyListState()
    val pastName by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
    AetherPage(
        title = if (pastName) header?.name.orEmpty() else "",
        onBack = navigation.onBack,
        listState = listState,
        overlay = {
            AetherSnackbarHost(snackbar)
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
        },
    ) {
        if (header == null) return@AetherPage loadingRows()
        item(key = "header") { Header(header, onEdit = { editing = true }) }
        item(key = "actions") {
            Column {
                GroupActions(header, navigation, onEdit = { editing = true }, onPickIcon = onPickIcon)
                extraRows(header)
            }
        }
        membersSection(header, members, onAdd = { addingMembers = true }, onClick = actions::onMemberClick)
        if (header.isMember) {
            item(key = "leave") {
                GroupsRow(
                    stringResource(R.string.groups_leave),
                    icon = AetherIcon.Exit.image,
                    danger = true,
                    onClick = { confirmLeave = true },
                    modifier = Modifier.padding(top = 24.dp),
                )
            }
        }
    }
    if (header == null) return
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
}

@Composable
private fun GroupActions(header: GroupHeaderUi, navigation: GroupInfoNavigation, onEdit: () -> Unit, onPickIcon: () -> Unit) {
    if (header.canEditInfo) {
        GroupsRow(stringResource(R.string.groups_edit_info), icon = AetherIcon.Draw.image, onClick = onEdit)
        GroupsRow(stringResource(R.string.groups_change_icon), icon = AetherIcon.Photo.image, onClick = onPickIcon)
    }
    if (header.isAdmin) {
        GroupsRow(
            stringResource(R.string.groups_permissions),
            subtitle = stringResource(R.string.groups_permissions_hint),
            icon = AetherIcon.Shield.image,
            onClick = navigation.onPermissions,
        )
    }
    if (header.isMember) {
        val waiting = header.pendingJoinRequests
        GroupsRow(
            stringResource(R.string.groups_invite_link),
            subtitle = if (waiting > 0) pluralStringResource(R.plurals.groups_pending_requests, waiting, waiting) else null,
            icon = AetherIcon.QrCode.image,
            onClick = navigation.onInvite,
        )
    }
}

/** The group in the middle of its own page: its members float together as one cluster of bubbles. */
@Composable
private fun Header(header: GroupHeaderUi, onEdit: () -> Unit) {
    val colors = AetherTheme.colors
    val press = rememberPress()
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (header.canEditInfo) {
                    Modifier
                        .squish(press, give = Give.Soft)
                        .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onEdit)
                } else {
                    Modifier
                },
            )
            .padding(start = 24.dp, end = 24.dp, top = 6.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(contentAlignment = Alignment.Center) {
            BubbleSatellites(around = PORTRAIT)
            GroupAvatar(header.avatar, size = PORTRAIT)
        }
        Spacer(Modifier.height(16.dp))
        Text(
            header.name,
            style = AetherTheme.typography.headline,
            color = colors.ink,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            pluralStringResource(R.plurals.groups_member_count, header.memberCount, header.memberCount),
            style = AetherTheme.typography.label,
            color = colors.inkSecondary,
        )
        header.description?.let {
            Text(
                it,
                style = AetherTheme.typography.body,
                color = colors.ink,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
        if (!header.isMember) {
            Text(
                stringResource(R.string.groups_not_member),
                style = AetherTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.padding(top = 10.dp),
            )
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
            SectionTitle(stringResource(R.string.groups_members), Modifier.weight(1f))
            if (header.canAddMembers) {
                AetherPebble(
                    onClick = onAdd,
                    contentDescription = stringResource(R.string.groups_add_members),
                    size = 48.dp,
                    style = PebbleStyle.Mine,
                    modifier = Modifier.padding(end = PageMargin, top = 12.dp).testTag(GroupInfoTags.ADD_MEMBERS),
                ) {
                    Icon(AetherIcon.PersonAdd.image, contentDescription = null, modifier = Modifier.size(22.dp))
                }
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
    PersonRow(
        id = member.userId,
        name = if (member.isSelf) stringResource(R.string.groups_you) else member.name,
        username = member.username,
        avatarPath = member.avatarPath,
        onClick = if (member.isSelf) null else onClick,
        modifier = Modifier.testTag(GroupInfoTags.member(member.userId)),
        trailing = { RoleBadge(member.role) },
    )
}

@Composable
private fun MemberSheet(state: GroupInfoUiState, viewModel: GroupInfoActions, onReport: (userId: String) -> Unit) {
    val selected = state.selectedMember
    AetherSheet(visible = selected != null, onDismiss = viewModel::onDismissMember) {
        val actions = selected ?: return@AetherSheet
        val member = actions.member
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AetherAvatar(AvatarUiModel(member.userId, member.name, member.avatarPath), size = 96.dp, contentDescription = null)
            Spacer(Modifier.height(10.dp))
            Text(member.name, style = AetherTheme.typography.title, color = AetherTheme.colors.ink)
            RoleBadge(member.role)
        }
        GroupsRow(
            stringResource(R.string.groups_message_member, member.name),
            icon = AetherIcon.Chats.image,
            onClick = { viewModel.onMessageMember(member) },
        )
        actions.assignableRoles.forEach { role ->
            GroupsRow(
                stringResource(roleActionLabel(member.role, role)),
                icon = AetherIcon.Shield.image,
                onClick = { viewModel.onSetRole(member, role) },
            )
        }
        if (actions.canRemove) {
            GroupsRow(
                stringResource(R.string.groups_remove_member),
                icon = AetherIcon.PersonRemove.image,
                danger = true,
                onClick = { viewModel.onRemoveMember(member) },
            )
        }
        GroupsRow(
            stringResource(R.string.groups_report_member, member.name),
            icon = AetherIcon.Flag.image,
            danger = true,
            onClick = {
                viewModel.onDismissMember()
                onReport(member.userId)
            },
            modifier = Modifier.padding(bottom = 16.dp),
        )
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
    AetherDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.groups_edit_info)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                AetherTextField(
                    value = name,
                    onValueChange = { name = it.take(GroupLimits.MAX_NAME_LENGTH) },
                    label = stringResource(R.string.groups_name),
                    singleLine = true,
                )
                AetherTextField(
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
            AetherTextButton(
                onClick = { onSave(name, description) },
                enabled = GroupLimits.validName(name),
                role = TextButtonRole.Primary,
            ) { Text(stringResource(R.string.groups_save)) }
        },
        dismissButton = { AetherTextButton(onClick = onDismiss) { Text(stringResource(R.string.groups_cancel)) } },
    )
}

@Composable
internal fun LeaveDialog(name: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmLoss(
        title = stringResource(R.string.groups_leave_title, name),
        body = stringResource(R.string.groups_leave_body),
        confirm = stringResource(R.string.groups_leave),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
internal fun AddMembersSheet(visible: Boolean, candidates: ImmutableList<ContactUi>, onDismiss: () -> Unit, onAdd: (List<String>) -> Unit) {
    var chosen by remember(visible) { mutableStateOf(emptySet<String>()) }
    AetherSheet(visible = visible, onDismiss = onDismiss, detent = SheetDetent.Expanded) {
        SheetTitle(stringResource(R.string.groups_add_members))
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 8.dp)) {
            items(candidates, key = { it.userId }) { contact ->
                val selected = contact.userId in chosen
                PersonRow(
                    id = contact.userId,
                    name = contact.name,
                    username = contact.username,
                    avatarPath = contact.avatarPath,
                    checked = selected,
                    onClick = { chosen = if (selected) chosen - contact.userId else chosen + contact.userId },
                )
            }
        }
        PageButton(
            text = pluralStringResource(R.plurals.groups_add_count, chosen.size, chosen.size),
            onClick = { onAdd(chosen.toList()) },
            enabled = chosen.isNotEmpty(),
        )
    }
}

private val PORTRAIT = 148.dp
