@file:OptIn(ExperimentalComposeUiApi::class)

package com.aether.core.designsystem.input

import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class IncognitoKeyboardTest {
    private val view = View(ApplicationProvider.getApplicationContext())

    /** Starts input like the platform does: builds the connection and reports the resulting IME options. */
    private fun imeOptionsWith(active: Boolean): Int {
        val field = PlatformTextInputMethodRequest { info ->
            info.imeOptions = EditorInfo.IME_ACTION_SEND
            BaseInputConnection(view, true)
        }
        var options = -1
        val session = object : PlatformTextInputSession {
            override val view: View = this@IncognitoKeyboardTest.view

            override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
                options = EditorInfo().also { request.createInputConnection(it) }.imeOptions
                throw CancellationException("input session ended")
            }
        }
        runCatching { runBlocking { IncognitoInterceptor { active }.interceptStartInputMethod(field, session) } }
        return options
    }

    @Test
    fun `the no-learning flag is added only while the setting is on and keeps the field's own options`() {
        assertEquals(EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING, imeOptionsWith(active = true))
        assertEquals(EditorInfo.IME_ACTION_SEND, imeOptionsWith(active = false))
    }
}
