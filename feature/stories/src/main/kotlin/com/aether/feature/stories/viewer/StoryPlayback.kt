package com.aether.feature.stories.viewer

import com.aether.core.database.entity.StoryViewEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.StoryMediaType
import com.aether.core.database.model.TransferState
import com.aether.core.database.relation.StoryWithViews
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.feature.stories.common.StoryCardStyle
import java.io.File
import java.time.Duration
import java.time.Instant

/** Pure playback rules of the viewer (unit-tested): where to start, where tap/finish leads, how long a slide shows. */
object StoryPlayback {
    const val PHOTO_MILLIS = 5_000L
    const val TEXT_MILLIS = 5_000L
    const val MAX_VIDEO_MILLIS = 30_000L

    sealed interface Step {
        data class Show(val index: Int) : Step

        /** Past the last story of this author: continue with [authorId], or close when `null`. */
        data class NextAuthor(val authorId: String?) : Step
    }

    /** The requested story if present, else the first unseen one, else the first. */
    fun startIndex(stories: List<StoryWithViews>, requestedId: String?): Int {
        requestedId?.let { id -> stories.indexOfFirst { it.story.id.toString() == id }.takeIf { it >= 0 }?.let { return it } }
        return stories.indexOfFirst { it.story.seenAt == null && !it.story.isOutgoing }.coerceAtLeast(0)
    }

    fun next(index: Int, count: Int, authorOrder: List<String>, currentAuthor: String): Step =
        if (index + 1 < count) {
            Step.Show(index + 1)
        } else {
            val position = authorOrder.indexOf(currentAuthor)
            Step.NextAuthor(if (position >= 0) authorOrder.getOrNull(position + 1) else null)
        }

    fun previous(index: Int): Step = Step.Show((index - 1).coerceAtLeast(0))

    fun durationOf(type: StoryMediaType, durationMs: Long?): Long = when (type) {
        StoryMediaType.VIDEO, StoryMediaType.AUDIO -> (durationMs ?: MAX_VIDEO_MILLIS).coerceIn(1_000L, MAX_VIDEO_MILLIS)
        StoryMediaType.TEXT_CARD -> TEXT_MILLIS
        else -> PHOTO_MILLIS
    }

    /** Maps a stored story to its slide; file existence is checked here, so call it off the main thread. */
    fun slide(item: StoryWithViews, now: Instant): StorySlideUi {
        val story = item.story
        val full = story.localPath?.takeIf { File(it).isFile }
        val preview = story.previewLocalPath?.takeIf { File(it).isFile }
        return StorySlideUi(
            id = story.id.toString(),
            kind = when (story.mediaType) {
                StoryMediaType.TEXT_CARD -> SlideKind.TextCard
                StoryMediaType.VIDEO -> SlideKind.Video
                else -> SlideKind.Image
            },
            text = story.body,
            style = StoryCardStyle.of(story.styleSpec),
            imagePath = full ?: preview,
            isPreview = full == null && preview != null,
            thumbHash = story.thumbHash?.toByteArray()?.let(::ThumbHashBytes),
            minutesAgo = Duration.between(story.createdAt, now).toMinutes().coerceAtLeast(0),
            durationMs = durationOf(story.mediaType, story.durationMs),
            viewCount = story.viewCount,
            post = postState(story.isOutgoing, story.transferState),
        )
    }

    fun postState(isOutgoing: Boolean, state: TransferState): PostState = when {
        !isOutgoing -> PostState.Sent
        state == TransferState.FAILED -> PostState.Failed
        state == TransferState.PENDING_UPLOAD || state == TransferState.UPLOADING -> PostState.Sending
        else -> PostState.Sent
    }

    /** The authors to continue with after [current]: muted ones are only played when opened directly. */
    fun authorOrder(authors: List<String>, muted: Set<String>, current: String): List<String> =
        authors.filter { it == current || it !in muted }

    fun viewer(view: StoryViewEntity, user: UserEntity?, now: Instant): StoryViewerRowUi {
        val name = user?.displayName?.takeIf { it.isNotBlank() } ?: user?.username?.let { "@$it" } ?: "?"
        return StoryViewerRowUi(
            userId = view.viewerUserId,
            name = name,
            avatar = avatarOf(view.viewerUserId, user),
            minutesAgo = Duration.between(view.viewedAt, now).toMinutes().coerceAtLeast(0),
            reaction = view.reactionEmoji,
        )
    }

    fun avatarOf(userId: String, user: UserEntity?): AvatarUiModel {
        val name = user?.displayName?.takeIf { it.isNotBlank() } ?: user?.username?.let { "@$it" } ?: "?"
        return AvatarUiModel(id = userId, displayName = name, imageUrl = user?.avatarLocalPath?.let { "file://$it" })
    }
}
