package com.aether.core.database.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.aether.core.database.entity.DeviceEntity
import com.aether.core.database.entity.UserEntity
import java.time.Instant
import kotlinx.coroutines.flow.Flow

@Dao
interface UserDao {
    @Upsert
    suspend fun upsert(user: UserEntity)

    @Upsert
    suspend fun upsertAll(users: List<UserEntity>)

    @Query("SELECT * FROM users WHERE id = :id")
    suspend fun get(id: String): UserEntity?

    @Query("SELECT * FROM users WHERE id = :id")
    fun observe(id: String): Flow<UserEntity?>

    @Query("SELECT * FROM users WHERE id IN (:ids)")
    suspend fun getAll(ids: List<String>): List<UserEntity>

    @Query("SELECT * FROM users WHERE is_self = 1 LIMIT 1")
    fun observeSelf(): Flow<UserEntity?>

    @Query("SELECT * FROM users WHERE is_contact = 1 AND is_blocked = 0 ORDER BY display_name COLLATE NOCASE")
    fun observeContacts(): Flow<List<UserEntity>>

    /** Contact picker / @mention autocomplete: prefix match on name or @username. */
    @Query(
        """
        SELECT * FROM users
        WHERE is_blocked = 0 AND (display_name LIKE :prefix || '%' ESCAPE '\' OR username LIKE :prefix || '%' ESCAPE '\')
        ORDER BY is_contact DESC, display_name COLLATE NOCASE LIMIT :limit
        """,
    )
    suspend fun searchByPrefix(prefix: String, limit: Int): List<UserEntity>

    @Query("SELECT * FROM users WHERE username = :username")
    suspend fun findByUsername(username: String): UserEntity?

    @Query("SELECT * FROM users WHERE is_blocked = 1 ORDER BY display_name COLLATE NOCASE")
    fun observeBlocked(): Flow<List<UserEntity>>

    @Query("UPDATE users SET is_blocked = :blocked, updated_at = :at WHERE id = :id")
    suspend fun setBlocked(id: String, blocked: Boolean, at: Instant): Int

    @Query("UPDATE users SET is_close_friend = :closeFriend, updated_at = :at WHERE id = :id")
    suspend fun setCloseFriend(id: String, closeFriend: Boolean, at: Instant): Int

    @Query("UPDATE users SET last_seen_at = :lastSeenAt WHERE id = :id AND (last_seen_at IS NULL OR last_seen_at < :lastSeenAt)")
    suspend fun updateLastSeen(id: String, lastSeenAt: Instant): Int

    /** Records a new identity key; verification is reset so the "Security code changed" banner appears. */
    @Query(
        """
        UPDATE users SET identity_key = :identityKey, identity_verified = 0, updated_at = :at
        WHERE id = :id AND (identity_key IS NULL OR identity_key != :identityKey)
        """,
    )
    suspend fun updateIdentityKey(id: String, identityKey: ByteArray, at: Instant): Int

    @Query("UPDATE users SET identity_verified = :verified, updated_at = :at WHERE id = :id")
    suspend fun setIdentityVerified(id: String, verified: Boolean, at: Instant): Int

    @Query("DELETE FROM users WHERE id = :id")
    suspend fun delete(id: String): Int

    /**
     * Peers of accepted 1:1 chats (not blocked, not ourselves) that have not been sent our profile at [version] yet,
     * most recently active first.
     */
    @Query(
        """
        SELECT u.id FROM users u JOIN chats c ON c.peer_user_id = u.id AND c.type = 1
        WHERE c.is_request = 0 AND u.is_blocked = 0 AND u.is_self = 0 AND u.profile_shared_version < :version
        ORDER BY c.last_message_at IS NULL, c.last_message_at DESC LIMIT :limit
        """,
    )
    suspend fun peersAwaitingProfile(version: Long, limit: Int): List<String>

    @Query("UPDATE users SET profile_shared_version = :version WHERE id IN (:ids)")
    suspend fun markProfileShared(ids: List<String>, version: Long): Int

    /** Changes whenever a peer starts waiting for our profile (a new accepted chat), so it can be sent to them. */
    @Query(
        """
        SELECT COUNT(*) FROM users u JOIN chats c ON c.peer_user_id = u.id AND c.type = 1
        WHERE c.is_request = 0 AND u.is_blocked = 0 AND u.is_self = 0 AND u.profile_shared_version < :version
        """,
    )
    fun observeAwaitingProfile(version: Long): Flow<Int>
}

@Dao
interface DeviceDao {
    @Upsert
    suspend fun upsert(device: DeviceEntity)

    @Upsert
    suspend fun upsertAll(devices: List<DeviceEntity>)

    @Query("SELECT * FROM devices WHERE user_id = :userId AND device_id = :deviceId")
    suspend fun get(userId: String, deviceId: Int): DeviceEntity?

    /** Linked Devices screen. */
    @Query("SELECT * FROM devices WHERE user_id = :userId ORDER BY is_current_device DESC, linked_at ASC")
    fun observeForUser(userId: String): Flow<List<DeviceEntity>>

    /** Fan-out targets: every non-revoked device of the user. */
    @Query("SELECT * FROM devices WHERE user_id = :userId AND revoked_at IS NULL")
    suspend fun activeDevices(userId: String): List<DeviceEntity>

    @Query("SELECT * FROM devices WHERE user_id IN (:userIds) AND revoked_at IS NULL")
    suspend fun activeDevicesOf(userIds: List<String>): List<DeviceEntity>

    @Query("UPDATE devices SET last_active_at = :at, last_location_hint = :locationHint WHERE user_id = :userId AND device_id = :deviceId")
    suspend fun markActive(userId: String, deviceId: Int, at: Instant, locationHint: String?): Int

    @Query("UPDATE devices SET revoked_at = :at WHERE user_id = :userId AND device_id = :deviceId AND revoked_at IS NULL")
    suspend fun revoke(userId: String, deviceId: Int, at: Instant): Int

    @Query("DELETE FROM devices WHERE user_id = :userId AND device_id = :deviceId")
    suspend fun delete(userId: String, deviceId: Int): Int
}
