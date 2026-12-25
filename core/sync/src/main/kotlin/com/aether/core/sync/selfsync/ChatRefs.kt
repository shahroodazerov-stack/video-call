package com.aether.core.sync.selfsync

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.model.ChatType
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.SelfSync

/**
 * Chat ids are minted per device (a 1:1 chat takes the id of whichever message created it there), so self-sync
 * addresses a chat by what all of the user's devices agree on: the peer of a 1:1, the group id, or Note to Self.
 */
class ChatRefs(private val chats: ChatDao, private val groups: GroupDao) {
    /**
     * The device-independent reference of [chat], or null for chats that cannot be addressed across devices. Vault
     * chats never leave this device: their state stays local like the vault itself.
     */
    suspend fun refOf(chat: ChatEntity): SelfSync.ChatRef? {
        if (chat.isLocked) return null
        val builder = SelfSync.ChatRef.newBuilder()
        when (chat.type) {
            ChatType.DIRECT -> {
                val peer = chat.peerUserId?.let(Ulid::parseOrNull) ?: return null
                builder.peerUser = peer.toByteString()
            }
            ChatType.NOTE_TO_SELF -> builder.noteToSelf = true
            ChatType.GROUP, ChatType.CHANNEL, ChatType.COMMUNITY_ANNOUNCEMENTS -> {
                // Inbound group traffic files a group's messages under a chat whose id is the group id.
                builder.groupId = (groups.getByChat(chat.id)?.id ?: chat.id).toByteString()
            }
            ChatType.BROADCAST, ChatType.UNKNOWN -> return null
        }
        return builder.build()
    }

    /** The local chat [ref] points at, or null if this device has not seen that chat yet or keeps it in its vault. */
    suspend fun resolve(ref: SelfSync.ChatRef): Ulid? {
        val chat = when (ref.refCase) {
            SelfSync.ChatRef.RefCase.PEER_USER -> ref.peerUser.ulidOrNull()?.let { chats.findDirectChat(it.toString()) }
            SelfSync.ChatRef.RefCase.GROUP_ID -> ref.groupId.ulidOrNull()?.let { id -> chats.get(groups.get(id)?.chatId ?: id) }
            SelfSync.ChatRef.RefCase.NOTE_TO_SELF -> if (ref.noteToSelf) chats.findNoteToSelf() else null
            SelfSync.ChatRef.RefCase.REF_NOT_SET, null -> null
        }
        return chat?.takeIf { !it.isLocked }?.id
    }

    private fun com.google.protobuf.ByteString.ulidOrNull(): Ulid? = runCatching { toUlidOrNull() }.getOrNull()
}
