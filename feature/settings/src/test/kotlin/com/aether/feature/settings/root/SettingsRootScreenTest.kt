package com.aether.feature.settings.root

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.designsystem.theme.AetherTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The profile card at the top of Settings opens the profile editor. */
@RunWith(RobolectricTestRunner::class)
class SettingsRootScreenTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun tappingTheProfileOpensTheEditor() {
        val navigated = mutableListOf<AetherDestination>()
        rule.setContent {
            AetherTheme {
                SettingsRootScreen(
                    SettingsRootUiState(SettingsProfileUi("u1", "Layla", about = null, username = "layla")),
                    onNavigate = { navigated += it },
                    onBack = {},
                )
            }
        }
        rule.onNodeWithTag("settings-profile").performClick()
        assertEquals(listOf<AetherDestination>(AetherDestination.EditProfile), navigated)
    }
}
