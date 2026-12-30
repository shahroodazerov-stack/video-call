package com.aether.feature.auth.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.BackPebble
import com.aether.core.designsystem.controls.TextButtonRole
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R

/**
 * One step on the way in: a way back, a title, and a single thing to do on an otherwise empty page. When [error],
 * the name of what went wrong, turns up the whole page shakes its head.
 */
@Composable
internal fun AuthPage(
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backModifier: Modifier = Modifier,
    backLabel: String = stringResource(R.string.link_back),
    error: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxSize()
            .background(AetherTheme.colors.canvas)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .shakesHead(error)
            .padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (onBack != null) BackPebble(onBack, backModifier, contentDescription = backLabel)
        content()
    }
}

/** The name of a step. Short names are inflated; a sentence stays flat, because sentences are for reading. */
@Composable
internal fun Title(text: String) {
    if (text.length <= SCULPTED_LENGTH) {
        SculptedText(text, size = 38.sp, modifier = Modifier.padding(top = 10.dp))
    } else {
        Text(
            text = text,
            style = AetherTheme.typography.headline,
            color = AetherTheme.colors.ink,
            modifier = Modifier.padding(top = 10.dp).semantics { heading() },
        )
    }
}

@Composable
internal fun Body(text: String) {
    Text(text, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
}

@Composable
internal fun PrimaryButton(text: String, enabled: Boolean, tag: String, onClick: () -> Unit, loading: Boolean = false) {
    AetherButton(
        text = text,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag(tag),
        enabled = enabled,
        loading = loading,
    )
}

/** Something else one could do here, as quiet underlined words. */
@Composable
internal fun OtherWay(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    AetherTextButton(onClick = onClick, modifier = modifier, enabled = enabled, role = TextButtonRole.Bare) {
        Text(text, style = AetherTheme.typography.label, textDecoration = TextDecoration.Underline, textAlign = TextAlign.Center)
    }
}

/** The kit's text field, announced by its [label] and set up for numbers, names and passcodes. */
@Composable
internal fun AuthTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    fieldTag: String = "",
    textDirection: TextDirection = TextDirection.Content,
    fieldModifier: Modifier = Modifier,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    supporting: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    showLabel: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    AetherTextField(
        value = value,
        onValueChange = onValueChange,
        label = label.takeIf { showLabel },
        supporting = supporting,
        enabled = enabled,
        isError = isError,
        textStyle = AetherTheme.typography.body.copy(textDirection = textDirection),
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        visualTransformation = visualTransformation,
        trailing = trailingContent,
        modifier = modifier.then(fieldModifier).semantics { contentDescription = label }.testTag(fieldTag),
    )
}

/** What went wrong, in plain red words where the eye already is. */
@Composable
internal fun Problem(text: String, tag: String) {
    val colors = AetherTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Icon(AetherIcon.Warning.image, contentDescription = null, tint = colors.error, modifier = Modifier.padding(top = 1.dp).size(20.dp))
        Text(
            text = text,
            color = colors.error,
            style = AetherTheme.typography.bodySmall,
            modifier = Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** Shows or hides what is typed into a passcode field. */
@Composable
internal fun PeekPebble(visible: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    AetherPebble(
        onClick = onToggle,
        contentDescription = stringResource(if (visible) R.string.auth_passcode_hide else R.string.auth_passcode_show),
        modifier = modifier,
        size = 40.dp,
        active = visible,
        enabled = enabled,
    ) {
        Icon(
            imageVector = (if (visible) AetherIcon.EyeOff else AetherIcon.Eye).image,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Shakes sideways, like a head, whenever [error] becomes something new. */
internal fun Modifier.shakesHead(error: String?): Modifier = composed {
    val haptics = AetherTheme.haptics
    val motion = AetherTheme.motion
    val still = motion.reducedMotion || AetherTheme.ecoMode
    val offset = remember { Animatable(0f) }
    var last by remember { mutableStateOf(error) }
    LaunchedEffect(error) {
        if (error != null && error != last) {
            haptics.onErrorShake()
            if (!still) {
                for (target in HeadShake) offset.animateTo(target, tween(SHAKE_STEP_MILLIS))
                offset.animateTo(0f, motion.tactilePress())
            }
        }
        last = error
    }
    graphicsLayer { translationX = offset.value.dp.toPx() }
}

/** A box as wide as the page with its content in the middle. */
@Composable
internal fun Centered(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { content() }
}

private const val SCULPTED_LENGTH = 24
private val HeadShake = listOf(10f, -9f, 6f, -4f)
private const val SHAKE_STEP_MILLIS = 52
