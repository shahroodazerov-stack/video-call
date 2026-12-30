package com.aether.core.designsystem.scaffold

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AetherScaffoldTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun contentPaddingCoversTopAndBottomChrome() {
        var padding: PaddingValues? = null
        rule.setContent {
            AetherTheme {
                AetherScaffold(
                    topBar = { Box(Modifier.fillMaxWidth().height(56.dp)) },
                    bottomBar = { Box(Modifier.fillMaxWidth().height(72.dp)) },
                ) { inner ->
                    padding = inner
                }
            }
        }
        rule.waitForIdle()
        val inner = requireNotNull(padding)
        assertEquals(56.dp, inner.calculateTopPadding())
        assertEquals(72.dp, inner.calculateBottomPadding())
    }
}
