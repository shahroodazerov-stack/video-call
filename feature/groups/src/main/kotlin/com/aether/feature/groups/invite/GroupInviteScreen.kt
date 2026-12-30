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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.SnackbarHost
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
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.groups.R
import com.aether.feature.groups.common.GroupAvatar
import com.aether.feature.groups.common.GroupsCard
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.common.GroupsTopBar
import com.aether.feature.groups.common.PrimaryPillButton
import com.aether.feature.groups.common.SectionHeader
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
    AetherScaffold(
        topBar = { GroupsTopBar(title = stringResource(R.string.groups_invite_title), subtitle = state.groupName, onBack = onBack) },
        overlay = { SnackbarHost(snackbar) },
    ) { padding ->
        if (state.loading) {
            Column(Modifier.padding(padding)) { repeat(SKELETON_ROWS) { ChatListItemSkeleton() } }
            return@AetherScaffold
        }
        LazyColumn(Modifier.fillMaxSize().testTag(InviteTags.LIST), contentPadding = padding) {
            item(key = "link") { LinkSection(state, actions, onShare, onCopy) }
            if (state.canApprove) {
                item(key = "requests-header") {
                    SectionHeader(stringResource(R.string.groups_join_requests))
                    if (state.requests.isEmpty()) {
                        Text(
                            stringResource(R.string.groups_join_requests_empty),
                            style = AetherTheme.typography.bodySmall,
                            color = AetherTheme.colors.inkSecondary,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                }
                items(state.requests, key = { it.userId }) { request ->
                    JoinRequestCard(request, enabled = !state.working, actions = actions)
                }
            }
        }
    }
}

@Composable
private fun LinkSection(state: GroupInviteUiState, actions: GroupInviteActions, onShare: (String) -> Unit, onCopy: (String) -> Unit) {
    val colors = AetherTheme.colors
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val link = state.link
        val qr = state.qr
        if (link != null && qr != null) {
            BrandedQrCode(
                matrix = qr,
                color = colors.accent,
                description = stringResource(R.string.groups_invite_qr_description, state.groupName),
                modifier = Modifier.testTag(InviteTags.QR),
            ) {
                state.avatar?.let { avatar ->
                    Box(Modifier, contentAlignment = Alignment.Center) { GroupAvatar(avatar, size = 44.dp) }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                link,
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp).testTag(InviteTags.LINK),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(if (state.joinApproval) R.string.groups_invite_hint_approval else R.string.groups_invite_hint),
                style = AetherTheme.typography.caption,
                color = colors.inkTertiary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp),
            )
            Spacer(Modifier.height(16.dp))
            GroupsCard {
                GroupsRow(stringResource(R.string.groups_invite_share), icon = Icons.Rounded.Share, onClick = { onShare(link) })
                GroupsRow(stringResource(R.string.groups_invite_copy), icon = Icons.Rounded.ContentCopy, onClick = { onCopy(link) })
                if (state.isAdmin) {
                    GroupsRow(
                        stringResource(R.string.groups_invite_reset),
                        icon = Icons.Rounded.Refresh,
                        onClick = actions::onResetLink,
                        modifier = Modifier.testTag(InviteTags.RESET),
                    )
                    GroupsRow(
                        stringResource(R.string.groups_invite_revoke),
                        icon = Icons.Rounded.LinkOff,
                        destructive = true,
                        onClick = actions::onRevokeLink,
                        modifier = Modifier.testTag(InviteTags.REVOKE),
                    )
                }
            }
        } else {
            Text(stringResource(R.string.groups_invite_none), style = AetherTheme.typography.title, color = colors.ink)
            Spacer(Modifier.height(16.dp))
            if (state.isAdmin) {
                PrimaryPillButton(
                    stringResource(R.string.groups_invite_create),
                    onClick = actions::onResetLink,
                    busy = state.working,
                    modifier = Modifier.testTag(InviteTags.CREATE),
                )
            } else {
                Text(
                    stringResource(R.string.groups_invite_admin_only),
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                )
            }
        }
    }
}

@Composable
private fun JoinRequestCard(request: JoinRequestUi, enabled: Boolean, actions: GroupInviteActions) {
    GroupsCard(Modifier.padding(vertical = 4.dp).testTag(InviteTags.request(request.userId))) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            AetherAvatar(AvatarUiModel(request.userId, request.name, request.avatarPath), size = 44.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(request.name, style = AetherTheme.typography.bodyEmphasis, color = AetherTheme.colors.ink)
                request.username?.let { Text("@$it", style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary) }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AetherSecondaryCeramicButton(
                text = stringResource(R.string.groups_decline),
                onClick = { actions.onDecline(request.userId) },
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
            AetherCrystalButton(
                text = stringResource(R.string.groups_approve),
                onClick = { actions.onApprove(request.userId) },
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
        }
    }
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

private const val SKELETON_ROWS = 5
