package com.aether.feature.calls.active

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnswerRequestTest {
    @Test
    fun `answers only the call that was named`() {
        assertTrue(answersRinging("call-a", "call-a"))
        assertFalse(answersRinging("forged", "call-a"))
        assertFalse(answersRinging(null, "call-a"))
    }
}
