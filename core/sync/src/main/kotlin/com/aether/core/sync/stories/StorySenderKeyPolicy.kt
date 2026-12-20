package com.aether.core.sync.stories

import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.GroupDao
import com.aether.core.database.dao.UserDao
import com.aether.core.sync.fanout.SenderKeyPolicy

/**
 * Sender-Key rules once stories share the Phase 110 machinery with groups (Phase 161).
 *
 * * Known groups keep the group rules ([delegate]) untouched.
 * * Our own story distributions take their re-key epoch from [StoryDistributions] (it grows when an audience shrinks).
 * * Any other distribution is a peer's story audience: chains and messages are accepted only from users we have not
 *   blocked. Chains are keyed by (sender device, distribution), so one author can never write into another's.
 */
class StorySenderKeyPolicy(
    private val delegate: SenderKeyPolicy,
    private val distributions: StoryDistributions,
    private val groups: GroupDao,
    private val users: UserDao,
) : SenderKeyPolicy {
    override suspend fun epoch(distribution: Ulid): Long =
        if (distributions.owns(distribution)) distributions.epoch(distribution) else delegate.epoch(distribution)

    override suspend fun mayDistribute(sender: String, distribution: Ulid): Boolean =
        delegate.mayDistribute(sender, distribution) && (isGroup(distribution) || !blocked(sender))

    override suspend fun mayReceive(sender: String, distribution: Ulid): Boolean =
        delegate.mayReceive(sender, distribution) && (isGroup(distribution) || !blocked(sender))

    override suspend fun writers(distribution: Ulid): Collection<String> =
        if (isGroup(distribution)) delegate.writers(distribution) else emptyList()

    private suspend fun isGroup(distribution: Ulid) = groups.get(distribution) != null

    private suspend fun blocked(user: String) = users.get(user)?.isBlocked == true
}
