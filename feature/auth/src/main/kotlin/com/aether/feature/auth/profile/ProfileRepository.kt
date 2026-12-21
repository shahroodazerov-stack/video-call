package com.aether.feature.auth.profile

import android.content.Context
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.database.dao.UserDao
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.media.profile.EncryptedBlobUploader
import com.aether.core.network.http.ApiException
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.AccountState
import com.aether.core.sync.account.HttpAccountApi
import com.aether.core.sync.profile.AvatarPointer
import com.aether.core.sync.profile.ProfileSharing
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.withContext

/** Editable first-run profile fields. */
data class ProfileDraft(
    val displayName: String,
    val username: String?,
    val about: String?,
    /** The existing photo was removed (and no new one chosen). */
    val removeAvatar: Boolean = false,
)

/** The account's current profile (self row of the encrypted database). */
data class SelfProfile(val displayName: String, val username: String?, val about: String?, val avatarPath: String?)

class UsernameTakenException : IOException("username already taken")

class InvalidUsernameException : IOException("username rejected by the server")

/** Profile persistence for the setup screen (faked in tests). */
interface ProfileRepository {
    suspend fun current(): SelfProfile?

    /** True when [username] (normalized) is unclaimed or already this account's. Throws [IOException] when offline. */
    suspend fun isUsernameAvailable(username: String): Boolean

    /**
     * Saves [draft]; when [avatar] is set it is end-to-end encrypted, uploaded through `:core:media`, and kept locally.
     * Throws [UsernameTakenException]/[InvalidUsernameException] for a rejected handle, [IOException] when offline.
     */
    suspend fun save(draft: ProfileDraft, avatar: RenderedAvatar?)
}

/**
 * Server first for what must be unique or shared (the @username claim, the encrypted avatar blob), then one local
 * write of the self row that the UI observes. The avatar's media key is kept in the hardware-sealed blob store; it is
 * shared with contacts only inside end-to-end encrypted profile payloads.
 */
class AccountProfileRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accounts: AccountManager,
    private val api: HttpAccountApi,
    private val users: UserDao,
    private val uploader: EncryptedBlobUploader,
    private val sharing: ProfileSharing,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) : ProfileRepository {
    override suspend fun current(): SelfProfile? = withContext(dispatchers.io) {
        val registered = accounts.state.value as? AccountState.Registered ?: return@withContext null
        val row = users.get(registered.userId.toString())
        SelfProfile(row?.displayName ?: registered.displayName.orEmpty(), row?.username, row?.about, row?.avatarLocalPath)
    }

    override suspend fun isUsernameAvailable(username: String): Boolean = withContext(dispatchers.io) {
        val owner = api.lookupUsername(username) ?: return@withContext true
        val registered = accounts.state.value as? AccountState.Registered
        registered != null && owner == registered.userId.toString()
    }

    override suspend fun save(draft: ProfileDraft, avatar: RenderedAvatar?) {
        val registered = accounts.state.value as? AccountState.Registered ?: throw IOException("not registered")
        val selfId = registered.userId.toString()
        val previous = withContext(dispatchers.io) { users.get(selfId) }
        val username = claim(draft.username, previous?.username)
        var avatarFile: File? = null
        var avatarRemoteId: String? = null
        if (avatar != null) {
            val uploaded = uploader.upload(avatar.webp)
            try {
                sharing.setAvatar(AvatarPointer(uploaded.mediaId, uploaded.mediaKey, uploaded.plaintextSha256))
            } finally {
                uploaded.mediaKey.wipe()
            }
            avatarRemoteId = uploaded.mediaId
            avatarFile = writeAvatar(avatar.webp)
        }
        val removing = avatar == null && draft.removeAvatar
        if (removing) sharing.setAvatar(null)
        accounts.updateDisplayName(draft.displayName)
        withContext(dispatchers.io) {
            val row = users.get(selfId) ?: throw IOException("self profile row missing")
            users.upsert(
                row.copy(
                    username = username,
                    about = draft.about?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_ABOUT),
                    avatarLocalPath = if (removing) null else avatarFile?.absolutePath ?: row.avatarLocalPath,
                    avatarThumbHash = if (removing) null else avatar?.thumbHash?.toImmutableBytes() ?: row.avatarThumbHash,
                    avatarRemoteId = if (removing) null else avatarRemoteId ?: row.avatarRemoteId,
                    updatedAt = Instant.ofEpochMilli(clock.nowMillis()),
                    // A new version: ProfileSharing sends the card to every contact (and our other devices).
                    profileVersion = maxOf(clock.nowMillis(), row.profileVersion + 1),
                ),
            )
            val stale = previous?.avatarLocalPath
            if ((avatarFile != null || removing) && stale != null && stale != avatarFile?.absolutePath) File(stale).delete()
        }
    }

    private suspend fun claim(requested: String?, current: String?): String? {
        val wanted = requested?.takeIf { it.isNotBlank() }?.let { UsernameRules.normalize(it) ?: throw InvalidUsernameException() }
        if (wanted == current) return current
        return withContext(dispatchers.io) {
            try {
                if (wanted == null) {
                    api.releaseUsername()
                    null
                } else {
                    api.claimUsername(wanted)
                }
            } catch (e: ApiException) {
                throw when (e.status) {
                    CONFLICT -> UsernameTakenException()
                    BAD_REQUEST -> InvalidUsernameException()
                    else -> e
                }
            }
        }
    }

    private suspend fun writeAvatar(bytes: ByteArray): File = withContext(dispatchers.io) {
        val dir = File(context.filesDir, AVATAR_DIR).apply { mkdirs() }
        File(dir, "self-${clock.nowMillis()}.webp").apply { writeBytes(bytes) }
    }

    private companion object {
        const val AVATAR_DIR = "avatars"
        const val MAX_ABOUT = 140
        const val CONFLICT = 409
        const val BAD_REQUEST = 400
    }
}
