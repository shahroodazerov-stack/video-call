package com.aether.core.sync.chat

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.entity.GroupPermissions
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus

/**
 * Who may change a chat's disappearing-message timer, the one rule both the local setter and the inbound
 * `DisappearingTimer` operation enforce: either side of a 1:1 chat; in a group an active owner, admin or moderator,
 * or any active member while the group allows members to edit its info (`EDIT_GROUP_INFO`).
 */
object DisappearingTimerPolicy {
    private val STAFF = setOf(GroupRole.OWNER, GroupRole.ADMIN, GroupRole.MODERATOR)

    /** A timer value the UI offers (`null` = off). */
    fun isValid(seconds: Long?): Boolean = seconds == null || seconds in MessageRules.DISAPPEARING_TIMERS

    suspend fun mayChange(chats: ChatDao, groups: GroupDao?, chatId: Ulid, userId: String): Boolean {
        val chat = chats.get(chatId) ?: return false
        return when (chat.type) {
            ChatType.DIRECT, ChatType.NOTE_TO_SELF -> true
            else -> {
                val group = groups?.getByChat(chatId) ?: return false
                val member = groups.member(group.id, userId) ?: return false
                member.status == MemberStatus.ACTIVE &&
                    (member.role in STAFF || GroupPermissions.has(group.permissions, GroupPermissions.EDIT_GROUP_INFO))
            }
        }
    }
}
