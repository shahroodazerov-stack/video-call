package com.aether.core.designsystem.controls

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.theme.AetherTheme

/** A well to pour text into: everything you fill in sinks, everything you press bulges. */
@Composable
fun AetherTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    label: String? = null,
    supporting: String? = null,
    enabled: Boolean = true,
    isError: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    textStyle: TextStyle = AetherTheme.typography.body,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = AetherTheme.colors
    val shape = if (singleLine) MatterShape.Field else Area
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        textStyle = textStyle.copy(color = if (enabled) colors.ink else colors.inkTertiary, textAlign = textStyle.edge()),
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        visualTransformation = visualTransformation,
        cursorBrush = SolidColor(colors.ink),
    ) { field ->
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (label != null) FieldNote(label, colors.inkSecondary, AetherTheme.typography.labelSmall)
            Row(
                modifier = Modifier
                    .heightIn(min = 54.dp)
                    .matter(AetherTheme.matter.well, shape)
                    .contrastOutline(shape)
                    .then(if (isError) Modifier.border(2.dp, colors.error, shape) else Modifier)
                    .padding(horizontal = 20.dp, vertical = 13.dp),
                verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CompositionLocalProvider(LocalContentColor provides colors.inkSecondary) {
                    leading?.invoke()
                    Box(Modifier.weight(1f), propagateMinConstraints = true) {
                        if (value.isEmpty() && placeholder != null) Text(placeholder, style = textStyle, color = colors.inkSecondary)
                        field()
                    }
                    trailing?.invoke()
                }
            }
            if (supporting != null) {
                FieldNote(supporting, if (isError) colors.error else colors.inkSecondary, AetherTheme.typography.caption)
            }
        }
    }
}

/** Everything typed starts at the edge where the label is, also a Latin name in a Persian form. */
@Composable
private fun TextStyle.edge(): TextAlign = when {
    textAlign != TextAlign.Unspecified -> textAlign
    LocalLayoutDirection.current == LayoutDirection.Rtl -> TextAlign.Right
    else -> TextAlign.Left
}

@Composable
private fun FieldNote(text: String, color: Color, style: TextStyle) {
    Text(text, style = style, color = color, modifier = Modifier.padding(horizontal = 18.dp))
}

private val Area = MatterShape(27.dp, edge = 14.dp)
