package com.aether.core.designsystem.status

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.aether.core.designsystem.theme.AetherTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AetherNetworkStatusPillTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun showsLabelsAndCollapsesWhenHealthy() {
        val state = mutableStateOf(NetworkPillUiState(NetworkPillStatus.Offline, queuedCount = 3))
        rule.setContent { AetherTheme { AetherNetworkStatusPill(state.value) } }
        rule.onNodeWithText("برون‌خط — 3 مورد در صف").assertExists()
        state.value = NetworkPillUiState(NetworkPillStatus.SurvivalMode2G)
        rule.waitForIdle()
        rule.onNodeWithText("حالت پایداری کم‌سرعت · صدا در اولویت").assertExists()
        state.value = NetworkPillUiState(NetworkPillStatus.Healthy)
        rule.waitForIdle()
        rule.onNodeWithText("حالت پایداری کم‌سرعت · صدا در اولویت").assertDoesNotExist()
    }
}
