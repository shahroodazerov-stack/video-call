package com.aether.core.designsystem.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AetherBottomNavPillTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun selectingATabUpdatesSelectionAndAnnouncesUnread() {
        rule.setContent {
            AetherTheme {
                var selected by remember { mutableStateOf(AetherNavDestination.Chats) }
                AetherBottomNavPill(
                    items = persistentListOf(
                        AetherNavItem(AetherNavDestination.Chats, unreadCount = 3),
                        AetherNavItem(AetherNavDestination.Stories),
                        AetherNavItem(AetherNavDestination.Calls),
                        AetherNavItem(AetherNavDestination.Communities),
                    ),
                    selected = selected,
                    onSelect = { selected = it },
                )
            }
        }
        rule.onNodeWithContentDescription("گفتگوها, 3 خوانده‌نشده").assertIsSelected()
        rule.onNodeWithContentDescription("تماس‌ها").performClick()
        rule.onNodeWithContentDescription("تماس‌ها").assertIsSelected()
    }

    @Test
    fun hugeFontScaleCollapsesLabelsButKeepsSemantics() {
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                AetherTheme {
                    AetherBottomNavPill(items = DefaultAetherNavItems, selected = AetherNavDestination.Chats, onSelect = {})
                }
            }
        }
        rule.onNodeWithText("گفتگوها").assertDoesNotExist()
        rule.onNodeWithContentDescription("گفتگوها").assertIsSelected()
    }
}
