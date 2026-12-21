package com.aether.feature.home.vault

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.ChatDao
import com.aether.core.database.dao.FolderDao
import com.aether.core.database.entity.ChatFolderMemberEntity
import com.aether.core.sync.crdt.HybridLogicalClock
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.withContext

/**
 * Moves chats in and out of an unlocked vault profile. A vault chat is locked (hidden from Home, search, share
 * targets, shortcuts and linked-device sync) and a member of that profile's hidden folder, so a decoy PIN never
 * shows the real profile's chats. Nothing here leaves the device.
 */
interface VaultChats {
    suspend fun moveIn(chatIds: Collection<String>, vaultFolder: String): Int

    suspend fun moveOut(chatId: String, vaultFolder: String): Boolean
}

class RoomVaultChats @Inject constructor(
    private val chats: ChatDao,
    private val folders: FolderDao,
    private val hlc: HybridLogicalClock,
    private val transaction: DatabaseTransactionRunner,
    private val dispatchers: AetherDispatchers,
) : VaultChats {
    override suspend fun moveIn(chatIds: Collection<String>, vaultFolder: String): Int {
        val folder = Ulid.parseOrNull(vaultFolder) ?: return 0
        val ids = chatIds.mapNotNull(Ulid::parseOrNull)
        return withContext(dispatchers.io) {
            transaction {
                ids.count { id ->
                    val stamp = hlc.now()
                    val locked = chats.setLocked(id, true, Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp)), stamp) > 0
                    if (locked) folders.setMembership(ChatFolderMemberEntity(folderId = folder, chatId = id))
                    locked
                }
            }
        }
    }

    override suspend fun moveOut(chatId: String, vaultFolder: String): Boolean {
        val folder = Ulid.parseOrNull(vaultFolder) ?: return false
        val id = Ulid.parseOrNull(chatId) ?: return false
        return withContext(dispatchers.io) {
            transaction {
                // Only a chat of this profile's folder can be taken out: a decoy session never touches real chats.
                if (folders.clearMembership(folder, id) == 0) {
                    false
                } else {
                    val stamp = hlc.now()
                    chats.setLocked(id, false, Instant.ofEpochMilli(HybridLogicalClock.physicalMillis(stamp)), stamp) > 0
                }
            }
        }
    }
}
