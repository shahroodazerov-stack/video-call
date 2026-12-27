package com.aether.core.sync.stories

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.dao.StoryDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.OutboxEntity
import com.aether.core.database.entity.StoryEntity
import com.aether.core.database.entity.StoryViewEntity
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.model.OutboxPriority
import com.aether.core.database.model.StoryAudience
import com.aether.core.database.model.StoryMediaType
import com.aether.core.database.model.TransferState
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.database.relation.StoryAuthorSummary
import com.aether.core.database.relation.StoryWithViews
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.WireIds.toUlidOrNull
import com.aether.core.proto.wire.MediaAttachment
import com.aether.core.proto.wire.StoryFrame
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.mediaAttachment
import com.aether.core.proto.wire.microPreviewRef
import com.aether.core.proto.wire.storyContent
import com.aether.core.proto.wire.storyFrame
import com.aether.core.proto.wire.storyView
import com.aether.core.sync.groups.ContentInterceptor
import com.aether.core.sync.groups.SelfUserId
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxProcessor
import com.google.protobuf.ByteString
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Phase 161 — ephemeral, end-to-end encrypted stories.
 *
 * **Outbound.** [post] stores the story locally first (offline-first: the author's ring shows it at once), then
 * [publish] uploads its media as AES-GCM ciphertext ([StoryMediaTransfer]) and, in one transaction with the row update,
 * queues a single `Content.story` for the resolved audience under that audience's Sender-Key distribution
 * ([StoryDistributions]). The outbox seals it **once** and the relay copies the ciphertext to every audience device;
 * SKDMs go pairwise only to devices that lack the current chain, and the chain rotates when the audience shrank. The
 * envelope carries `expires_at`, so the relay drops it after 24 hours. Interrupted publications resume via
 * [resumeUnpublished].
 *
 * **Inbound.** [applyInbound] (registered as a [ContentInterceptor]) accepts a story only when the frame's author is
 * the authenticated sender, the sender is a contact we have not blocked (or ourselves on another device), and the
 * story is still alive; a deletion frame removes it. View receipts (`Content.story_view`) from viewers are recorded
 * on our own stories; one from our own other device marks the story seen here too.
 *
 * **Expiry.** [sweep] removes expired rows and their media files; [StoryRuntime] runs it on the next expiry.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class StoryRepository(
    private val transaction: DatabaseTransactionRunner,
    private val stories: StoryDao,
    private val users: UserDao,
    private val outbox: OutboxProcessor,
    private val distributions: StoryDistributions,
    private val audiences: StoryAudienceResolver,
    private val transfer: StoryMediaTransfer,
    private val privacy: StoryViewPrivacy,
    private val files: StoryFiles,
    private val ulids: UlidGenerator,
    private val clock: Clock,
    private val self: SelfUserId,
    private val dispatchers: AetherDispatchers,
) {
    private val publishLock = Mutex()

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowMillis())

    // region Observation

    fun observeAuthors(): Flow<List<StoryAuthorSummary>> = stories.observeAuthors(now())

    fun observeStories(authorId: String): Flow<List<StoryWithViews>> = stories.observeByAuthor(authorId, now())

    fun observeAudience(type: AudienceListType): Flow<List<String>> = stories.observeAudience(type)

    suspend fun setAudience(type: AudienceListType, userIds: Collection<String>) = withContext(dispatchers.io) {
        require(type != AudienceListType.UNKNOWN) { "unknown audience list" }
        stories.setAudience(type, userIds, now())
    }

    suspend fun selfId(): String = self()

    // endregion
    // region Outbound

    /** Stores [draft] as our own story and starts publishing it; returns its id. Media files are copied. */
    suspend fun post(draft: StoryDraft): Ulid {
        val id = ulids.next()
        val created = now()
        val media = draft.media
        withContext(dispatchers.io) {
            if (media != null) {
                files.ensureRoot()
                media.file.copyTo(files.main(id.toString()), overwrite = true)
                media.previewFile?.copyTo(files.preview(id.toString()), overwrite = true)
            }
            stories.upsert(
                StoryEntity(
                    id = id,
                    authorUserId = self(),
                    isOutgoing = true,
                    mediaType = draft.mediaType,
                    body = draft.text?.trim()?.takeIf { it.isNotEmpty() },
                    styleSpec = draft.styleSpec,
                    mimeType = media?.mimeType,
                    width = media?.width,
                    height = media?.height,
                    durationMs = media?.durationMs,
                    thumbHash = media?.thumbHash?.toImmutableBytes(),
                    localPath = media?.let { files.main(id.toString()).path },
                    previewLocalPath = media?.previewFile?.let { files.preview(id.toString()).path },
                    sizeBytes = media?.let { files.main(id.toString()).length() },
                    transferState = TransferState.PENDING_UPLOAD,
                    audience = draft.audience,
                    createdAt = created,
                    expiresAt = created.plusMillis(StoryRules.TTL_MILLIS),
                ),
            )
        }
        publish(id)
        return id
    }

    /**
     * Uploads the story's media if needed and queues its fan-out. Returns `false` when it must be retried later (no
     * network for the upload); the row then stays `FAILED` and [resumeUnpublished] picks it up.
     */
    suspend fun publish(id: Ulid): Boolean = publishLock.withLock {
        val story = withContext(dispatchers.io) { stories.get(id) } ?: return@withLock false
        if (!story.isOutgoing || !story.expiresAt.isAfter(now())) return@withLock false
        if (story.transferState == TransferState.UPLOADED) return@withLock true
        val uploaded = try {
            uploadMedia(story)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "story media upload failed; will retry" }
            withContext(dispatchers.io) { stories.setTransferState(id, TransferState.FAILED) }
            return@withLock false
        }
        val selfId = self()
        val recipients = audiences.recipients(uploaded.audience, selfId)
        val distribution = distributions.distribution(uploaded.audience)
        if (distributions.recordAudience(distribution, recipients)) {
            SafeLogger.i(TAG) { "story audience shrank: rotating its sender key" }
        }
        val content = content {
            this.story = frameOf(uploaded, selfId)
            sentAt = clock.nowMillis()
        }
        val entry = outbox.newOperation(
            kind = OutboxKind.STORY,
            chatId = null,
            targetMessageId = null,
            recipients = recipients,
            content = content.toByteArray(),
            operationId = id,
            senderKeyDistribution = distribution,
            expiresAt = uploaded.expiresAt,
        )
        withContext(dispatchers.io) {
            transaction {
                // The author may have deleted the story while its media was uploading: never bring it back.
                if (stories.get(id) == null) return@transaction false
                stories.upsert(uploaded.copy(transferState = TransferState.UPLOADED))
                outbox.enqueue(entry)
                true
            }
        }
    }

    /**
     * Re-drives every own story whose upload or fan-out was interrupted (process death, no network); returns how many
     * still wait for a later attempt.
     */
    suspend fun resumeUnpublished(): Int {
        val pending = withContext(dispatchers.io) { stories.unpublished(now()) }
        return pending.count { !publish(it.id) }
    }

    /** Deletes one of our stories everywhere: locally at once, and for the audience through a deletion frame. */
    suspend fun delete(id: Ulid) {
        val story = withContext(dispatchers.io) { stories.get(id) } ?: return
        require(story.isOutgoing) { "only the author deletes a story" }
        val deletion = if (story.expiresAt.isAfter(now())) deletionOf(story) else null
        // Read the state and delete in one transaction, so a publication finishing right now cannot slip between.
        withContext(dispatchers.io) {
            transaction {
                val wasSent = stories.get(id)?.transferState == TransferState.UPLOADED
                stories.delete(id)
                if (wasSent && deletion != null) outbox.enqueue(deletion)
            }
            deleteFiles(story)
        }
    }

    private suspend fun deletionOf(story: StoryEntity): OutboxEntity {
        val selfId = self()
        val content = content {
            this.story = storyFrame {
                storyId = story.id.toByteString()
                author = Ulid.parse(selfId).toByteString()
                createdAt = story.createdAt.toEpochMilli()
                deleted = true
            }
            sentAt = clock.nowMillis()
        }
        return outbox.newOperation(
            kind = OutboxKind.STORY,
            chatId = null,
            targetMessageId = null,
            recipients = audiences.recipients(story.audience, selfId),
            content = content.toByteArray(),
            senderKeyDistribution = distributions.distribution(story.audience),
            expiresAt = story.expiresAt,
        )
    }

    private suspend fun uploadMedia(story: StoryEntity): StoryEntity {
        val path = story.localPath ?: return story
        if (story.remoteId != null) return story
        withContext(dispatchers.io) { stories.setTransferState(story.id, TransferState.UPLOADING) }
        val main = transfer.upload(File(path))
        val preview = story.previewLocalPath?.let { transfer.upload(File(it)) }
        return story.copy(
            remoteId = main.mediaId,
            mediaKey = main.mediaKey.toImmutableBytes(),
            sizeBytes = main.sizeBytes,
            sha256 = main.sha256?.toImmutableBytes(),
            previewRemoteId = preview?.mediaId,
            previewMediaKey = preview?.mediaKey?.toImmutableBytes(),
            previewSizeBytes = preview?.sizeBytes,
        )
    }

    private fun frameOf(story: StoryEntity, selfId: String): StoryFrame = storyFrame {
        storyId = story.id.toByteString()
        author = Ulid.parse(selfId).toByteString()
        createdAt = story.createdAt.toEpochMilli()
        ttlS = StoryRules.TTL_SECONDS
        audience = wireAudience(story.audience)
        story.thumbHash?.let { thumbHash = ByteString.copyFrom(it.toByteArray()) }
        mediaBytes = (story.sizeBytes ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        content = storyContent {
            story.body?.let { text = it }
            story.styleSpec?.let { styleSpec = it }
            story.styleSpec?.let(StoryStyle::backgroundOf)?.let { backgroundArgb = it }
            val remote = story.remoteId?.let(Ulid::parseOrNull)
            if (remote != null && story.mediaKey != null) {
                media = mediaAttachment {
                    mediaId = remote.toByteString()
                    kind = attachmentKind(story.mediaType)
                    story.mimeType?.let { mime = it }
                    size = story.sizeBytes ?: 0L
                    mediaKey = ByteString.copyFrom(story.mediaKey!!.toByteArray())
                    story.sha256?.let { sha256 = ByteString.copyFrom(it.toByteArray()) }
                    story.thumbHash?.let { thumbHash = ByteString.copyFrom(it.toByteArray()) }
                    width = story.width ?: 0
                    height = story.height ?: 0
                    durationMs = (story.durationMs ?: 0L).toInt()
                    val previewRemote = story.previewRemoteId?.let(Ulid::parseOrNull)
                    if (previewRemote != null && story.previewMediaKey != null) {
                        microPreview = microPreviewRef {
                            mediaId = previewRemote.toByteString()
                            size = (story.previewSizeBytes ?: 0L).toInt()
                            mediaKey = ByteString.copyFrom(story.previewMediaKey!!.toByteArray())
                        }
                    }
                }
            }
        }
    }

    // endregion
    // region Viewing

    /**
     * Marks a received story seen (first time only) and, if our read-receipt privacy rule allows it, sends the author a
     * view receipt. A [reaction] is always sent. Our other devices learn it through the self-sync copy.
     */
    suspend fun markViewed(id: Ulid, reaction: String? = null): Boolean {
        val story = withContext(dispatchers.io) { stories.get(id) } ?: return false
        if (story.isOutgoing) return false
        val at = now()
        val first = withContext(dispatchers.io) { stories.markSeen(id, at) } > 0
        if (!first && reaction == null) return false
        val author = Ulid.parseOrNull(story.authorUserId) ?: return first
        val isContact = withContext(dispatchers.io) { users.get(story.authorUserId)?.isContact == true }
        // A reaction is something the viewer chose to send, so it reaches the author even with view receipts off.
        val receipt = reaction != null || privacy.allowsViewReceiptTo(story.authorUserId, isContact)
        val content = content {
            storyView = storyView {
                storyId = id.toByteString()
                reaction?.let { reactionEmoji = it }
                viewedAt = at.toEpochMilli()
            }
            sentAt = clock.nowMillis()
        }
        // Without a receipt for the author, the view is still mirrored to our own devices (recipients = self only).
        val recipients = if (receipt) listOf(author.toString()) else emptyList()
        outbox.enqueue(
            outbox.newOperation(
                kind = OutboxKind.STORY_VIEW,
                chatId = null,
                targetMessageId = null,
                recipients = recipients,
                content = content.toByteArray(),
                priority = OutboxPriority.P2_RECEIPTS_AND_PRESENCE,
                expiresAt = story.expiresAt,
            ),
        )
        return first
    }

    /** How many own stories still wait to be published. */
    fun observeUnpublishedCount(): Flow<Int> = stories.observeUnpublishedCount(now())

    /** Who viewed one of our stories (newest first). */
    fun observeViews(id: Ulid): Flow<List<StoryViewEntity>> = stories.observeViews(id)

    // endregion
    // region Media download

    /**
     * Makes the micro-preview ([preview] = true) or the full media of a received story available locally and returns
     * its path; `null` when the story has no such object or the download failed (the caller retries later).
     */
    suspend fun fetchMedia(id: Ulid, preview: Boolean): String? {
        val story = withContext(dispatchers.io) { stories.get(id) } ?: return null
        val existing = if (preview) story.previewLocalPath else story.localPath
        if (existing != null && File(existing).isFile) return existing
        val pointer = pointerOf(story, preview) ?: return null
        val target = if (preview) files.preview(id.toString()) else files.main(id.toString())
        if (!preview) withContext(dispatchers.io) { stories.setTransferState(id, TransferState.DOWNLOADING) }
        return try {
            withContext(dispatchers.io) { files.ensureRoot() }
            transfer.download(pointer, target)
            withContext(dispatchers.io) {
                if (preview) {
                    stories.setPreviewPath(id, target.path)
                } else {
                    stories.setMedia(id, target.path, TransferState.DOWNLOADED)
                }
            }
            target.path
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "story media download failed" }
            withContext(dispatchers.io) {
                target.delete()
                if (!preview) stories.setTransferState(id, TransferState.REMOTE)
            }
            null
        }
    }

    /** Unseen received stories whose media is still remote, oldest first (the prefetch queue). */
    suspend fun prefetchCandidates(limit: Int): List<Ulid> =
        withContext(dispatchers.io) { stories.prefetchCandidates(now(), limit).map { it.id } }

    private fun pointerOf(story: StoryEntity, preview: Boolean): StoryMediaPointer? {
        val remote = (if (preview) story.previewRemoteId else story.remoteId) ?: return null
        val key = (if (preview) story.previewMediaKey else story.mediaKey) ?: return null
        val size = (if (preview) story.previewSizeBytes else story.sizeBytes) ?: return null
        return StoryMediaPointer(remote, key.toByteArray(), size, if (preview) null else story.sha256?.toByteArray())
    }

    // endregion
    // region Inbound

    /** Applies `Content.story` / `Content.story_view` (inside the sync batch transaction); `null` = not a story item. */
    suspend fun applyInbound(item: Opened.Decrypted, receivedAt: Instant): Boolean? = when {
        item.content.hasStory() -> applyFrame(item, item.content.story, receivedAt)
        item.content.hasStoryView() -> applyView(item, receivedAt)
        else -> null
    }

    private suspend fun applyFrame(item: Opened.Decrypted, frame: StoryFrame, receivedAt: Instant): Boolean {
        val id = frame.storyId.ulidOrNull()
        val author = frame.author.ulidOrNull()?.toString()
        if (id == null || author == null || !mayPost(author, item.senderUser)) return false
        return if (frame.deleted) applyDeletion(id, author) else insertFrame(id, author, frame, receivedAt)
    }

    /** The frame's author must be the authenticated sender: ourselves, or a contact we have not blocked. */
    private suspend fun mayPost(author: String, sender: String): Boolean {
        if (author != sender) return false.also { SafeLogger.w(TAG) { "story author does not match its sender" } }
        if (author == self()) return true
        val user = users.get(author)
        return user != null && !user.isBlocked && user.isContact
    }

    private suspend fun applyDeletion(id: Ulid, author: String): Boolean {
        val existing = stories.get(id)
        if (existing == null || existing.authorUserId != author) return false
        stories.delete(id)
        deleteFiles(existing)
        return true
    }

    private suspend fun insertFrame(id: Ulid, author: String, frame: StoryFrame, receivedAt: Instant): Boolean {
        val fromSelf = author == self()
        if (stories.get(id) != null) return false
        val created = Instant.ofEpochMilli(frame.createdAt.coerceAtMost(receivedAt.toEpochMilli() + StoryRules.MAX_CLOCK_SKEW_MILLIS))
        val ttl = frame.ttlS.toLong().coerceIn(1L, StoryRules.TTL_SECONDS.toLong())
        val expires = created.plusSeconds(ttl)
        if (!expires.isAfter(receivedAt)) return false
        val body = frame.content
        val media = body.media.takeIf { body.hasMedia() && !it.mediaId.isEmpty }
        val text = body.text.take(StoryRules.MAX_TEXT_LENGTH).takeIf { it.isNotBlank() }
        if (media == null && text == null) return false
        stories.upsert(
            StoryEntity(
                id = id,
                authorUserId = author,
                isOutgoing = fromSelf,
                mediaType = media?.let { mediaTypeOf(it.kind) } ?: StoryMediaType.TEXT_CARD,
                body = text,
                styleSpec = body.styleSpec.takeIf { it.isNotEmpty() },
                mimeType = media?.mime?.takeIf { it.isNotEmpty() },
                width = media?.width?.takeIf { it > 0 },
                height = media?.height?.takeIf { it > 0 },
                durationMs = media?.durationMs?.takeIf { it > 0 }?.toLong(),
                thumbHash = (media?.thumbHash ?: frame.thumbHash).takeIf { !it.isEmpty }?.toByteArray()?.toImmutableBytes(),
                remoteId = media?.mediaId?.ulidOrNull()?.toString(),
                mediaKey = media?.mediaKey?.takeIf { !it.isEmpty }?.toByteArray()?.toImmutableBytes(),
                sizeBytes = media?.size?.takeIf { it > 0 },
                sha256 = media?.sha256?.takeIf { !it.isEmpty }?.toByteArray()?.toImmutableBytes(),
                previewRemoteId = media?.takeIf { it.hasMicroPreview() }?.microPreview?.mediaId?.ulidOrNull()?.toString(),
                previewMediaKey = media?.takeIf { it.hasMicroPreview() }?.microPreview?.mediaKey
                    ?.takeIf { !it.isEmpty }?.toByteArray()?.toImmutableBytes(),
                previewSizeBytes = media?.takeIf { it.hasMicroPreview() }?.microPreview?.size?.takeIf { it > 0 }?.toLong(),
                transferState = when {
                    media != null -> TransferState.REMOTE
                    fromSelf -> TransferState.UPLOADED
                    else -> TransferState.DOWNLOADED
                },
                audience = localAudience(frame.audience),
                createdAt = created,
                expiresAt = expires,
            ),
        )
        return true
    }

    private suspend fun applyView(item: Opened.Decrypted, receivedAt: Instant): Boolean {
        val view = item.content.storyView
        val id = view.storyId.ulidOrNull() ?: return false
        val story = stories.get(id) ?: return false
        val at = view.viewedAt.takeIf { it > 0 }?.let { Instant.ofEpochMilli(minOf(it, receivedAt.toEpochMilli())) } ?: receivedAt
        if (item.senderUser == self()) {
            // Our other device viewed it: mirror the seen state (never counts as a viewer of our own story).
            return !story.isOutgoing && stories.markSeen(id, at) > 0
        }
        if (!story.isOutgoing) return false
        val reaction = view.reactionEmoji.takeIf { it.isNotEmpty() }?.take(MAX_REACTION_LENGTH)
        stories.recordView(StoryViewEntity(id, item.senderUser, at, reaction))
        return true
    }

    // endregion
    // region Expiry

    /** Removes expired stories and their media; returns how many files were deleted. */
    suspend fun sweep(): Int = withContext(dispatchers.io) {
        stories.purgeExpired(now()).count { File(it).delete() }
    }

    /** When the next story expires (`null` = none stored). */
    suspend fun nextExpiry(): Instant? = withContext(dispatchers.io) { stories.nextExpiry() }

    private fun deleteFiles(story: StoryEntity) {
        listOfNotNull(story.localPath, story.previewLocalPath).forEach { File(it).delete() }
    }

    // endregion

    companion object {
        private const val TAG = "Stories"
        private const val MAX_REACTION_LENGTH = 16

        private fun ByteString.ulidOrNull(): Ulid? = runCatching { toUlidOrNull() }.getOrNull()

        fun wireAudience(audience: StoryAudience): StoryFrame.Audience = when (audience) {
            StoryAudience.CLOSE_FRIENDS -> StoryFrame.Audience.CLOSE_FRIENDS
            StoryAudience.ONLY_SHARE_WITH -> StoryFrame.Audience.SELECTED
            StoryAudience.ALL_CONTACTS, StoryAudience.CONTACTS_EXCEPT, StoryAudience.UNKNOWN -> StoryFrame.Audience.CONTACTS
        }

        fun localAudience(audience: StoryFrame.Audience): StoryAudience = when (audience) {
            StoryFrame.Audience.CLOSE_FRIENDS -> StoryAudience.CLOSE_FRIENDS
            StoryFrame.Audience.SELECTED -> StoryAudience.ONLY_SHARE_WITH
            else -> StoryAudience.ALL_CONTACTS
        }

        private fun attachmentKind(type: StoryMediaType): MediaAttachment.Kind = when (type) {
            StoryMediaType.VIDEO -> MediaAttachment.Kind.VIDEO
            StoryMediaType.AUDIO -> MediaAttachment.Kind.AUDIO
            else -> MediaAttachment.Kind.IMAGE
        }

        private fun mediaTypeOf(kind: MediaAttachment.Kind): StoryMediaType = when (kind) {
            MediaAttachment.Kind.VIDEO, MediaAttachment.Kind.VIDEO_CIRCLE -> StoryMediaType.VIDEO
            MediaAttachment.Kind.AUDIO, MediaAttachment.Kind.VOICE_NOTE -> StoryMediaType.AUDIO
            else -> StoryMediaType.IMAGE
        }
    }
}

/** Routes story posts, deletions and view receipts to [StoryRepository] instead of the chat timeline. */
class StoryInterceptor(private val repository: StoryRepository) : ContentInterceptor {
    override suspend fun intercept(item: Opened.Decrypted, receivedAt: Instant): Boolean? = repository.applyInbound(item, receivedAt)
}
