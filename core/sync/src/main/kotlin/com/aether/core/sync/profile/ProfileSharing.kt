package com.aether.core.sync.profile

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.crypto.util.ByteReader
import com.aether.core.crypto.util.ByteWriter
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.prefs.AudiencePolicy
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.MediaAttachment
import com.aether.core.proto.wire.ProfileCard
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.mediaAttachment
import com.aether.core.proto.wire.profileCard
import com.aether.core.sync.groups.ContentInterceptor
import com.aether.core.sync.groups.SelfUserId
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.core.sync.stories.StoryMediaPointer
import com.aether.core.sync.stories.StoryMediaTransfer
import com.google.protobuf.ByteString
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where our uploaded profile photo lives: id, media key and plaintext hash (the key never leaves the sealed store). */
/** Our uploaded photo; [uploadedAt] (epoch ms, 0 when unknown) tells when the server will expire it. */
class AvatarPointer(val mediaId: String, val mediaKey: ByteArray, val sha256: ByteArray, val uploadedAt: Long = 0) {
    override fun toString(): String = "AvatarPointer(key=[REDACTED])"
}

/**
 * End-to-end encrypted profiles. Our own name, about and photo travel as a [ProfileCard] inside the ordinary pairwise
 * encryption: to every accepted 1:1 contact whenever the profile changes, and once to each new contact; the server
 * never sees any of it. Our other devices receive the same card and mirror it.
 *
 * Received cards update the sender's row: their chosen name ([UserEntity.profileName]) becomes the shown name unless
 * the user named them in the address book, and their photo is downloaded and decrypted on the device.
 */
@OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ProfileSharing(
    private val transaction: DatabaseTransactionRunner,
    private val users: UserDao,
    private val outbox: OutboxProcessor,
    private val blobs: SecureBlobStore,
    private val transfer: StoryMediaTransfer,
    private val avatarDir: File,
    private val self: SelfUserId,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    /** The Privacy Center: who may see our photo ([PrivacySetting.ProfilePhoto]) and about ([PrivacySetting.Bio]). */
    private val privacy: Flow<PrivacyPreferences>,
) {
    /** Sends our profile to whoever is missing its current version; reacts to edits and to new contacts. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        launch { reshareOnAudienceChange() }
        shareWhenAwaited()
    }

    private suspend fun shareWhenAwaited() = users.observeSelf()
        .map { it?.profileVersion ?: 0L }
        .distinctUntilChanged()
        .flatMapLatest { version -> if (version == 0L) flowOf(0) else users.observeAwaitingProfile(version) }
        .filter { it > 0 }
        .debounce(DEBOUNCE_MILLIS)
        .onEach {
            try {
                shareNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "profile not shared" }
            }
        }
        .collect()

    /**
     * A change of who may see our photo or about is a new profile version, so everyone gets a card that matches the
     * new rules (one without the photo makes their copy go away). The last applied rules are kept, so a change made
     * while this was not running is caught at the next start.
     */
    private suspend fun reshareOnAudienceChange() = privacy
        .map { audienceKey(it) }
        .distinctUntilChanged()
        .collect { key ->
            try {
                withContext(dispatchers.io) {
                    val stored = blobs.read(AUDIENCE_BLOB)?.toString(Charsets.UTF_8)
                    if (stored != key) {
                        if (stored != null) bumpVersion()
                        blobs.write(AUDIENCE_BLOB, key.toByteArray(Charsets.UTF_8))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "profile audience change not applied" }
            }
        }

    private suspend fun bumpVersion() = transaction {
        val me = users.get(self()) ?: return@transaction
        if (me.profileVersion == 0L) return@transaction
        users.upsert(me.copy(profileVersion = maxOf(clock.nowMillis(), me.profileVersion + 1)))
    }

    /** Records the photo just uploaded for our profile ([pointer] null: no photo). */
    suspend fun setAvatar(pointer: AvatarPointer?) = withContext(dispatchers.io) {
        if (pointer == null) {
            blobs.delete(AVATAR_BLOB)
        } else {
            val uploadedAt = pointer.uploadedAt.takeIf { it > 0 } ?: clock.nowMillis()
            val sealed = ByteWriter().string(pointer.mediaId).bytes(pointer.mediaKey).bytes(pointer.sha256).long(uploadedAt)
                .toByteArray()
            try {
                blobs.write(AVATAR_BLOB, sealed)
            } finally {
                sealed.wipe()
            }
        }
    }

    /**
     * Fans our current profile out to the people who do not have it yet (bounded per pass); returns how many. Each
     * recipient gets the photo and about only if the Privacy Center lets them see it, so there is one card (and one
     * outbox operation) per combination.
     */
    suspend fun shareNow(): Int = withContext(dispatchers.io) {
        val selfId = self()
        val me = users.get(selfId) ?: return@withContext 0
        val version = me.profileVersion.takeIf { it > 0 } ?: return@withContext 0
        val peers = users.peersAwaitingProfile(version, BATCH)
        if (peers.isEmpty()) return@withContext 0
        val rules = privacy.first()
        val photoAudience = rules.audience(PrivacySetting.ProfilePhoto)
        val aboutAudience = rules.audience(PrivacySetting.Bio)
        val variants = peers.groupBy { peer ->
            AudiencePolicy.allows(photoAudience, peer.id, peer.isContact) to AudiencePolicy.allows(aboutAudience, peer.id, peer.isContact)
        }
        val pointer = if (variants.keys.any { it.first }) liveAvatar(me) else null
        val sentAt = clock.nowMillis()
        val entries = try {
            variants.map { (shown, recipients) ->
                val card = cardOf(me, pointer.takeIf { shown.first }, withAbout = shown.second)
                outbox.newOperation(
                    kind = OutboxKind.PROFILE,
                    chatId = null,
                    targetMessageId = null,
                    recipients = recipients.map { it.id },
                    content = content {
                        profile = card
                        this.sentAt = sentAt
                    }.toByteArray(),
                    priority = OutboxPriority.P2_RECEIPTS_AND_PRESENCE,
                )
            }
        } finally {
            pointer?.mediaKey?.wipe()
        }
        transaction {
            entries.forEach { outbox.enqueue(it) }
            users.markProfileShared(peers.map { it.id }, version)
        }
        SafeLogger.i(TAG) { "profile shared with ${peers.size} people" }
        peers.size
    }

    private fun cardOf(me: UserEntity, pointer: AvatarPointer?, withAbout: Boolean): ProfileCard = profileCard {
        displayName = me.displayName
        if (withAbout) me.about?.let { about = it }
        version = me.profileVersion
        val id = pointer?.mediaId?.let(Ulid::parseOrNull)
        if (pointer != null && id != null && me.avatarLocalPath != null) {
            avatar = mediaAttachment {
                mediaId = id.toByteString()
                kind = MediaAttachment.Kind.IMAGE
                mime = AVATAR_MIME
                mediaKey = ByteString.copyFrom(pointer.mediaKey)
                sha256 = ByteString.copyFrom(pointer.sha256)
                size = File(me.avatarLocalPath).length()
                me.avatarThumbHash?.let { thumbHash = ByteString.copyFrom(it.toByteArray()) }
            }
        }
    }

    /**
     * The photo pointer to send. The server deletes uploads after 30 days, so a contact made later would be handed a
     * photo that no longer exists: past [AVATAR_REFRESH_MILLIS] the local copy is uploaded again (same bytes, new key).
     * Contacts that already have the photo keep their downloaded copy; the profile version does not change.
     */
    private suspend fun liveAvatar(me: UserEntity): AvatarPointer? {
        val pointer = readAvatar() ?: return null
        if (clock.nowMillis() - pointer.uploadedAt < AVATAR_REFRESH_MILLIS) return pointer
        val local = me.avatarLocalPath?.let(::File)?.takeIf { withContext(dispatchers.io) { it.isFile } } ?: return pointer
        val fresh = try {
            transfer.upload(local)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "profile photo not refreshed" }
            return pointer
        }
        val sha = fresh.sha256 ?: return pointer.also { fresh.mediaKey.wipe() }
        pointer.mediaKey.wipe()
        val renewed = AvatarPointer(fresh.mediaId, fresh.mediaKey, sha, clock.nowMillis())
        setAvatar(renewed)
        return renewed
    }

    private suspend fun readAvatar(): AvatarPointer? {
        val sealed = blobs.read(AVATAR_BLOB) ?: return null
        return try {
            val reader = ByteReader(sealed)
            AvatarPointer(reader.string(), reader.bytes(), reader.bytes(), if (reader.remaining >= Long.SIZE_BYTES) reader.long() else 0L)
        } catch (expected: MalformedDataException) {
            null
        } finally {
            sealed.wipe()
        }
    }

    /** Applies a received card; null when [item] carries none (someone else's content). */
    suspend fun applyInbound(item: Opened.Decrypted): Boolean? {
        if (!item.content.hasProfile()) return null
        val card = item.content.profile
        val user = withContext(dispatchers.io) { users.get(item.senderUser) } ?: return false
        if (card.version <= user.profileVersion || user.isBlocked) return true
        val name = card.displayName.trim().take(MAX_NAME).ifEmpty { null }
        val about = card.about.trim().take(MAX_ABOUT).ifEmpty { null }
        val photo = if (card.hasAvatar()) photoOf(user, card.avatar) else NO_PHOTO
        val keepName = !user.isSelf && !followsProfile(user)
        val updated = user.copy(
            displayName = if (keepName || name == null) user.displayName else name,
            profileName = name,
            about = about,
            profileVersion = card.version.toLong(),
            avatarRemoteId = photo?.remoteId ?: user.avatarRemoteId,
            avatarLocalPath = photo?.path ?: user.avatarLocalPath,
            avatarThumbHash = photo?.let { it.thumbHash?.toImmutableBytes() } ?: user.avatarThumbHash,
            updatedAt = Instant.ofEpochMilli(clock.nowMillis()),
        ).let { if (photo === NO_PHOTO) it.copy(avatarRemoteId = null, avatarLocalPath = null, avatarThumbHash = null) else it }
        withContext(dispatchers.io) {
            users.upsert(updated)
            val stale = user.avatarLocalPath
            if (stale != null && stale != updated.avatarLocalPath && !user.isSelf) File(stale).delete()
        }
        return true
    }

    /** The shown name is not one the user gave them (address book): empty, their id or handle, or their last profile name. */
    private fun followsProfile(user: UserEntity): Boolean {
        val shown = user.displayName
        return shown.isBlank() || shown == user.id || shown == user.username?.let { "@$it" } || shown == user.profileName
    }

    private class Photo(val remoteId: String, val path: String, val thumbHash: ByteArray?)

    /** Downloads a new photo; the current one is kept when it is unchanged or cannot be fetched now. */
    private suspend fun photoOf(user: UserEntity, avatar: MediaAttachment): Photo? {
        val id = runCatching { avatar.mediaId.toUlidOrNull() }.getOrNull()?.toString() ?: return null
        if (id == user.avatarRemoteId && user.avatarLocalPath?.let { File(it).isFile } == true) return null
        if (avatar.size > MAX_AVATAR_BYTES) return null
        val target = File(avatarDir, "peer-${user.id}-$id.webp")
        val key = avatar.mediaKey.toByteArray()
        return try {
            withContext(dispatchers.io) { avatarDir.mkdirs() }
            transfer.download(StoryMediaPointer(id, key, avatar.size, avatar.sha256.toByteArray().takeIf { it.isNotEmpty() }), target)
            Photo(id, target.absolutePath, avatar.thumbHash.toByteArray().takeIf { it.isNotEmpty() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "profile photo not downloaded" }
            target.delete()
            null
        } finally {
            key.wipe()
        }
    }

    companion object {
        private const val TAG = "ProfileSharing"

        /** The photo and about audiences as text, to tell whether they changed since our profile was last shared. */
        internal fun audienceKey(rules: PrivacyPreferences): String =
            listOf(PrivacySetting.ProfilePhoto, PrivacySetting.Bio).joinToString(";") { setting ->
                val audience = rules.audience(setting)
                "${setting.name}=${audience.rule.name}:${audience.exceptions.sorted().joinToString(",")}"
            }
        const val AVATAR_BLOB = "profile.avatar.v1"
        private const val AUDIENCE_BLOB = "profile.audience.v1"
        private const val AVATAR_MIME = "image/webp"
        private const val DEBOUNCE_MILLIS = 2_000L
        private const val BATCH = 256
        private const val MAX_NAME = 64
        private const val MAX_ABOUT = 140
        private const val MAX_AVATAR_BYTES = 2L * 1024 * 1024

        /** Re-upload our photo this long after its upload, well before the server's 30-day media expiry. */
        const val AVATAR_REFRESH_MILLIS = 25L * 24 * 60 * 60 * 1000
        private val NO_PHOTO = Photo("", "", null)
    }
}

class ProfileInterceptor(private val sharing: ProfileSharing) : ContentInterceptor {
    override suspend fun intercept(item: Opened.Decrypted, receivedAt: Instant): Boolean? = sharing.applyInbound(item)
}
