package com.aether.feature.groups.invite

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherSnackbarHost
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupAvatar
import com.aether.feature.groups.common.GroupsRow
import kotlinx.coroutines.launch

@Composable
fun GroupInviteRoute(onBack: () -> Unit, viewModel: GroupInviteViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(context.getString(it))
            viewModel.onMessageShown()
        }
    }
    val copied = stringResource(R.string.groups_invite_copied)
    GroupInviteScreen(
        state = state,
        actions = viewModel,
        onBack = onBack,
        snackbar = snackbar,
        onShare = { link ->
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
            context.startActivity(Intent.createChooser(send, null))
        },
        onCopy = { link ->
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(state.groupName, link)))
                snackbar.showSnackbar(copied)
            }
        },
    )
}

/** Phase 112 — invite link + branded QR (admins) and the join-request queue (approvers). */
@Composable
fun GroupInviteScreen(
    state: GroupInviteUiState,
    actions: GroupInviteActions,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
    onShare: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    AetherPage(
        title = stringResource(R.string.groups_invite_title),
        subtitle = state.groupName,
        onBack = onBack,
        listModifier = Modifier.testTag(InviteTags.LIST),
        overlay = { AetherSnackbarHost(snackbar) },
    ) {
        if (state.loading) return@AetherPage loadingRows()
        item(key = "link") { LinkSection(state, actions, onShare, onCopy) }
        if (!state.canApprove) return@AetherPage
        item(key = "requests-header") {
            Column {
                SectionTitle(stringResource(R.string.groups_join_requests))
                if (state.requests.isEmpty()) PageNote(stringResource(R.string.groups_join_requests_empty))
            }
        }
        items(state.requests, key = { it.userId }) { request ->
            JoinRequestRow(request, enabled = !state.working, actions = actions, modifier = Modifier.animateItem())
        }
    }
}

@Composable
private fun LinkSection(state: GroupInviteUiState, actions: GroupInviteActions, onShare: (String) -> Unit, onCopy: (String) -> Unit) {
    val link = state.link
    val qr = state.qr
    if (link == null || qr == null) {
        EmptyState(
            icon = AetherIcon.QrCode.image,
            title = stringResource(R.string.groups_invite_none),
            body = if (state.isAdmin) null else stringResource(R.string.groups_invite_admin_only),
            actionLabel = if (state.isAdmin) stringResource(R.string.groups_invite_create) else null,
            onAction = { if (!state.working) actions.onResetLink() },
            actionModifier = Modifier.testTag(InviteTags.CREATE),
        )
        return
    }
    val colors = AetherTheme.colors
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        GroupQrCode(
            matrix = qr,
            description = stringResource(R.string.groups_invite_qr_description, state.groupName),
            modifier = Modifier.testTag(InviteTags.QR),
        ) {
            state.avatar?.let { GroupAvatar(it, size = 44.dp) }
        }
        Text(
            link,
            style = AetherTheme.typography.bodySmall,
            color = colors.inkSecondary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.padding(start = 40.dp, end = 40.dp, top = 18.dp).testTag(InviteTags.LINK),
        )
        Text(
            stringResource(if (state.joinApproval) R.string.groups_invite_hint_approval else R.string.groups_invite_hint),
            style = AetherTheme.typography.bodySmall,
            color = colors.inkSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp, vertical = 10.dp),
        )
        GroupsRow(stringResource(R.string.groups_invite_share), icon = AetherIcon.Share.image, onClick = { onShare(link) })
        GroupsRow(stringResource(R.string.groups_invite_copy), icon = AetherIcon.Copy.image, onClick = { onCopy(link) })
        if (state.isAdmin) {
            GroupsRow(
                stringResource(R.string.groups_invite_reset),
                icon = AetherIcon.Refresh.image,
                onClick = actions::onResetLink,
                modifier = Modifier.testTag(InviteTags.RESET),
            )
            GroupsRow(
                stringResource(R.string.groups_invite_revoke),
                icon = AetherIcon.LinkOff.image,
                danger = true,
                onClick = actions::onRevokeLink,
                modifier = Modifier.testTag(InviteTags.REVOKE),
            )
        }
    }
}

/** Someone at the door, with the two answers right beside them. */
@Composable
private fun JoinRequestRow(request: JoinRequestUi, enabled: Boolean, actions: GroupInviteActions, modifier: Modifier = Modifier) {
    PersonRow(
        id = request.userId,
        name = request.name,
        username = request.username,
        avatarPath = request.avatarPath,
        modifier = modifier.testTag(InviteTags.request(request.userId)),
        trailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AetherPebble(
                    onClick = { actions.onDecline(request.userId) },
                    contentDescription = stringResource(R.string.groups_decline),
                    size = 48.dp,
                    enabled = enabled,
                ) { Icon(AetherIcon.Close.image, contentDescription = null, modifier = Modifier.size(20.dp)) }
                AetherPebble(
                    onClick = { actions.onApprove(request.userId) },
                    contentDescription = stringResource(R.string.groups_approve),
                    size = 48.dp,
                    style = PebbleStyle.Accept,
                    enabled = enabled,
                ) { Icon(AetherIcon.Check.image, contentDescription = null, modifier = Modifier.size(22.dp)) }
            }
        },
    )
}

/** Test tags of the invite and join screens. */
object InviteTags {
    const val LIST = "invite_list"
    const val QR = "invite_qr"
    const val LINK = "invite_link"
    const val CREATE = "invite_create"
    const val RESET = "invite_reset"
    const val REVOKE = "invite_revoke"
    const val JOIN = "join_request"

    fun request(userId: String) = "join_request_$userId"
}
