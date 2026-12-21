package com.aether.core.sync.discovery

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.discovery.DiscoveryOprf
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.UserEntity
import com.aether.core.network.http.ApiException
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.account.AccountStore
import com.aether.core.sync.account.HttpAccountApi
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/** A number from the device address book (already normalized to E.164) and the name the user saved it under. */
class AddressBookEntry(val e164: String, val displayName: String) {
    override fun toString(): String = "AddressBookEntry([REDACTED])"
}

/** Outcome of a discovery run: [checked] numbers, [found] of them on Aether. */
data class DiscoveryResult(val checked: Int, val found: Int)

sealed interface AddContactResult {
    data class Added(val userId: String) : AddContactResult
    data object NotFound : AddContactResult
    data object Self : AddContactResult
}

/**
 * Finds people on Aether (Phase 084) and records them as contacts in the encrypted database, which the UI observes:
 *  - address book: blinded OPRF queries in batches ([DiscoveryOprf]); only 16-bit buckets and blinded points leave
 *    the device, and matched numbers stay local (`users.phone_e164` inside SQLCipher);
 *  - `@username`: a directory lookup;
 *  - QR ([ContactLink]): the scanned account id, cross-checked against its username when the code carries one.
 */
@Singleton
class ContactDirectory @Inject constructor(
    private val discovery: DiscoveryApi,
    private val accounts: HttpAccountApi,
    private val account: AccountStore,
    private val users: UserDao,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) {
    suspend fun discover(entries: List<AddressBookEntry>): DiscoveryResult = withContext(dispatchers.io) {
        val unique = entries.distinctBy { it.e164 }
        var found = 0
        unique.chunked(DiscoveryApi.MAX_BATCH).forEach { batch ->
            val blinded = withContext(dispatchers.default) { batch.map { DiscoveryOprf.blind(it.e164) } }
            val reply = discovery.discover(blinded.map { DiscoveryQuery(it.bucket, it.point) })
            val byTag = reply.entries.associateBy { TagKey(it.tag) }
            val matches = withContext(dispatchers.default) {
                batch.indices.mapNotNull { i ->
                    val tag = try {
                        blinded[i].tag(reply.evaluated[i])
                    } catch (e: MalformedDataException) {
                        SafeLogger.w(TAG, e) { "discarding a malformed evaluation" }
                        return@mapNotNull null
                    }
                    byTag[TagKey(tag)]?.let { batch[i] to it.userId }
                }
            }
            matches.forEach { (entry, userId) -> saveContact(userId, displayName = entry.displayName, phone = entry.e164) }
            found += matches.size
        }
        SafeLogger.i(TAG) { "discovery checked ${unique.size}, found $found" }
        DiscoveryResult(checked = unique.size, found = found)
    }

    /** Adds the account holding [username] (normalized by the gateway). Throws [IOException] when offline. */
    suspend fun addByUsername(username: String): AddContactResult = withContext(dispatchers.io) {
        val name = username.trim().removePrefix("@").lowercase()
        val userId = try {
            accounts.lookupUsername(name)
        } catch (e: ApiException) {
            if (e.status == BAD_REQUEST) null else throw e
        } ?: return@withContext AddContactResult.NotFound
        add(userId, name)
    }

    /** Adds the account in a scanned [link]; a username in the code must still resolve to the same account. */
    suspend fun addByLink(link: ContactLink): AddContactResult = withContext(dispatchers.io) {
        val username = link.username
        if (username != null && accounts.lookupUsername(username) != link.userId) return@withContext AddContactResult.NotFound
        add(link.userId, username)
    }

    /** The QR payload for this account, or null before registration. */
    suspend fun selfLink(): ContactLink? = withContext(dispatchers.io) {
        val self = account.state.value as? AccountState.Registered ?: return@withContext null
        val id = self.userId.toString()
        ContactLink(id, users.get(id)?.username)
    }

    private suspend fun add(userId: String, username: String?): AddContactResult {
        val self = account.state.value as? AccountState.Registered
        if (self != null && self.userId.toString() == userId) return AddContactResult.Self
        saveContact(userId, displayName = username?.let { "@$it" }, username = username)
        return AddContactResult.Added(userId)
    }

    private suspend fun saveContact(userId: String, displayName: String?, phone: String? = null, username: String? = null) {
        val now = Instant.ofEpochMilli(clock.nowMillis())
        if (username != null) {
            users.findByUsername(username)?.takeIf { it.id != userId }?.let { users.upsert(it.copy(username = null, updatedAt = now)) }
        }
        val existing = users.get(userId)
        if (existing?.isSelf == true) return
        // A sender's placeholder row carries their id as its name; that is not a name to keep.
        val kept = existing?.displayName?.takeIf { it.isNotBlank() && it != userId }
        val name = when {
            phone != null && !displayName.isNullOrBlank() -> displayName
            kept != null -> kept
            else -> existing?.profileName?.takeIf { it.isNotBlank() } ?: displayName?.takeIf { it.isNotBlank() } ?: userId
        }
        val row = existing?.copy(
            displayName = name,
            phoneE164 = phone ?: existing.phoneE164,
            username = username ?: existing.username,
            isContact = true,
            updatedAt = now,
        ) ?: UserEntity(
            id = userId,
            username = username,
            displayName = name,
            phoneE164 = phone,
            isContact = true,
            createdAt = now,
            updatedAt = now,
        )
        users.upsert(row)
    }

    /** Byte-array map key. */
    private class TagKey(val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean = other is TagKey && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
    }

    private companion object {
        const val TAG = "ContactDirectory"
        const val BAD_REQUEST = 400
    }
}
