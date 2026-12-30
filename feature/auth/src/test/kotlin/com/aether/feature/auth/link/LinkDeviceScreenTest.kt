package com.aether.feature.auth.link

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherTheme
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
class LinkDeviceScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()
    private var scannerShown = false

    private fun show(state: LinkDeviceUiState) = rule.setContent {
        AetherTheme { LinkDeviceScreen(state, LinkSamples.actions(log)) { scannerShown = true } }
    }

    @Test
    fun theScannerSlotHostsTheCamera() {
        show(LinkSamples.scanning)
        rule.onNodeWithTag(LinkDeviceTestTags.SCANNER).assertIsDisplayed()
        assertTrue(scannerShown)
        rule.onNodeWithContentDescription("بازگشت").performClick()
        assertEquals(listOf("back"), log)
    }

    @Test
    fun codesAreGroupedAndReadDigitByDigit() {
        show(LinkSamples.approved)
        rule.onNodeWithTag(LinkDeviceTestTags.CODE).assertTextEquals("204 817")
        rule.onNodeWithContentDescription("شناسه تأیید 2 0 4 8 1 7").assertIsDisplayed()
        rule.onNodeWithTag(LinkDeviceTestTags.DONE).performClick()
        assertEquals(listOf("done"), log)
    }

    @Test
    fun theCompanionShowsItsQrAndAsksToCompare() {
        show(LinkSamples.showQr)
        rule.onNodeWithContentDescription("رمزینه برای پیوند دادن این دستگاه").assertIsDisplayed()
    }

    @Test
    fun matchAndMismatchAreSeparateChoices() {
        show(LinkSamples.confirm)
        rule.onNodeWithTag(LinkDeviceTestTags.MISMATCH).performClick()
        rule.onNodeWithTag(LinkDeviceTestTags.MATCH).performClick()
        assertEquals(listOf("mismatch", "confirm"), log)
    }

    @Test
    fun failuresExplainAndRetry() {
        show(LinkSamples.failed)
        rule.onNodeWithTag(LinkDeviceTestTags.ERROR).assertTextEquals("این رمزینه، رمزینه پیوند پیام‌رسان نیست.")
        rule.onNodeWithTag(LinkDeviceTestTags.RETRY).performClick()
        assertEquals(listOf("retry"), log)
    }
}
