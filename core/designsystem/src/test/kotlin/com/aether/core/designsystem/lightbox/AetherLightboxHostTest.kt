package com.aether.core.designsystem.lightbox

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.core.designsystem.theme.AetherTheme
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AetherLightboxHostTest {

    @get:Rule
    val rule = createComposeRule()

    private val media = LightboxMedia(
        key = "photo-1",
        imageUrl = null,
        aspectRatio = 1.75f,
        thumbHash = ThumbHashBytes(Base64.getDecoder().decode("4PcFnJqIiIiAiIeHeHeAhweoiA==")),
    )

    @Test
    fun thumbnailOpensLightboxAndCloseActionDismisses() {
        var opened by mutableStateOf<LightboxMedia?>(null)
        rule.setContent {
            AetherTheme {
                AetherLightboxHost(opened = opened, onDismiss = { opened = null }) {
                    LightboxThumbnail(media, Modifier.size(120.dp).testTag("thumb"), RoundedCornerShape(12.dp)) { opened = media }
                }
            }
        }
        rule.onNodeWithTag("thumb").performClick()
        rule.waitForIdle()
        assertEquals(media, opened)
        val closeAction = SemanticsMatcher("close action") {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == "بستن نمایشگر رسانه"
        }
        rule.onNode(closeAction).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertNull(opened)
    }
}
