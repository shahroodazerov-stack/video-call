package com.aether.feature.chat.markdown

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.aether.core.designsystem.bubble.InlineMeta
import com.aether.core.designsystem.bubble.lastLineWidth
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.copyText
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.launch

/** Colors a markdown block renders with (bubble ink differs for outgoing/incoming). */
data class MarkdownColors(val ink: Color, val accent: Color, val codeBackground: Color, val quoteBar: Color)

/** Builds the styled string of one inline run; unrevealed spoilers are drawn transparent (particles cover them). */
fun InlineText.toAnnotatedString(revealed: Set<Int>, codeStyle: SpanStyle): AnnotatedString = buildAnnotatedString {
    append(text)
    ranges.forEach { range ->
        val style = when (range.style) {
            InlineStyle.BOLD -> SpanStyle(fontWeight = FontWeight.SemiBold)
            InlineStyle.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
            InlineStyle.STRIKETHROUGH -> SpanStyle(textDecoration = TextDecoration.LineThrough)
            InlineStyle.CODE -> codeStyle
            InlineStyle.SPOILER -> if (range.spoilerIndex in revealed) SpanStyle() else SpanStyle(color = Color.Transparent)
        }
        addStyle(style, range.start, range.end)
        if (range.style == InlineStyle.CODE) {
            // The chip is wider than its letters: the spaces beside it grow, so that it does not touch the next word.
            listOf(range.start - 1, range.end).filter { text.getOrNull(it) == ' ' }.forEach { addStyle(BesideCode, it, it + 1) }
        }
        if (range.style == InlineStyle.SPOILER) addStringAnnotation(SPOILER_TAG, range.spoilerIndex.toString(), range.start, range.end)
    }
}

const val SPOILER_TAG = "spoiler"
private val BesideCode = SpanStyle(letterSpacing = 0.3.em)

/**
 * Renders a parsed [MarkdownDocument]: paragraphs, quotes pressed into the bubble and horizontally scrollable, syntax-highlighted
 * code blocks with a Copy button. Spoilers shimmer with drifting particles until tapped.
 */
@Composable
fun MarkdownText(
    document: MarkdownDocument,
    colors: MarkdownColors,
    modifier: Modifier = Modifier,
    /** Hears how wide the closing line is, or [InlineMeta.NO_ROOM] when the text ends in a quote or a code block. */
    onLastLine: (widthPx: Int) -> Unit = {},
) {
    // Saved as a plain (Bundle-storable) set; children get an immutable snapshot, a stable composable parameter.
    var revealedIndexes by rememberSaveable(document) { mutableStateOf(emptySet<Int>()) }
    val revealed: ImmutableSet<Int> = remember(revealedIndexes) { revealedIndexes.toImmutableSet() }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        document.blocks.forEachIndexed { index, block ->
            val closes = index == document.blocks.lastIndex
            if (closes && block !is MarkdownBlock.Paragraph) onLastLine(InlineMeta.NO_ROOM)
            when (block) {
                is MarkdownBlock.Paragraph -> InlineBlock(
                    block.content,
                    colors,
                    revealed,
                    onLastLine = if (closes) onLastLine else null,
                ) { revealedIndexes = revealedIndexes + it }
                is MarkdownBlock.Quote -> InlineBlock(
                    block.content,
                    colors.copy(ink = colors.ink.copy(alpha = QUOTE_ALPHA)),
                    revealed,
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.codeBackground)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    revealedIndexes = revealedIndexes + it
                }
                is MarkdownBlock.CodeBlock -> CodeBlockView(block, colors)
            }
        }
    }
}

@Composable
private fun InlineBlock(
    content: InlineText,
    colors: MarkdownColors,
    revealed: ImmutableSet<Int>,
    modifier: Modifier = Modifier,
    onLastLine: ((Int) -> Unit)? = null,
    onReveal: (Int) -> Unit,
) {
    val codeStyle = AetherTheme.typography.code.toSpanStyle()
    val annotated = remember(content, revealed, codeStyle) { content.toAnnotatedString(revealed, codeStyle) }
    val hidden = remember(content, revealed) { content.ranges.filter { it.style == InlineStyle.SPOILER && it.spoilerIndex !in revealed } }
    val code = remember(content) { content.ranges.filter { it.style == InlineStyle.CODE } }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val spoilerLabel = stringResource(R.string.chat_spoiler_reveal)
    val particles = if (hidden.isNotEmpty()) spoilerPhase() else 0f
    Text(
        text = annotated,
        style = chatBody(),
        color = colors.ink,
        onTextLayout = {
            layout = it
            onLastLine?.invoke(it.lastLineWidth())
        },
        modifier = modifier
            .then(if (hidden.isNotEmpty()) Modifier.semantics { contentDescription = spoilerLabel } else Modifier)
            .drawBehind {
                val result = layout ?: return@drawBehind
                code.forEach { range ->
                    lineBoxes(result, range.start, range.end).forEach { box ->
                        val pad = CODE_PAD.toPx()
                        drawRoundRect(
                            colors.codeBackground,
                            Offset(box.left - pad, box.top + pad / 2),
                            Size(box.width + 2 * pad, box.height - pad),
                            CornerRadius(CODE_CORNER.toPx()),
                        )
                    }
                }
                hidden.forEach { range ->
                    lineBoxes(result, range.start, range.end).forEach { box ->
                        drawRoundRect(colors.ink.copy(alpha = SPOILER_VEIL), box.topLeft, box.size, CornerRadius(6f))
                        val random = Random(range.spoilerIndex * PARTICLE_SEED + box.left.toInt())
                        repeat((box.width * box.height / PARTICLE_AREA).toInt().coerceIn(PARTICLE_MIN, PARTICLE_MAX)) {
                            val baseX = random.nextFloat() * box.width
                            val baseY = random.nextFloat() * box.height
                            val speed = random.nextFloat() * 2f + 0.5f
                            val x = box.left + (baseX + sin(particles * speed * TWO_PI + baseY) * PARTICLE_DRIFT).mod(box.width)
                            val y = box.top + (baseY + particles * speed * box.height).mod(box.height)
                            drawCircle(colors.ink.copy(alpha = 0.35f + random.nextFloat() * 0.5f), radius = 1.2f, center = Offset(x, y))
                        }
                    }
                }
            }
            .then(
                if (hidden.isNotEmpty()) {
                    Modifier.pointerInput(content, revealed) {
                        detectTapGestures { offset ->
                            val result = layout ?: return@detectTapGestures
                            val position = result.getOffsetForPosition(offset)
                            annotated.getStringAnnotations(SPOILER_TAG, position, position).firstOrNull()?.let { onReveal(it.item.toInt()) }
                        }
                    }
                } else {
                    Modifier
                },
            ),
    )
}

/** The reading size picked for chats, on top of the body style. */
@Composable
private fun chatBody(): TextStyle {
    val body = AetherTheme.typography.body
    val scale = AetherTheme.chatTextScale
    return remember(body, scale) {
        // Each message reads in its own direction, so an English one keeps its full stop at the end. Both stay against
        // the right edge: the time sits on the left of the last line.
        val own = body.copy(textDirection = TextDirection.Content, textAlign = TextAlign.Right)
        if (scale == 1f) own else own.copy(fontSize = body.fontSize * scale, lineHeight = body.lineHeight * scale)
    }
}

/** Per-line boxes covering `[start, end)` of a laid-out text. */
private fun lineBoxes(layout: TextLayoutResult, start: Int, end: Int): List<Rect> {
    if (start >= end || end > layout.layoutInput.text.length) return emptyList()
    val first = layout.getLineForOffset(start)
    val last = layout.getLineForOffset(end - 1)
    return (first..last).map { line ->
        val lineStart = maxOf(start, layout.getLineStart(line))
        val lineEnd = minOf(end, layout.getLineEnd(line))
        val left = layout.getHorizontalPosition(lineStart, true)
        val right = layout.getHorizontalPosition(lineEnd, true)
        Rect(minOf(left, right), layout.getLineTop(line), maxOf(left, right), layout.getLineBottom(line))
    }
}

@Composable
private fun spoilerPhase(): Float {
    if (!AetherTheme.motion.ambientAnimationsEnabled) return 0f
    val transition = rememberInfiniteTransition(label = "spoiler")
    val phase by transition.animateFloat(
        0f,
        1f,
        infiniteRepeatable(tween(SPOILER_CYCLE_MILLIS, easing = LinearEasing), RepeatMode.Restart),
        label = "spoilerPhase",
    )
    return phase
}

@Composable
private fun CodeBlockView(block: MarkdownBlock.CodeBlock, colors: MarkdownColors) {
    val clipboard = LocalClipboard.current
    val clipScope = rememberCoroutineScope()
    val typography = AetherTheme.typography
    val palette = AetherTheme.colors
    val highlighted = remember(block, colors) {
        val tokens = CodeHighlighter.highlight(block.code, block.language)
        buildAnnotatedString {
            append(block.code)
            tokens.forEach { token ->
                val color = when (token.kind) {
                    TokenKind.KEYWORD -> palette.accent
                    TokenKind.STRING -> palette.online
                    TokenKind.COMMENT -> colors.ink.copy(alpha = COMMENT_ALPHA)
                    TokenKind.NUMBER -> palette.alert
                    TokenKind.ANNOTATION -> palette.accent
                }
                addStyle(
                    SpanStyle(color = color, fontWeight = if (token.kind == TokenKind.KEYWORD) FontWeight.SemiBold else null),
                    token.start,
                    token.end,
                )
            }
        }
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.codeBackground)) {
        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                block.language.orEmpty(),
                style = typography.labelSmall,
                color = colors.ink.copy(alpha = COMMENT_ALPHA),
                modifier = Modifier.weight(1f),
            )
            val copyLabel = stringResource(R.string.chat_code_copy)
            Box(
                Modifier.clip(RoundedCornerShape(8.dp)).clickable { clipScope.launch { clipboard.copyText(block.code) } }.padding(6.dp),
            ) {
                Icon(AetherIcon.Copy.image, contentDescription = copyLabel, tint = colors.ink, modifier = Modifier.size(16.dp))
            }
        }
        Text(
            text = highlighted,
            style = typography.code,
            color = colors.ink,
            softWrap = false,
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
        )
    }
}

private val CODE_PAD = 3.dp
private val CODE_CORNER = 7.dp
private const val QUOTE_ALPHA = 0.82f
private const val COMMENT_ALPHA = 0.55f
private const val SPOILER_VEIL = 0.12f
private const val SPOILER_CYCLE_MILLIS = 2_400
private const val PARTICLE_AREA = 18f
private const val PARTICLE_MIN = 6
private const val PARTICLE_MAX = 160
private const val PARTICLE_SEED = 7919
private const val PARTICLE_DRIFT = 3f
private const val TWO_PI = 6.2831855f
