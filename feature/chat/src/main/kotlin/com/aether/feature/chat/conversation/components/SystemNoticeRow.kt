package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aether.feature.chat.R
import com.aether.feature.chat.model.GroupNoticeKind
import com.aether.feature.chat.model.GroupNoticeUi
import com.aether.feature.chat.model.MessageUiModel
import com.aether.feature.chat.model.NoticeRole
import com.aether.feature.chat.model.SecurityNoticeKind
import com.aether.feature.chat.model.SecurityNoticeUi
import com.aether.feature.chat.model.TimerNoticeUi
import com.aether.feature.chat.ui.ChatFormatters

/**
 * A centered timeline notice for a `SYSTEM` row, written in the reader's language from the row's event (the text is
 * never sent over the wire). Rows of an event this build does not know render nothing.
 */
@Composable
fun SystemNoticeRow(message: MessageUiModel, formatters: ChatFormatters, modifier: Modifier = Modifier) {
    val actor = if (message.isOutgoing) null else message.senderName ?: stringResource(R.string.chat_notice_someone)
    val text = message.timerNotice?.let { timerText(it, actor, formatters) }
        ?: message.groupNotice?.let { groupText(it, actor) }
        ?: message.securityNotice?.let { securityText(it, message.senderName ?: stringResource(R.string.chat_notice_someone)) }
        ?: message.takeIf { it.isPendingNotice }
            ?.let { stringResource(R.string.chat_notice_pending, it.senderName ?: stringResource(R.string.chat_notice_someone)) }
        ?: return
    Box(
        modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("system-notice"),
        contentAlignment = Alignment.Center,
    ) { DayChip(text) }
}

@Composable
private fun securityText(notice: SecurityNoticeUi, peer: String): String = stringResource(
    when (notice.kind) {
        SecurityNoticeKind.CHANGED ->
            if (notice.wasVerified) R.string.chat_notice_safety_number_verified else R.string.chat_notice_safety_number
        SecurityNoticeKind.VERIFIED -> R.string.chat_notice_marked_verified
        SecurityNoticeKind.UNVERIFIED -> R.string.chat_notice_marked_unverified
    },
    peer,
)

/** [actor] is `null` when the local user made the change. */
@Composable
private fun timerText(notice: TimerNoticeUi, actor: String?, formatters: ChatFormatters): String {
    val seconds = notice.seconds
    return when {
        seconds == null && actor == null -> stringResource(R.string.chat_notice_timer_off_self)
        seconds == null -> stringResource(R.string.chat_notice_timer_off, actor.orEmpty())
        actor == null -> stringResource(R.string.chat_notice_timer_set_self, formatters.timer(seconds))
        else -> stringResource(R.string.chat_notice_timer_set, actor, formatters.timer(seconds))
    }
}

@Composable
private fun groupText(notice: GroupNoticeUi, actor: String?): String {
    val you = stringResource(R.string.chat_notice_you_object)
    val targets = notice.targets.joinToString(", ") { if (it.isSelf) you else it.name }
    return when (notice.kind) {
        GroupNoticeKind.CREATED -> pickText(actor, R.string.chat_notice_created_self, R.string.chat_notice_created)
        GroupNoticeKind.ADDED -> pickText(actor, R.string.chat_notice_added_self, R.string.chat_notice_added, targets)
        GroupNoticeKind.REMOVED -> pickText(actor, R.string.chat_notice_removed_self, R.string.chat_notice_removed, targets)
        GroupNoticeKind.LEFT -> pickText(actor, R.string.chat_notice_left_self, R.string.chat_notice_left)
        GroupNoticeKind.ROLE_CHANGED -> pickText(
            actor,
            R.string.chat_notice_role_self,
            R.string.chat_notice_role,
            targets,
            roleLabel(notice.role),
        )
        GroupNoticeKind.RENAMED -> pickText(actor, R.string.chat_notice_renamed_self, R.string.chat_notice_renamed, notice.text.orEmpty())
        GroupNoticeKind.ICON_CHANGED -> pickText(actor, R.string.chat_notice_icon_self, R.string.chat_notice_icon)
        GroupNoticeKind.DESCRIPTION_CHANGED -> pickText(actor, R.string.chat_notice_description_self, R.string.chat_notice_description)
    }
}

/** The own-change string with [args], or the other-actor string with the actor first. */
@Composable
private fun pickText(actor: String?, own: Int, other: Int, vararg args: Any): String =
    if (actor == null) stringResource(own, *args) else stringResource(other, actor, *args)

@Composable
private fun roleLabel(role: NoticeRole?): String = stringResource(
    when (role) {
        NoticeRole.OWNER -> R.string.chat_notice_role_owner
        NoticeRole.ADMIN -> R.string.chat_notice_role_admin
        NoticeRole.MODERATOR -> R.string.chat_notice_role_moderator
        NoticeRole.MEMBER, null -> R.string.chat_notice_role_member
    },
)
