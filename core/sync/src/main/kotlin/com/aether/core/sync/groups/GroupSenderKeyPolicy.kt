package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.model.MemberStatus
import com.aether.core.sync.fanout.SenderKeyPolicy

/**
 * Sender-Key rules for groups (Phase 110): the distribution id is the group id and its epoch is
 * `groups.sender_key_epoch`, which `GroupDao.applyMembershipChanges` bumps whenever an active member leaves.
 *
 * A chain is accepted from anyone who is not known to have left (a newly added member's SKDM may arrive before the
 * event announcing them); messages are accepted only from members we know to be active. A removed member can
 * therefore neither install a chain nor have messages accepted, even with a still-valid old chain. Distributions that
 * are not a known group (a group we are about to learn about from its snapshot) are left to the sender's pairwise
 * authentication.
 */
class GroupSenderKeyPolicy(private val groups: GroupDao) : SenderKeyPolicy {
    override suspend fun epoch(distribution: Ulid): Long = groups.get(distribution)?.senderKeyEpoch ?: 0L

    override suspend fun mayDistribute(sender: String, distribution: Ulid): Boolean {
        val status = groups.member(distribution, sender)?.status ?: return true
        return status == MemberStatus.ACTIVE || status == MemberStatus.INVITED || status == MemberStatus.PENDING_APPROVAL
    }

    override suspend fun mayReceive(sender: String, distribution: Ulid): Boolean {
        if (groups.get(distribution) == null) return true
        return groups.member(distribution, sender)?.status == MemberStatus.ACTIVE
    }

    override suspend fun writers(distribution: Ulid): Collection<String> = groups.activeMembers(distribution).map { it.userId }
}
