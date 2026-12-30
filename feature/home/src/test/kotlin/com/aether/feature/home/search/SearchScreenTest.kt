package com.aether.feature.home.search

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.font.FontWeight
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.testing.SearchSamples
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class SearchScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()

    private fun show(state: SearchUiState) =
        rule.setContent { AetherTheme { SearchScreen(state, SearchSamples.actions(log), autoFocus = false) } }

    @Test
    fun idleExplainsThatSearchIsLocalAndTypingIsForwarded() {
        show(SearchSamples.idle)
        rule.onNodeWithTag(SearchTestTags.IDLE).assertIsDisplayed()
        rule.onNodeWithTag(SearchTestTags.FIELD).performTextInput("tea")
        rule.onNodeWithContentDescription("بازگشت").performClick()
        assertEquals(listOf("query:tea", "back"), log)
    }

    @Test
    fun resultsAreGroupedAndMatchesAreHighlighted() {
        show(SearchSamples.results)
        rule.onNodeWithText("افراد").assertIsDisplayed()
        rule.onNodeWithText("گروه‌ها و درگاه‌ها").assertIsDisplayed()
        rule.onNodeWithText("پیام‌ها").assertIsDisplayed()
        rule.onNodeWithTag(SearchTestTags.snippet("m2"), useUnmergedTree = true)
            .assertTextEquals("Grace: …the difference engine is back from the workshop")
        rule.onNodeWithTag(SearchTestTags.snippet("m3"), useUnmergedTree = true).assertTextEquals("Linus: نگاره")

        val text = rule.onNodeWithTag(SearchTestTags.snippet("m1"), useUnmergedTree = true).fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single()
        val bold = text.spanStyles.filter { it.item.fontWeight == FontWeight.SemiBold }
        assertEquals(1, bold.size)
        assertEquals("engine", text.text.substring(bold.single().start, bold.single().end))
    }

    @Test
    fun tappingResultsOpensTheRightDestination() {
        show(SearchSamples.results)
        rule.onNodeWithTag(SearchTestTags.person("ada")).performClick()
        rule.onNodeWithTag(SearchTestTags.person("babbage")).performClick()
        rule.onNodeWithTag(SearchTestTags.chat("c-team")).performClick()
        rule.onNodeWithTag(SearchTestTags.message("m1")).performClick()
        assertEquals(listOf("person:ada:c-ada", "person:babbage:null", "chat:c-team:null", "chat:c-ada:m1"), log)
    }

    @Test
    fun chipsReflectAndToggleTheFilterAndScopeNamesTheChat() {
        show(SearchSamples.photos)
        rule.onNodeWithTag(SearchTestTags.chip(SearchFilter.Photos)).assertIsSelected()
        rule.onNodeWithTag(SearchTestTags.chip(SearchFilter.Links)).assertIsNotSelected().performClick()
        rule.onNodeWithContentDescription("جستجو در Engine room").assertIsDisplayed()
        assertEquals(listOf("filter:Links"), log)
    }

    @Test
    fun anEmptySearchSaysSo() {
        show(SearchSamples.empty)
        rule.onNodeWithTag(SearchTestTags.EMPTY).assertTextEquals("نتیجه‌ای برای «quaternion» یافت نشد")
        assertTrue(log.isEmpty())
    }
}
