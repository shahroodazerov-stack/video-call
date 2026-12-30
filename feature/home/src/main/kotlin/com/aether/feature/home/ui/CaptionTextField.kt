package com.aether.feature.home.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme

/**
 * Recessed ceramic/smoked-glass text field with its label as a caption above it: Material's floating label
 * interpolates between type-scale entries that the Aether ramp defines with mixed sp/em letter spacing.
 */
@Composable
internal fun CaptionTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    tag: String,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val colors = AetherTheme.colors
    Column(modifier) {
        Text(
            text = label,
            style = AetherTheme.typography.labelSmall,
            color = colors.inkSecondary,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            shape = CaptionFieldShape,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            visualTransformation = visualTransformation,
            textStyle = AetherTheme.typography.body.copy(color = colors.ink),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = colors.specularHighlight,
                unfocusedBorderColor = colors.hairline,
                focusedContainerColor = colors.surface,
                unfocusedContainerColor = colors.surface,
                cursorColor = colors.accent,
                focusedTextColor = colors.ink,
                unfocusedTextColor = colors.ink,
            ),
            modifier = Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = label },
        )
    }
}

private val CaptionFieldShape = RoundedCornerShape(16.dp)
