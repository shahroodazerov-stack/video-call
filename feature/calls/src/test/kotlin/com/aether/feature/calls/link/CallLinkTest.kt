package com.aether.feature.calls.link

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.CallLink
import com.aether.core.common.toHex
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.calls.CallLinkInfo
import com.aether.core.sync.calls.CallLinks
import com.aether.feature.calls.testing.FakeTargets
import com.aether.feature.calls.testing.PeerId
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class CallLinkTest {
    @get:Rule
    val rule = createComposeRule()

    private val link = CallLink("AbCdEfGhIjKlMnOpQrStUv", CallLink.newKey())
    private val links = mockk<CallLinks> { every { url(link) } returns "https://aether.example/call/x" }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun joining() = JoinCallLinkViewModel(links, FakeTargets(names = mapOf(PeerId.toHex() to "Alex")))

    @Test
    fun aLinkIsMadeSharedAndDeleted() {
        val vm = NewCallLinkViewModel(links)
        coEvery { links.create(false) } throws IOException("offline")
        vm.setVideo(false)
        vm.create()
        assertTrue(vm.state.value.failed)
        coEvery { links.create(false) } returns link
        vm.create()
        assertEquals(NewCallLinkUi(video = false, link = link, url = "https://aether.example/call/x"), vm.state.value)
        coEvery { links.delete(link.token) } returns Unit
        vm.delete()
        assertNull(vm.state.value.link)
    }

    @Test
    fun openingALinkShowsWhoseItIsBeforeJoining() {
        coEvery { links.find(link.token) } returns CallLinkInfo(link.token, true, Ulid.fromBytes(PeerId).toString(), 2)
        val vm = joining()
        vm.open(link.token, link.key)
        assertEquals(JoinCallLinkUi.Ready("Alex", 2, true), vm.state.value)
        vm.join("Call link", video = false)
        val joining = vm.state.value as JoinCallLinkUi.Joining
        assertEquals(link.token, joining.target.room.id)
        assertEquals(false, joining.video)
    }

    @Test
    fun deadLinksAndLostConnectionsAreToldApart() {
        coEvery { links.find(link.token) } throws IOException("offline")
        val vm = joining()
        vm.open(link.token, link.key)
        assertEquals(JoinCallLinkUi.Failed, vm.state.value)
        coEvery { links.find(link.token) } returns null
        vm.load()
        assertEquals(JoinCallLinkUi.Gone, vm.state.value)
        assertEquals(JoinCallLinkUi.Gone, joining().also { it.open(link.token, "") }.state.value)
    }

    @Test
    fun voiceLinksOfferNoVideo() {
        val joined = mutableListOf<Boolean>()
        rule.setContent { AetherTheme { JoinCallLinkScreen(JoinCallLinkUi.Ready(null, 0, video = false), { joined += it }, {}, {}) } }
        rule.onNodeWithText("Nobody is in the call yet").assertIsDisplayed()
        rule.onNodeWithText("Join with video").assertDoesNotExist()
        rule.onNodeWithText("Join with voice only").performClick()
        assertEquals(listOf(false), joined)
    }
}
