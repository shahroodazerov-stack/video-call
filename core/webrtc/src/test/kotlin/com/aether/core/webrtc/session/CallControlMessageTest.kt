package com.aether.core.webrtc.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CallControlMessageTest {
    @Test
    fun `presenting survives the wire and unknown messages are ignored`() {
        listOf(true, false).forEach {
            assertEquals(CallControlMessage.Presenting(it), CallControlMessage.decode(CallControlMessage.Presenting(it).encode()))
        }
        assertNull(CallControlMessage.decode(byteArrayOf(99, 1)))
    }
}
