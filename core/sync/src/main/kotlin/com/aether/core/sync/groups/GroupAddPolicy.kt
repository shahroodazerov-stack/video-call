package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.crypto.device.DeviceListCertificate
import com.aether.core.database.dao.DbMetaDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.DbMetaEntity
import com.aether.core.database.prefs.AudiencePolicy
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.sync.fanout.LocalDeviceAddress
import java.time.Instant

/**
 * Who may put this account in a group without asking ("Add me to groups" in Privacy). A group the user asked to join
 * through an invite is always welcome;
 * otherwise someone blocked never may. Only the primary device decides: linked devices hold neither the setting nor a
 * complete contact list, and follow the primary's departure.
 */
class GroupAddPolicy(
    private val users: UserDao,
    private val meta: DbMetaDao,
    private val preferences: suspend () -> PrivacyPreferences,
    private val address: LocalDeviceAddress,
) {
    suspend fun allows(groupId: Ulid, adder: String): Boolean {
        val self = address()
        if (adder == self.name || self.deviceId != DeviceListCertificate.PRIMARY_DEVICE_ID) return true
        if (meta.get(GroupInviteRepository.pendingKey(groupId)) != null) return true
        val user = users.get(adder)
        if (user?.isBlocked == true) return false
        return AudiencePolicy.allows(preferences(), PrivacySetting.GroupAdd, adder, user?.isContact == true)
    }

    /** Another device of this account asked to join [groupId]. */
    suspend fun requested(groupId: Ulid, at: Instant) =
        meta.put(DbMetaEntity(GroupInviteRepository.pendingKey(groupId), address().name, at))

    /** The request is used up: being added again later needs permission again. */
    suspend fun joined(groupId: Ulid) = meta.delete(GroupInviteRepository.pendingKey(groupId))
}
