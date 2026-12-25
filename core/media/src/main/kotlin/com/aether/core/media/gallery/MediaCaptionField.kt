package com.aether.core.media.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.R

/** The caption typed under photos and videos before they are sent. */
@Composable
internal fun MediaCaptionField(caption: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val hint = stringResource(R.string.media_caption_hint)
    BasicTextField(
        value = caption,
        onValueChange = { onChange(it.take(MAX_CAPTION_CHARS)) },
        textStyle = AetherTheme.typography.body.copy(color = colors.ink),
        cursorBrush = SolidColor(colors.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        maxLines = 3,
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surfaceGlass, RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics { contentDescription = hint }
            .testTag(CAPTION_TAG),
        decorationBox = { inner ->
            if (caption.isEmpty()) Text(hint, style = AetherTheme.typography.body, color = colors.inkSecondary)
            inner()
        },
    )
}

internal const val CAPTION_TAG = "media-caption"
private const val MAX_CAPTION_CHARS = 1_024
