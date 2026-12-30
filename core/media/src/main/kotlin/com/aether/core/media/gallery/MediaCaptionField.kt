package com.aether.core.media.gallery

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.media.R

/** The caption typed under photos and videos before they are sent. */
@Composable
internal fun MediaCaptionField(caption: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val hint = stringResource(R.string.media_caption_hint)
    AetherTextField(
        value = caption,
        onValueChange = { onChange(it.take(MAX_CAPTION_CHARS)) },
        placeholder = hint,
        singleLine = false,
        maxLines = 3,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = modifier.semantics { contentDescription = hint }.testTag(CAPTION_TAG),
    )
}

internal const val CAPTION_TAG = "media-caption"
private const val MAX_CAPTION_CHARS = 1_024
