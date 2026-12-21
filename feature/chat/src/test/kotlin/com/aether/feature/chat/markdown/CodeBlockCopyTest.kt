package com.aether.feature.chat.markdown

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The copy button of a code block puts exactly the code on the system clipboard. */
@RunWith(RobolectricTestRunner::class)
class CodeBlockCopyTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun copyPutsTheCodeOnTheClipboard() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val document = MarkdownParser.parse("Try this:\n```kotlin\nval x = 1\n```")
        rule.setContent {
            AetherTheme {
                MarkdownText(document, MarkdownColors(Color.White, Color.Cyan, Color.DarkGray, Color.Gray))
            }
        }
        rule.onNodeWithContentDescription(context.getString(R.string.chat_code_copy)).performClick()
        rule.waitForIdle()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals("val x = 1", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
