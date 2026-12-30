package com.aether.feature.stories.creator

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.StoryAudience
import com.aether.feature.stories.R
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import com.aether.feature.stories.testing.StoriesUnderTest
import com.aether.feature.stories.testing.StorySamples
import kotlinx.collections.immutable.persistentSetOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class StoryCreatorScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val calls = mutableListOf<String>()

    private val actions = StoryCreatorActions(
        onClose = { calls += "close" },
        onMode = { calls += "mode:$it" },
        onText = { calls += "text:$it" },
        onFont = { calls += "font:${it.key}" },
        onGradient = { calls += "gradient:${it.name}" },
        onPickPhoto = { calls += "pick" },
        onTakePhoto = { calls += "camera" },
        onEditPhoto = { calls += "edit" },
        onRemovePhoto = { calls += "remove" },
        onChooseAudience = { calls += "audience:$it" },
        onAudience = { calls += "choose:${it.name}" },
        onEditList = { calls += "list:${it.name}" },
        onToggleMember = { calls += "toggle:$it" },
        onSaveList = { calls += "save" },
        onCancelList = { calls += "cancel" },
        onDismissError = { calls += "dismiss" },
        onPost = { calls += "post" },
    )

    private fun show(state: StoryCreatorUiState) = rule.setContent { StoriesUnderTest { StoryCreatorScreen(state, actions) } }

    @Test
    fun theTextCardOffersFontsGradientsAndPostsOnlyWithText() {
        show(StoryCreatorUiState())
        rule.onNodeWithTag(StoryCreatorTestTags.POST).assertIsNotEnabled()
        rule.onNodeWithTag(StoryCreatorTestTags.font(StoryFont.Modern)).assertIsSelected()
        rule.onNodeWithTag(StoryCreatorTestTags.TEXT_FIELD).performTextInput("Hi")
        rule.onNodeWithTag(StoryCreatorTestTags.font(StoryFont.Serif)).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.gradient(StoryGradient.Saffron)).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.mode(CreatorMode.Photo)).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.CLOSE).performClick()
        assertEquals(listOf("text:Hi", "font:serif", "gradient:Saffron", "mode:Photo", "close"), calls)
    }

    @Test
    fun aWrittenCardCanBeShared() {
        show(StoryCreatorUiState(text = "Hello"))
        rule.onNodeWithTag(StoryCreatorTestTags.POST).assertIsEnabled().performClick()
        assertEquals(listOf("post"), calls)
    }

    @Test
    fun photoModeOffersThePickerAndTheCamera() {
        show(StoryCreatorUiState(mode = CreatorMode.Photo))
        rule.onNodeWithTag(StoryCreatorTestTags.PICK_PHOTO).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.TAKE_PHOTO).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.POST).assertIsNotEnabled()
        assertEquals(listOf("pick", "camera"), calls)
    }

    @Test
    fun aChosenPhotoCanBeEditedCaptionedOrRemoved() {
        show(StoryCreatorUiState(mode = CreatorMode.Photo, photo = StudioPhotoUi("content://p/1", "content://p/1", edited = false)))
        rule.onNodeWithTag(StoryCreatorTestTags.EDIT_PHOTO).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.CAPTION_FIELD).performTextInput("Belém")
        rule.onNodeWithTag(StoryCreatorTestTags.REMOVE_PHOTO).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.POST).performClick()
        assertEquals(listOf("edit", "text:Belém", "remove", "post"), calls)
    }

    @Test
    fun theAudienceSheetListsEveryAudienceWithListCounts() {
        show(StoryCreatorUiState(text = "x", choosingAudience = true, audience = StoryAudience.CLOSE_FRIENDS, closeFriendsCount = 4))
        rule.onNodeWithTag(StoryCreatorTestTags.AUDIENCE_SHEET).assertIsDisplayed()
        rule.onNodeWithTag(StoryCreatorTestTags.audience(StoryAudience.CLOSE_FRIENDS)).assertIsSelected()
        rule.onNodeWithText("4 نفر").assertIsDisplayed()
        rule.onNodeWithTag(StoryCreatorTestTags.audience(StoryAudience.ONLY_SHARE_WITH)).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.editList(AudienceListType.EXCEPT)).performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.AUDIENCE_DONE).performClick()
        assertEquals(listOf("choose:ONLY_SHARE_WITH", "list:EXCEPT", "audience:false"), calls)
    }

    @Test
    fun theListEditorTogglesContactsAndSaves() {
        val editor = AudienceListEditorUi(
            AudienceListType.ONLY_SHARE_WITH,
            contacts = StorySamples.studioContacts(),
            selected = persistentSetOf(StorySamples.userId(1)),
        )
        show(StoryCreatorUiState(choosingAudience = true, editingList = editor))
        rule.onNodeWithTag(StoryCreatorTestTags.member(StorySamples.userId(1))).assertIsOn()
        rule.onNodeWithTag(StoryCreatorTestTags.member(StorySamples.userId(0))).assertIsOff().performClick()
        rule.onNodeWithTag(StoryCreatorTestTags.LIST_SAVE).performClick()
        assertEquals(listOf("toggle:${StorySamples.userId(0)}", "save"), calls)
    }

    @Test
    fun errorsAreShownAndDismissedAndBusyStatesBlockSharing() {
        show(StoryCreatorUiState(text = "x", posting = true, error = R.string.studio_error_post))
        rule.onNodeWithTag(StoryCreatorTestTags.BUSY).assertIsDisplayed()
        rule.onNodeWithTag(StoryCreatorTestTags.POST).assertIsNotEnabled()
        rule.onNodeWithTag(StoryCreatorTestTags.ERROR).performClick()
        assertEquals(listOf("dismiss"), calls)
    }
}
