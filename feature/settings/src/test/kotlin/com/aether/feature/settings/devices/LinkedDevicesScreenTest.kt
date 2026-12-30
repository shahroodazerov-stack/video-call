package com.aether.feature.settings.devices

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.aether.core.designsystem.theme.AetherTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class LinkedDevicesScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val log = mutableListOf<String>()

    private fun show(state: LinkedDevicesUiState) = rule.setContent {
        AetherTheme {
            LinkedDevicesScreen(state, onBack = { log += "back" }, onLinkDevice = { log += "link" }, onLogOut = { log += "logout:$it" })
        }
    }

    @Test
    fun devicesShowPlatformActivityAndCity() {
        show(LinkedDevicesSamples.primary)
        rule.onNodeWithText("این دستگاه · هم‌اکنون فعال", substring = true).assertIsDisplayed()
        rule.onNodeWithText("گوشی همراه · فعال در 25 دقیقه پیش · Lisbon", substring = true).assertIsDisplayed()
        rule.onNodeWithText("رایانه رومیزی", substring = false).assertIsDisplayed()
    }

    @Test
    fun linkingAndOneTapLogoutAreOfferedOnThePrimary() {
        show(LinkedDevicesSamples.primary)
        rule.onNodeWithTag(LinkedDevicesTestTags.LINK).performClick()
        rule.onNodeWithContentDescription("خروج Galaxy Tab S10").performClick()
        assertEquals(listOf("link", "logout:2"), log)
    }

    @Test
    fun companionsCannotLinkOrLogOutOthers() {
        show(LinkedDevicesSamples.companion)
        rule.onNodeWithTag(LinkedDevicesTestTags.LINK).assertDoesNotExist()
        rule.onNodeWithTag(LinkedDevicesTestTags.logOut(1)).assertDoesNotExist()
        rule.onNodeWithText("دستگاه‌های تازه تنها از گوشی اصلی پیوند داده می‌شوند.").assertIsDisplayed()
    }
}
