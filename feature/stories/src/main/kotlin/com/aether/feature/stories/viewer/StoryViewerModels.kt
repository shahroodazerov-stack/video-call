package com.aether.feature.stories.viewer

import androidx.compose.runtime.Immutable
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.feature.stories.common.StoryCardStyle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

enum class SlideKind { TextCard, Image, Video }

/** Where one of our own stories is on its way to the audience. */
enum class PostState { Sent, Sending, Failed }

/** One story in the viewer. [imagePath] is the full media when available, else the micro-preview ([isPreview]). */
@Immutable
data class StorySlideUi(
    val id: String,
    val kind: SlideKind,
    val text: String?,
    val style: StoryCardStyle,
    val imagePath: String?,
    val isPreview: Boolean,
    val thumbHash: ThumbHashBytes?,
    val minutesAgo: Long,
    val durationMs: Long,
    val viewCount: Int,
    val post: PostState = PostState.Sent,
) {
    /** Text cards are ready at once; media once at least its preview is on disk. */
    val ready: Boolean get() = kind == SlideKind.TextCard || imagePath != null
}

@Immutable
data class StoryViewerRowUi(val userId: String, val name: String, val avatar: AvatarUiModel, val minutesAgo: Long, val reaction: String?)

@Immutable
data class StoryViewerUiState(
    val loading: Boolean = true,
    val authorId: String = "",
    val author: AvatarUiModel = AvatarUiModel(id = "", displayName = ""),
    val isOwn: Boolean = false,
    val slides: ImmutableList<StorySlideUi> = persistentListOf(),
    val index: Int = 0,
    /** Held by the user, or a sheet / the reply field is open. */
    val paused: Boolean = false,
    val replying: Boolean = false,
    val showingViewers: Boolean = false,
    val viewers: ImmutableList<StoryViewerRowUi> = persistentListOf(),
    val sentReaction: String? = null,
) {
    val current: StorySlideUi? get() = slides.getOrNull(index)
}

/** One-shot navigation requested by the viewer. */
sealed interface StoryViewerEvent {
    data object Close : StoryViewerEvent

    data class OpenChat(val chatId: String) : StoryViewerEvent
}

/** Callbacks of [StoryViewerScreen]; defaults keep previews and snapshot tests short. */
@Immutable
data class StoryViewerActions(
    val onNext: () -> Unit = {},
    val onPrevious: () -> Unit = {},
    val onHold: (Boolean) -> Unit = {},
    val onClose: () -> Unit = {},
    val onStartReply: () -> Unit = {},
    val onCancelReply: () -> Unit = {},
    val onSendReply: (String) -> Unit = {},
    val onReact: (String) -> Unit = {},
    val onShowViewers: (Boolean) -> Unit = {},
    val onDelete: () -> Unit = {},
    val onReport: () -> Unit = {},
)
