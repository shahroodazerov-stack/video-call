package com.aether.core.sync.groups

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.crypto.primitives.Sha
import com.aether.core.database.entity.CommunityEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.OutboxKind
import com.aether.core.proto.WireIds
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.GroupEvent
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.groupEvent
import com.aether.core.sync.outbox.OutboxProcessor
import com.google.protobuf.ByteString
import java.io.File
import java.io.IOException
import kotlinx.coroutines.withContext

/** Wire mapping for group events (the `GroupEvent` proto travels inside end-to-end encrypted `Content`). */
object GroupEvents {
    fun roleToWire(role: GroupRole): GroupEvent.Role = when (role) {
        GroupRole.OWNER -> GroupEvent.Role.OWNER
        GroupRole.ADMIN -> GroupEvent.Role.ADMIN
        GroupRole.MODERATOR -> GroupEvent.Role.MODERATOR
        GroupRole.MEMBER -> GroupEvent.Role.MEMBER
        GroupRole.UNKNOWN -> GroupEvent.Role.ROLE_UNSPECIFIED
    }

    fun roleFromWire(role: GroupEvent.Role?): GroupRole = when (role) {
        GroupEvent.Role.OWNER -> GroupRole.OWNER
        GroupEvent.Role.ADMIN -> GroupRole.ADMIN
        GroupEvent.Role.MODERATOR -> GroupRole.MODERATOR
        GroupEvent.Role.MEMBER -> GroupRole.MEMBER
        else -> GroupRole.UNKNOWN
    }

    fun roleFromNumber(number: Int): GroupRole = roleFromWire(GroupEvent.Role.forNumber(number))

    /** Packs user ids (26-char ULIDs) into the compact 16-byte-per-id `members` field; non-ULID ids are skipped. */
    fun packUsers(userIds: Collection<String>): ByteString = WireIds.packIds(userIds.mapNotNull { Ulid.parseOrNull(it) })

    fun unpackUsers(packed: ByteString): List<String> =
        runCatching { WireIds.unpackIds(packed) }.getOrDefault(emptyList()).map { it.toString() }

    /**
     * Full state snapshot (type CREATED): sent to every member at creation and to each newly added/approved member,
     * so a device that joins later can build the group from a single event.
     */
    fun snapshot(
        group: GroupEntity,
        members: List<GroupMemberEntity>,
        actor: String,
        avatarJpeg: ByteArray?,
        atMillis: Long,
        community: CommunityEntity? = null,
    ): GroupEvent =
        groupEvent {
            groupId = group.id.toByteString()
            type = GroupEvent.Type.CREATED
            epoch = group.senderKeyEpoch.toInt()
            Ulid.parseOrNull(actor)?.let { this.actor = it.toByteString() }
            val listed = members.filter { Ulid.parseOrNull(it.userId) != null }
            this.members = packUsers(listed.map { it.userId })
            memberRoles += listed.map { roleToWire(it.role).number }
            title = group.name
            group.description?.let { description = it }
            permissions = group.permissions
            slowModeS = group.slowModeSeconds
            joinApproval = group.joinApprovalRequired
            group.communityId?.let { communityId = it.toByteString() }
            community?.let {
                communityTitle = it.name
                it.description?.let { text -> communityDescription = text }
            }
            announcement = group.isAnnouncement
            avatarJpeg?.let { encryptedMetadata = ByteString.copyFrom(it) }
            ts = atMillis
        }
}

/**
 * Queues group events through the durable outbox. Must be called inside the caller's database transaction so the local
 * effect and the outgoing event commit (or roll back) together.
 *
 * * [broadcast] — events for the current members: one Sender-Key ciphertext fanned out by the relay (Phase 110).
 * * [send] — pairwise envelopes: membership snapshots for newcomers (who cannot hold our chain yet), the notice to a
 *   removed member (who must never receive the rotated chain) and our own departure.
 */
class GroupEventSender(private val outbox: OutboxProcessor) {
    suspend fun send(groupId: Ulid, recipients: Collection<String>, event: GroupEvent): Boolean =
        enqueue(groupId, recipients, event, senderKey = false)

    suspend fun broadcast(groupId: Ulid, recipients: Collection<String>, event: GroupEvent): Boolean =
        enqueue(groupId, recipients, event, senderKey = true)

    /**
     * Pairwise event about a group whose chat does not exist locally (a join request through an invite link, or
     * declining to be added): the outbox row is not attached to any chat.
     */
    suspend fun sendWithoutChat(groupId: Ulid, recipients: Collection<String>, event: GroupEvent): Boolean =
        enqueue(groupId, recipients, event, senderKey = false, chatId = null)

    private suspend fun enqueue(
        groupId: Ulid,
        recipients: Collection<String>,
        event: GroupEvent,
        senderKey: Boolean,
        chatId: Ulid? = groupId,
    ): Boolean {
        val body = content { groupEvent = event }.toByteArray()
        val entry = outbox.newOperation(
            kind = OutboxKind.GROUP_EVENT,
            chatId = chatId,
            targetMessageId = null,
            recipients = recipients.distinct(),
            content = body,
            groupId = groupId,
            senderKeyDistribution = if (senderKey) groupId else null,
        )
        return outbox.enqueue(entry)
    }
}

/**
 * Group icons: a small square JPEG distributed inline (inside the E2EE `GroupEvent`), stored per group in app-private
 * storage. `GroupEntity.avatarRemoteId` holds `inline:<content hash>`, which names the file and busts image caches.
 */
class GroupAvatarStore(
    private val directory: File,
    private val dispatchers: AetherDispatchers,
) {
    /** Persists [jpeg] for [groupId]; returns the version to store in `avatar_remote_id`. */
    suspend fun write(groupId: Ulid, jpeg: ByteArray): String = withContext(dispatchers.io) {
        if (jpeg.size > GroupLimits.MAX_AVATAR_BYTES) throw GroupException.Invalid("avatar too large")
        val version = versionOf(jpeg)
        if (!directory.exists() && !directory.mkdirs()) throw IOException("cannot create avatar directory")
        val target = file(groupId, version)
        val temp = File(directory, "${target.name}.tmp")
        temp.writeBytes(jpeg)
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IOException("cannot store avatar")
        }
        directory.listFiles { f -> f.name.startsWith("$groupId-") && f.name != target.name }?.forEach { it.delete() }
        version
    }

    suspend fun read(groupId: Ulid, version: String?): ByteArray? = withContext(dispatchers.io) {
        pathFor(groupId, version)?.let(::File)?.takeIf { it.isFile }?.readBytes()
    }

    /** Absolute path of the icon for [version] (no disk access, safe on the main thread). */
    fun pathFor(groupId: Ulid, version: String?): String? {
        if (version == null || !version.startsWith(PREFIX)) return null
        return file(groupId, version).absolutePath
    }

    private fun file(groupId: Ulid, version: String) = File(directory, "$groupId-${version.removePrefix(PREFIX)}.jpg")

    companion object {
        const val PREFIX = "inline:"
        private const val HASH_CHARS = 16

        fun versionOf(jpeg: ByteArray): String =
            PREFIX + Sha.sha256(jpeg).joinToString("") { "%02x".format(it) }.take(HASH_CHARS)
    }
}
