package com.aether.core.designsystem.sheet

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.motion.AetherMotion
import com.aether.core.designsystem.theme.AetherTheme
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AetherBottomSheetTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun sheetOpensToHalfAndScrimDismisses() {
        var dismissed = false
        rule.setContent {
            AetherTheme {
                val state = rememberAetherSheetState()
                val scope = rememberCoroutineScope()
                LaunchedEffect(Unit) { state.animateTo(SheetDetent.Half, AetherMotion.SheetDetentSpring()) }
                Box(Modifier.fillMaxSize()) {
                    AetherBottomSheet(state, onDismissRequest = {
                        dismissed = true
                        scope.launch { state.animateTo(SheetDetent.Hidden, AetherMotion.SheetDetentSpring()) }
                    }) { Text("Sheet body") }
                }
            }
        }
        rule.onNodeWithText("Sheet body").assertExists()
        // The sheet covers the scrim's centre, so dispatch the accessibility click action directly.
        rule.onNodeWithContentDescription("بستن").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertEquals(true, dismissed)
        rule.onNodeWithText("Sheet body").assertDoesNotExist()
    }

    @Test
    fun overlayDispatchesReactionsAndActions() {
        var reaction: String? = null
        var action: String? = null
        var visible by mutableStateOf(true)
        rule.setContent {
            AetherTheme {
                AetherMessageActionOverlay(
                    visible = visible,
                    anchorBounds = Rect(40f, 400f, 300f, 480f),
                    isOutgoing = true,
                    reactions = persistentListOf("❤️", "😂"),
                    actions = persistentListOf(
                        MessageAction("reply", "Reply", AetherIcon.Reply),
                        MessageAction("delete", "Delete", AetherIcon.Delete, destructive = true),
                    ),
                    onReaction = { reaction = it },
                    onAction = { action = it.id },
                    onDismiss = { visible = false },
                ) { Text("Bubble") }
            }
        }
        rule.onNodeWithContentDescription("واکنش با 😂").performClick()
        rule.onNodeWithText("Delete").performClick()
        assertEquals("😂", reaction)
        assertEquals("delete", action)
    }
}
