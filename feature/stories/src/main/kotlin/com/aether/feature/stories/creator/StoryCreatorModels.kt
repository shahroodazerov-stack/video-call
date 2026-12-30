package com.aether.feature.stories.creator

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.StoryAudience
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.sync.stories.StoryRules
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf

enum class CreatorMode { Text, Photo }

/** The chosen photo: [displayUri] is what the studio shows (the flattened edit once overlays were added). */
@Immutable
data class StudioPhotoUi(val sourceUri: String, val displayUri: String, val edited: Boolean)

@Immutable
data class StudioContactUi(val userId: String, val avatar: AvatarUiModel)

/** The member list being edited for a list-based audience. */
@Immutable
data class AudienceListEditorUi(
    val type: AudienceListType,
    val contacts: ImmutableList<StudioContactUi> = persistentListOf(),
    val selected: ImmutableSet<String> = persistentSetOf(),
)

@Immutable
data class StoryCreatorUiState(
    val mode: CreatorMode = CreatorMode.Text,
    val text: String = "",
    val font: StoryFont = StoryFont.Modern,
    val gradient: StoryGradient = StoryGradient.Redbud,
    val photo: StudioPhotoUi? = null,
    val preparing: Boolean = false,
    val audience: StoryAudience = StoryAudience.ALL_CONTACTS,
    /** Saved member count per list-based audience. */
    val exceptCount: Int = 0,
    val closeFriendsCount: Int = 0,
    val onlyCount: Int = 0,
    val choosingAudience: Boolean = false,
    val editingList: AudienceListEditorUi? = null,
    val posting: Boolean = false,
    @StringRes val error: Int? = null,
) {
    fun countOf(audience: StoryAudience): Int? = when (audience) {
        StoryAudience.CONTACTS_EXCEPT -> exceptCount
        StoryAudience.CLOSE_FRIENDS -> closeFriendsCount
        StoryAudience.ONLY_SHARE_WITH -> onlyCount
        else -> null
    }

    /** A list-based audience with nobody on it would reach no one (except "contacts except…", where empty is fine). */
    private val audienceReachable: Boolean
        get() = when (audience) {
            StoryAudience.CLOSE_FRIENDS -> closeFriendsCount > 0
            StoryAudience.ONLY_SHARE_WITH -> onlyCount > 0
            else -> true
        }

    val canPost: Boolean
        get() = !posting && !preparing && audienceReachable && text.length <= StoryRules.MAX_TEXT_LENGTH &&
            when (mode) {
                CreatorMode.Text -> text.isNotBlank()
                CreatorMode.Photo -> photo != null
            }

    companion object {
        val Audiences: ImmutableList<StoryAudience> = persistentListOf(
            StoryAudience.ALL_CONTACTS,
            StoryAudience.CONTACTS_EXCEPT,
            StoryAudience.CLOSE_FRIENDS,
            StoryAudience.ONLY_SHARE_WITH,
        )

        fun listOf(audience: StoryAudience): AudienceListType? = when (audience) {
            StoryAudience.CONTACTS_EXCEPT -> AudienceListType.EXCEPT
            StoryAudience.CLOSE_FRIENDS -> AudienceListType.CLOSE_FRIENDS
            StoryAudience.ONLY_SHARE_WITH -> AudienceListType.ONLY_SHARE_WITH
            else -> null
        }
    }
}

/** Callbacks of [StoryCreatorScreen]; the route supplies the picker / camera / editor launchers. */
@Immutable
data class StoryCreatorActions(
    val onClose: () -> Unit = {},
    val onMode: (CreatorMode) -> Unit = {},
    val onText: (String) -> Unit = {},
    val onFont: (StoryFont) -> Unit = {},
    val onGradient: (StoryGradient) -> Unit = {},
    val onPickPhoto: () -> Unit = {},
    val onTakePhoto: () -> Unit = {},
    val onEditPhoto: () -> Unit = {},
    val onRemovePhoto: () -> Unit = {},
    val onChooseAudience: (Boolean) -> Unit = {},
    val onAudience: (StoryAudience) -> Unit = {},
    val onEditList: (AudienceListType) -> Unit = {},
    val onToggleMember: (String) -> Unit = {},
    val onSaveList: () -> Unit = {},
    val onCancelList: () -> Unit = {},
    val onDismissError: () -> Unit = {},
    val onPost: () -> Unit = {},
)
