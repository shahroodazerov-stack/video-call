package com.aether.core.designsystem.controls

import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.theme.AetherTheme

/** True when the user asked for high-contrast outlines; relief alone is too soft an edge for some eyes. */
val LocalAetherHighContrast = staticCompositionLocalOf { false }

/** Draws an ink outline in high-contrast mode and nothing otherwise. */
@Composable
fun Modifier.contrastOutline(shape: Shape): Modifier =
    if (LocalAetherHighContrast.current) border(1.5.dp, AetherTheme.colors.ink, shape) else this
