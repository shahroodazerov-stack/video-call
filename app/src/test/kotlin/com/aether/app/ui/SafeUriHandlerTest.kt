package com.aether.app.ui

import android.content.ActivityNotFoundException
import androidx.compose.ui.platform.UriHandler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SafeUriHandlerTest {
    private var unavailable = 0

    private fun handler(open: (String) -> Unit) = SafeUriHandler(
        object : UriHandler {
            override fun openUri(uri: String) = open(uri)
        },
    ) { unavailable++ }

    @Test
    fun `an openable link goes to the platform`() {
        val opened = mutableListOf<String>()
        handler { opened += it }.openUri("https://example.org")
        assertEquals(listOf("https://example.org"), opened)
        assertEquals(0, unavailable)
    }

    @Test
    fun `a link no app can open is reported instead of crashing`() {
        handler { throw IllegalArgumentException("no handler") }.openUri("geo:0,0")
        handler { throw ActivityNotFoundException() }.openUri("geo:0,0")
        assertEquals(2, unavailable)
    }
}
