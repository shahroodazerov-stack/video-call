@file:OptIn(ExperimentalComposeUiApi::class)

package com.aether.core.designsystem.input

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession

/**
 * Incognito keyboard (rework 033): while [enabled], every text field in [content] asks the keyboard not to learn from
 * what is typed or sync it to the cloud (`EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING`). Keyboards honour the flag at
 * their own discretion; it is a request, not an enforcement.
 *
 * The interceptor is always installed and reads [enabled] when a field starts input, so switching the setting never
 * changes the composition structure (which would rebuild everything below, navigation state included); it takes
 * effect the next time a field gains focus.
 */
@Composable
fun IncognitoKeyboard(enabled: Boolean, content: @Composable () -> Unit) {
    val active by rememberUpdatedState(enabled)
    val interceptor = remember { IncognitoInterceptor { active } }
    InterceptPlatformTextInput(interceptor = interceptor, content = content)
}

/** Rewrites each input-method request to carry the no-learning flag while [active] returns true. */
class IncognitoInterceptor(private val active: () -> Boolean) : PlatformTextInputInterceptor {
    override suspend fun interceptStartInputMethod(
        request: PlatformTextInputMethodRequest,
        nextHandler: PlatformTextInputSession,
    ): Nothing = nextHandler.startInputMethod(if (active()) IncognitoRequest(request) else request)
}

private class IncognitoRequest(private val delegate: PlatformTextInputMethodRequest) : PlatformTextInputMethodRequest {
    override fun createInputConnection(outAttributes: EditorInfo): InputConnection =
        delegate.createInputConnection(outAttributes).also {
            outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
}
