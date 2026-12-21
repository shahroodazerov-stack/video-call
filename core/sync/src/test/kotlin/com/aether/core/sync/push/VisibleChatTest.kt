package com.aether.core.sync.push

import com.aether.core.common.id.Ulid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class VisibleChatTest {
    private val a = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZA")
    private val b = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZB")

    @Test
    fun `the resumed chat is visible until it pauses`() {
        val visible = VisibleChat()
        visible.shown(a)
        assertEquals(a, visible.chatId)
        visible.hidden(a)
        assertNull(visible.chatId)
    }

    @Test
    fun `a late pause of the previous chat does not hide the newly opened one`() {
        val visible = VisibleChat()
        visible.shown(a)
        visible.shown(b)
        visible.hidden(a)
        assertEquals(b, visible.chatId)
    }
}
