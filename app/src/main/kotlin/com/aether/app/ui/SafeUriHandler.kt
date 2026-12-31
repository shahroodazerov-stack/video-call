package com.aether.app.ui

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import com.aether.app.R
import com.aether.core.common.privacy.MaximumPrivacy

/**
 * The platform [UriHandler] throws when no app can open a link (a location on a phone without a maps app, say),
 * which would crash the screen. Everything below this opens links through [SafeUriHandler] instead.
 */
@Composable
fun ProvideSafeUriHandler(content: @Composable () -> Unit) {
    val platform = LocalUriHandler.current
    val context = LocalContext.current
    val safe = remember(platform, context) {
        fun say(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        SafeUriHandler(platform, onBlocked = { say(R.string.open_link_private) }) { say(R.string.open_link_no_app) }
    }
    CompositionLocalProvider(LocalUriHandler provides safe, content = content)
}

class SafeUriHandler(
    private val delegate: UriHandler,
    private val onBlocked: () -> Unit = {},
    private val onUnavailable: () -> Unit,
) : UriHandler {
    override fun openUri(uri: String) {
        // Whatever opens it would connect by itself, around Tor.
        if (MaximumPrivacy.on) return onBlocked()
        try {
            delegate.openUri(uri)
        } catch (expected: IllegalArgumentException) {
            onUnavailable()
        } catch (expected: ActivityNotFoundException) {
            onUnavailable()
        }
    }
}
