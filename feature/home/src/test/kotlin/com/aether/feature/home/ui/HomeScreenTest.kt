package com.aether.feature.home.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.model.HomeTab
import com.aether.feature.home.model.HomeUiState
import com.aether.feature.home.model.VaultUi
import com.aether.feature.home.testing.HomeSamples
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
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
class HomeScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()

    private fun show(state: HomeUiState) = rule.setContent { AetherTheme { HomeScreen(state, HomeSamples.actions(log)) } }

    private fun preview(id: String) = rule.onNodeWithTag(HomeTestTags.preview(id), useUnmergedTree = true)

    @Test
    fun secondLinesShowActivityDraftsAndSenders() {
        show(HomeSamples.populated)
        preview("c-ada").assertTextEquals("در حال نوشتن…")
        preview("c-design").assertTextEquals("Grace: نگاره · New palette")
        preview("c-grace").assertTextEquals("شما: Shipped it.")
        preview("c-linus").assertTextEquals("پیش‌نویس: Can we move the call to")
        rule.onNodeWithTag(HomeTestTags.LIST).performScrollToNode(hasTestTag(HomeTestTags.row("c-deleted")))
        preview("c-margaret").assertTextEquals("در حال ضبط صدا…")
        preview("c-deleted").assertTextEquals("پیام حذف شد")
    }

    @Test
    fun pinnedSectionBadgesAndRowsAreAccessible() {
        show(HomeSamples.populated)
        rule.onNodeWithTag(HomeTestTags.PINNED_HEADER).assertIsDisplayed()
        rule.onNodeWithTag(HomeTestTags.badge("c-ada"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("Ada Lovelace, در حال نوشتن…, 18:42, 3 خوانده‌نشده").assertIsDisplayed().performClick()
        assertEquals(listOf("chat:c-ada"), log)
    }

    @Test
    fun theNewMenuOpensStarredMessagesAndLinkedDevices() {
        show(HomeSamples.populated)
        rule.onNodeWithTag(HomeTestTags.ADD_CONTACT).performClick()
        rule.onNodeWithTag(HomeTestTags.STARRED).performClick()
        rule.onNodeWithTag(HomeTestTags.ADD_CONTACT).performClick()
        rule.onNodeWithTag(HomeTestTags.LINKED_DEVICES).performClick()
        assertEquals(listOf("starred", "linked"), log)
    }

    @Test
    fun topBarActionsAndStoriesNavigate() {
        show(HomeSamples.populated)
        rule.onNodeWithTag(HomeTestTags.SEARCH).performClick()
        rule.onNodeWithTag(HomeTestTags.ADD_CONTACT).performClick()
        rule.onNodeWithTag(HomeTestTags.NEW_CONTACT).performClick()
        rule.onNodeWithTag(HomeTestTags.ADD_CONTACT).performClick()
        rule.onNodeWithTag(HomeTestTags.NEW_GROUP).performClick()
        rule.onNodeWithTag(HomeTestTags.SETTINGS).performClick()
        rule.onNodeWithTag(HomeTestTags.CALLS).performClick()
        rule.onNodeWithTag(HomeTestTags.MY_STORY).performClick()
        rule.onNodeWithTag(HomeTestTags.story("u-ada")).performClick()
        rule.onNodeWithTag(HomeTestTags.STORIES).performScrollToNode(hasTestTag(HomeTestTags.ALL_STORIES))
        rule.onNodeWithTag(HomeTestTags.ALL_STORIES).performClick()
        rule.onNodeWithTag(HomeTestTags.LIST).performScrollToNode(hasTestTag(HomeTestTags.ARCHIVED))
        rule.onNodeWithTag(HomeTestTags.ARCHIVED).performClick()
        assertEquals(listOf("search", "add", "new-group", "settings", "calls", "my-story", "story:u-ada", "all-stories", "archived"), log)
    }

    @Test
    fun theTopBarCollapsesAsTheListScrolls() {
        val many = (1..20).map { HomeSamples.row("c-$it", "Person $it") }
        show(HomeSamples.populated.copy(chats = (HomeSamples.populated.chats + many).toImmutableList()))
        val expanded = rule.onNodeWithTag(HomeTestTags.TOP_BAR).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        rule.onNodeWithTag(HomeTestTags.LIST).performScrollToNode(hasTestTag(HomeTestTags.row("c-20")))
        val collapsed = rule.onNodeWithTag(HomeTestTags.TOP_BAR).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        assertTrue("expanded=$expanded collapsed=$collapsed", expanded - collapsed >= 40.dp)
    }

    @Test
    fun emptyHomeInvitesToFindPeople() {
        show(HomeSamples.empty)
        rule.onNodeWithTag(HomeTestTags.EMPTY).assertIsDisplayed()
    }

    private fun showWithEvents(state: HomeUiState) = rule.setContent {
        AetherTheme { HomeScreen(state, HomeSamples.actions(log), events = HomeSamples.events(log)) }
    }

    @Test
    fun filterPillsAreSelectableTabsAndFoldersCanBeEdited() {
        showWithEvents(HomeSamples.groupsTab)
        rule.onNodeWithTag(HomeTestTags.tab("groups")).assertIsSelected()
        rule.onNodeWithTag(HomeTestTags.tab("all")).assertIsNotSelected().performClick()
        rule.onNodeWithTag(HomeTestTags.tab("folder:f-work"))
            .assertTextEquals("💼 Work")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        rule.onNodeWithTag(HomeTestTags.tab("vault")).performScrollTo().performClick()
        rule.onNodeWithTag(HomeTestTags.NEW_FOLDER).performScrollTo().performClick()
        assertEquals(listOf("tab:all", "edit:f-work", "tab:vault", "new"), log)
        rule.onNodeWithTag(HomeTestTags.ARCHIVED).assertDoesNotExist()
        rule.onNodeWithTag(HomeTestTags.STORIES).assertDoesNotExist()
    }

    @Test
    fun anEmptyFolderSaysSo() {
        showWithEvents(HomeSamples.groupsTab.copy(chats = persistentListOf()))
        rule.onNodeWithTag(HomeTestTags.FOLDER_EMPTY).assertTextEquals("هنوز گفتگویی با این پوشه همخوانی ندارد.")
        rule.onNodeWithTag(HomeTestTags.EMPTY).assertDoesNotExist()
    }

    @Test
    fun theVaultGateTakesAPinAndExplainsRefusals() {
        showWithEvents(HomeSamples.vaultLocked)
        rule.onNodeWithTag(HomeTestTags.tab("vault")).assertIsSelected().assertIsDisplayed()
        rule.onNodeWithTag(HomeTestTags.VAULT_ERROR).assertTextEquals("تلاش‌های بسیار زیاد. پس از 30 ثانیه دوباره تلاش کنید.")
        rule.onNodeWithTag(HomeTestTags.VAULT_UNLOCK).assertIsNotEnabled()
        rule.onNodeWithTag(HomeTestTags.VAULT_PIN).performTextInput("24a68")
        rule.onNodeWithTag(HomeTestTags.VAULT_UNLOCK).assertIsEnabled().performClick()
        assertEquals(listOf("pin:2468"), log)
        rule.onNodeWithTag(HomeTestTags.VAULT_UNLOCK).assertIsNotEnabled()
    }

    @Test
    fun anOpenVaultCanBeLocked() {
        showWithEvents(HomeSamples.groupsTab.copy(tab = HomeTab.Vault, vault = VaultUi.Unlocked))
        rule.onNodeWithTag(HomeTestTags.VAULT_GATE).assertDoesNotExist()
        rule.onNodeWithTag(HomeTestTags.VAULT_LOCK).performClick()
        assertEquals(listOf("lock"), log)
    }

    @Test
    fun anOpenVaultHidesChosenChats() {
        val candidates = persistentListOf(HomeSamples.ada, HomeSamples.grace)
        showWithEvents(HomeSamples.groupsTab.copy(tab = HomeTab.Vault, vault = VaultUi.Unlocked, vaultPicker = candidates))
        rule.onNodeWithTag(HomeTestTags.VAULT_MOVE).assertIsNotEnabled()
        rule.onNodeWithTag(HomeTestTags.vaultCandidate(HomeSamples.grace.id)).performClick()
        rule.onNodeWithTag(HomeTestTags.VAULT_MOVE).assertIsEnabled().performClick()
        assertEquals(listOf("vault-move:${HomeSamples.grace.id}"), log)
    }
}
