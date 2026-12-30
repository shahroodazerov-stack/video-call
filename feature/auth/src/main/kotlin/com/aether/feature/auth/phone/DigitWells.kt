package com.aether.feature.auth.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.controls.contrastOutline
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.theme.AetherTheme

/**
 * Six wells over one invisible text field. Every digit of a code drops into its well as an inflated number; the digits
 * of a PIN drop in as plain beads.
 */
@Composable
internal fun DigitWells(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    masked: Boolean,
    enabled: Boolean,
    isError: Boolean,
    tag: String,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (masked) KeyboardType.NumberPassword else KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = label
                if (!masked) contentType = ContentType.SmsOtpCode
            }
            .testTag(tag),
        decorationBox = {
            // Codes and PINs read left to right in every locale.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                    repeat(WELLS) { index ->
                        Well(value.getOrNull(index), masked, isError, next = index == value.length, Modifier.weight(1f))
                    }
                }
            }
        },
    )
}

@Composable
private fun Well(digit: Char?, masked: Boolean, isError: Boolean, next: Boolean, modifier: Modifier) {
    val matter = AetherTheme.matter
    Box(
        modifier.widthIn(max = 54.dp).height(66.dp).matter(matter.well, WellShape).contrastOutline(WellShape),
        contentAlignment = Alignment.Center,
    ) {
        val body = if (isError) matter.danger else matter.mine
        when {
            digit == null -> if (next) Box(Modifier.width(2.dp).height(26.dp).background(AetherTheme.colors.ink, CircleShape))
            masked -> Box(Modifier.riseIn().size(18.dp).matter(body, MatterShape.Bead))
            else -> SculptedText(digit.toString(), Modifier.riseIn(), size = 38.sp, matter = body, heading = false, touchable = false)
        }
    }
}

private val WellShape = MatterShape(20.dp)
private const val WELLS = 6
