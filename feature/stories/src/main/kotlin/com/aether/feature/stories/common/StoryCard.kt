package com.aether.feature.stories.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.theme.AetherFonts

/** Font family and weight of a [StoryFont]. */
fun StoryFont.textStyle(size: Int = 30): TextStyle = when (this) {
    StoryFont.Modern -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.SemiBold)
    StoryFont.Serif -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Normal)
    StoryFont.Mono -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Medium)
    StoryFont.Bold -> TextStyle(fontFamily = AetherFonts.Vazirmatn, fontWeight = FontWeight.Bold)
}.copy(fontSize = size.sp, lineHeight = (size * LINE_HEIGHT).sp, textAlign = TextAlign.Center, color = Color.White)

private const val LINE_HEIGHT = 1.25f

/** A gradient text card, shared by the viewer and the studio preview (WYSIWYG). */
@Composable
fun StoryTextCard(text: String, style: StoryCardStyle, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxSize().background(Brush.linearGradient(style.gradient)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, Modifier.padding(horizontal = 32.dp), style = style.font.textStyle())
    }
}
