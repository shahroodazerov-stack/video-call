package com.aether.feature.stories.creator

import com.aether.core.database.model.AudienceListType
import com.aether.core.database.model.StoryAudience
import com.aether.core.database.model.StoryMediaType
import com.aether.core.media.editor.EditorDocument
import com.aether.core.media.editor.EditorLayer
import com.aether.core.media.editor.NPoint
import com.aether.core.sync.stories.StoryRules
import com.aether.core.sync.stories.StoryStyle
import com.aether.feature.stories.R
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StoryCreatorViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val studio = FakeStoryStudio()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun test(block: suspend TestScope.(StoryCreatorViewModel) -> Unit) = runTest(dispatcher) {
        block(StoryCreatorViewModel(studio))
    }

    @Test
    fun `a text card posts its text with the chosen font and gradient`() = test { vm ->
        assertFalse(vm.state.value.canPost)
        vm.onText("  Golden hour at Belém  ")
        vm.onFont(StoryFont.Mono)
        vm.onGradient(StoryGradient.Pistachio)
        var done = false
        backgroundScope.launch { vm.posted.first().also { done = true } }

        vm.onPost()

        val draft = studio.posted.single()
        assertEquals(StoryMediaType.TEXT_CARD, draft.mediaType)
        assertEquals("Golden hour at Belém", draft.text)
        assertEquals(StoryAudience.ALL_CONTACTS, draft.audience)
        val style = StoryStyle.decode(draft.styleSpec)
        assertEquals(StoryFont.Mono.key, style?.font)
        assertEquals(StoryGradient.Pistachio.stops.map { it.toInt() }, style?.gradient)
        assertTrue(done)
    }

    @Test
    fun `text is capped at the story limit`() = test { vm ->
        vm.onText("x".repeat(StoryRules.MAX_TEXT_LENGTH + 50))
        assertEquals(StoryRules.MAX_TEXT_LENGTH, vm.state.value.text.length)
    }

    @Test
    fun `a photo with overlays is flattened, transcoded and posted with its caption`() = test { vm ->
        vm.onPhotoChosen("content://media/picker/7")
        assertEquals(CreatorMode.Photo, vm.state.value.mode)
        val doodle = EditorDocument().withLayer(EditorLayer.Text("Lisboa", NPoint(0.5f, 0.5f), 0xFFFFFFFF))

        vm.onEdited(doodle)
        assertEquals("file:///edits/1.jpg", vm.state.value.photo?.displayUri)
        assertEquals("content://media/picker/7" to doodle, studio.rendered.single())

        vm.onText("Sunset")
        vm.onPost()

        assertEquals(listOf("file:///edits/1.jpg"), studio.prepared)
        val draft = studio.posted.single()
        assertEquals(StoryMediaType.IMAGE, draft.mediaType)
        assertEquals("Sunset", draft.text)
        assertEquals(1920, draft.media?.height)
        assertEquals(listOf("file:///edits/1.jpg"), studio.discarded)
    }

    @Test
    fun `re-editing replaces the previous flattened file and an empty edit restores the original`() = test { vm ->
        vm.onPhotoChosen("content://p/1")
        val stamp = EditorDocument().withLayer(EditorLayer.Stamp("🔥", NPoint(0.2f, 0.2f)))
        vm.onEdited(stamp)
        vm.onEdited(stamp.copy(rotationQuarterTurns = 1))
        assertEquals(listOf("file:///edits/1.jpg"), studio.discarded)
        vm.onEdited(EditorDocument())
        assertEquals("content://p/1", vm.state.value.photo?.displayUri)
        assertEquals(listOf("file:///edits/1.jpg", "file:///edits/2.jpg"), studio.discarded)
        vm.onRemovePhoto()
        assertNull(vm.state.value.photo)
        assertFalse(vm.state.value.canPost)
    }

    @Test
    fun `render and post failures surface an error and keep the draft`() = test { vm ->
        vm.onPhotoChosen("content://p/2")
        studio.failRender = true
        vm.onEdited(EditorDocument().withLayer(EditorLayer.Stamp("✨", NPoint(0.5f, 0.5f))))
        assertEquals(R.string.studio_error_photo, vm.state.value.error)
        assertFalse(vm.state.value.preparing)
        vm.onDismissError()

        studio.failPost = true
        vm.onPost()
        assertEquals(R.string.studio_error_post, vm.state.value.error)
        assertFalse(vm.state.value.posting)
        assertEquals("content://p/2", vm.state.value.photo?.sourceUri)
    }

    @Test
    fun `list audiences need members and the list editor saves them`() = test { vm ->
        studio.people.value = listOf(studio.contact("u1", "Amara"), studio.contact("u2", "Björn"))
        vm.onText("for my people")

        vm.onAudience(StoryAudience.CLOSE_FRIENDS)
        val editor = vm.state.value.editingList
        assertEquals(AudienceListType.CLOSE_FRIENDS, editor?.type)
        assertEquals(listOf("Amara", "Björn"), editor?.contacts?.map { it.avatar.displayName })
        assertFalse(vm.state.value.canPost, "an empty close-friends list reaches nobody")

        vm.onToggleMember("u2")
        vm.onToggleMember("u1")
        vm.onToggleMember("u1")
        vm.onSaveList()

        assertEquals(setOf("u2"), studio.lists.value[AudienceListType.CLOSE_FRIENDS])
        assertEquals(1, vm.state.value.closeFriendsCount)
        assertNull(vm.state.value.editingList)
        assertTrue(vm.state.value.canPost)
        vm.onPost()
        assertEquals(StoryAudience.CLOSE_FRIENDS, studio.posted.single().audience)
    }

    @Test
    fun `contacts except may stay empty and editing can be cancelled`() = test { vm ->
        vm.onText("hi")
        vm.onAudience(StoryAudience.CONTACTS_EXCEPT)
        assertNull(vm.state.value.editingList)
        assertTrue(vm.state.value.canPost)
        vm.onEditList(AudienceListType.EXCEPT)
        vm.onToggleMember("u9")
        vm.onCancelList()
        assertNull(studio.lists.value[AudienceListType.EXCEPT])
    }

    @Test
    fun `camera videos and a denied permission are explained`() = test { vm ->
        vm.onVideoRejected()
        assertEquals(R.string.studio_error_video, vm.state.value.error)
        vm.onCameraDenied()
        assertEquals(R.string.studio_error_camera, vm.state.value.error)
    }
}
