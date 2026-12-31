package com.aether.feature.calls.group

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.webrtc.audio.AudioRoute
import com.aether.core.webrtc.group.GroupCallPhase
import com.aether.core.webrtc.group.layout.GroupLayoutMode
import com.aether.feature.calls.testing.reduceMotion
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class GroupCallScreenUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Before
    fun calmMotion() = reduceMotion()

    private val events = mutableListOf<String>()
    private val actions = GroupCallActions(
        onToggleMic = { events += "mic" },
        onLeave = { events += "leave" },
        onMode = { events += "mode:$it" },
        onTogglePin = { events += "pin:$it" },
        onToggleSpatial = { events += "spatial" },
        onToggleHand = { events += "hand" },
        onReact = { events += "react:$it" },
        onPage = { events += "page:$it" },
        onSurfaceSize = { w, h, _ -> events += "size:${w > 0 && h > 0}" },
    )

    private fun openTools() = rule.onNodeWithTag(GroupCallTestTags.MORE).performClick()

    @Test
    fun gridTilesAreDrawnAndPinnable() {
        rule.setContent { AetherTheme { GroupCallScreen(SampleGroupModels.grid(), actions) } }
        rule.onNodeWithText("Design crew").assertIsDisplayed()
        rule.onNodeWithTag(GroupCallTestTags.tile("b")).assertIsDisplayed()
        rule.onNodeWithTag(GroupCallTestTags.tile("b")).performClick()
        assertTrue(events.contains("size:true"))
        assertEquals("pin:b", events.last())
    }

    @Test
    fun spatialToggleOnlyWithHeadphones() {
        rule.setContent { AetherTheme { GroupCallScreen(SampleGroupModels.grid(), actions) } }
        openTools()
        rule.onNodeWithTag(GroupCallTestTags.HAND).assertIsDisplayed()
        rule.onNodeWithTag(GroupCallTestTags.SPATIAL).assertDoesNotExist()
    }

    @Test
    fun spatialToggleIsShownOnHeadphones() {
        rule.setContent { AetherTheme { GroupCallScreen(SampleGroupModels.grid().copy(spatialAvailable = true), actions) } }
        openTools()
        rule.onNodeWithTag(GroupCallTestTags.SPATIAL).performClick()
        assertEquals("spatial", events.last())
    }

    @Test
    fun spotlightShowsTheFilmstripAndPresenter() {
        rule.setContent { AetherTheme { GroupCallScreen(SampleGroupModels.spotlight(), actions) } }
        rule.onNodeWithTag(GroupCallTestTags.FILMSTRIP).assertIsDisplayed()
        rule.onNodeWithText("Cleo در حال ارائه است").assertIsDisplayed()
        openTools()
        rule.onNodeWithTag(GroupCallTestTags.LAYOUT).performClick()
        assertEquals("mode:${GroupLayoutMode.GRID}", events.last())
    }

    @Test
    fun reactionsHandAndLeave() {
        rule.setContent { AetherTheme { GroupCallScreen(SampleGroupModels.grid(), actions) } }
        openTools()
        rule.onNodeWithTag(GroupCallTestTags.REACT).performClick()
        rule.onNodeWithTag(GroupCallTestTags.reaction("🎉")).performClick()
        openTools()
        rule.onNodeWithTag(GroupCallTestTags.HAND).performClick()
        rule.onNodeWithTag(GroupCallTestTags.LEAVE).performClick()
        assertEquals(listOf("react:🎉", "hand", "leave"), events.filterNot { it.startsWith("size") })
    }

    @Test
    fun pagerAppearsBeyondEightMembers() {
        rule.setContent { AetherTheme { GroupCallScreen(SampleGroupModels.grid().copy(pageCount = 2), actions) } }
        rule.onNodeWithText("برگه 1 از 2").assertIsDisplayed()
        rule.onNodeWithTag(GroupCallTestTags.NEXT_PAGE).performClick()
        assertEquals("page:1", events.last())
    }

    @Test
    fun connectingStatusIsShown() {
        val connecting = GroupCallUiModel(phase = GroupCallPhase.CONNECTING, tiles = persistentListOf())
        rule.setContent { AetherTheme { GroupCallScreen(connecting, actions) } }
        rule.onNodeWithText("در حال برقراری ارتباط…").assertIsDisplayed()
    }

    @Test
    fun speakerAndCameraFlipAreOffered() {
        val model = SampleGroupModels.grid().copy(
            cameraOn = true,
            audioRoute = AudioRoute.SPEAKER,
            audioRoutes = persistentListOf(AudioRoute.SPEAKER, AudioRoute.EARPIECE),
        )
        val devices = actions.copy(onSelectRoute = { events += "route:$it" }, onFlipCamera = { events += "flip" })
        rule.setContent { AetherTheme { GroupCallScreen(model, devices) } }
        rule.onNodeWithContentDescription("بلندگو").performClick()
        rule.onNodeWithContentDescription("چرخش دوربین").performClick()
        assertEquals(listOf("route:EARPIECE", "flip"), events.filterNot { it.startsWith("size") })
    }

    @Test
    fun pictureInPictureShowsOnlyThePeople() {
        rule.setContent { AetherTheme { GroupCallScreen(SampleGroupModels.grid(), actions, inPip = true) } }
        rule.onNodeWithTag(GroupCallTestTags.tile("b")).assertIsDisplayed()
        rule.onNodeWithTag(GroupCallTestTags.LEAVE).assertDoesNotExist()
    }
}
