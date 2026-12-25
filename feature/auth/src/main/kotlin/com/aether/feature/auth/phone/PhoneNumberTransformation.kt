package com.aether.feature.auth.phone

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

/**
 * Shows typed digits as [formatted] ("07400123456" as "07400 123456") while the field keeps the digits alone, so the
 * cursor stays between the digits it was put between. A [formatted] that belongs to other digits is not applied.
 */
internal class PhoneNumberTransformation(private val formatted: String) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (formatted.filter(Char::isDigit) != text.text) return TransformedText(text, OffsetMapping.Identity)
        // Where each digit ends up in the formatted text.
        val positions = formatted.indices.filter { formatted[it].isDigit() }
        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int = if (offset == 0) 0 else positions[offset - 1] + 1

            override fun transformedToOriginal(offset: Int): Int = positions.count { it < offset }
        }
        return TransformedText(AnnotatedString(formatted), mapping)
    }
}
