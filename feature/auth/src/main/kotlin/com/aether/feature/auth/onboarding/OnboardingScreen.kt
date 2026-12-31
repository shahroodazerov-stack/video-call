package com.aether.feature.auth.onboarding

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.BubbleSatellites
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.rememberFragileBubble
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.OtherWay
import kotlin.math.absoluteValue
import kotlinx.coroutines.launch

/**
 * What a newcomer should know, one bubble at a time.
 *
 * @param word floats inside the bubble in inflated letters
 * @param film thickness of the bubble's film in micrometres, which is all that makes one bronze and another violet
 */
enum class OnboardingPage(@StringRes val word: Int, @StringRes val title: Int, @StringRes val body: Int, val film: Float) {
    Privacy(R.string.onboarding_privacy_word, R.string.onboarding_privacy_title, R.string.onboarding_privacy_body, film = 0.46f),
    Speed(R.string.onboarding_speed_word, R.string.onboarding_speed_title, R.string.onboarding_speed_body, film = 0.33f),
    Craft(R.string.onboarding_craft_word, R.string.onboarding_craft_title, R.string.onboarding_craft_body, film = 0.62f),
    ;

    val isLast: Boolean get() = ordinal == entries.lastIndex
}

object OnboardingTestTags {
    const val ROOT = "onboarding"
    const val HERO_BUBBLE = "onboarding-hero-bubble"
    const val PAGER = "onboarding-pager"
    const val LINK_DEVICE = "onboarding-link-device"
    const val SKIP = "onboarding-skip"
    const val OWN_SERVER = "onboarding-own-server"
    const val PRIMARY = "onboarding-primary"
    const val INDICATOR = "onboarding-indicator"
    fun title(page: OnboardingPage) = "onboarding-title-${page.name}"
    fun bubble(page: OnboardingPage) = "$HERO_BUBBLE-${page.name}"
}

/**
 * The first thing anyone sees: a soap bubble as wide as the screen with a greeting inside. It dents, stretches and
 * bursts under the finger, and each page blows a new one.
 */
@Composable
fun OnboardingScreen(
    onGetStarted: () -> Unit,
    modifier: Modifier = Modifier,
    onLinkDevice: (() -> Unit)? = null,
    onOwnServer: (() -> Unit)? = null,
) {
    val pages = OnboardingPage.entries
    val pager = rememberPagerState { pages.size }
    val scope = rememberCoroutineScope()
    val motion = AetherTheme.motion
    val page = pages[pager.currentPage]
    Column(
        modifier
            .fillMaxSize()
            .background(AetherTheme.colors.canvas)
            .testTag(OnboardingTestTags.ROOT)
            .safeDrawingPadding(),
    ) {
        OtherWay(
            text = stringResource(R.string.onboarding_skip),
            onClick = onGetStarted,
            modifier = Modifier.align(Alignment.End).padding(horizontal = 12.dp).testTag(OnboardingTestTags.SKIP),
        )
        HorizontalPager(
            state = pager,
            modifier = Modifier.weight(1f).testTag(OnboardingTestTags.PAGER),
        ) { index ->
            Page(pages[index], pager)
        }
        PageBeads(pager, Modifier.align(Alignment.CenterHorizontally).padding(vertical = 18.dp))
        AetherButton(
            text = stringResource(if (page.isLast) R.string.onboarding_get_started else R.string.onboarding_next),
            onClick = {
                if (page.isLast) {
                    onGetStarted()
                } else {
                    scope.launch { pager.animateScrollToPage(pager.currentPage + 1, animationSpec = motion.swipeSnap()) }
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).testTag(OnboardingTestTags.PRIMARY),
        )
        if (onLinkDevice != null) {
            OtherWay(
                text = stringResource(R.string.onboarding_link_device),
                onClick = onLinkDevice,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 6.dp).testTag(OnboardingTestTags.LINK_DEVICE),
            )
        }
        if (onOwnServer != null) {
            OtherWay(
                text = stringResource(R.string.onboarding_own_server),
                onClick = onOwnServer,
                modifier = Modifier.align(Alignment.CenterHorizontally).testTag(OnboardingTestTags.OWN_SERVER),
            )
        }
        Box(Modifier.height(14.dp))
    }
}

@Composable
private fun Page(page: OnboardingPage, pager: PagerState) {
    val colors = AetherTheme.colors
    val bubble = rememberFragileBubble()
    val here = pager.settledPage == page.ordinal
    LaunchedEffect(here) { if (here) bubble.blow() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewport = maxHeight
        val size = minOf(maxWidth * BUBBLE_WIDTH, viewport * BUBBLE_HEIGHT).coerceIn(132.dp, 440.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Column(Modifier.fillMaxWidth().heightIn(min = viewport), verticalArrangement = Arrangement.SpaceBetween) {
                Box(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(vertical = 12.dp)
                        .graphicsLayer {
                            // It lags behind the page and gets smaller, as something further away does.
                            val away = pager.getOffsetDistanceInPages(page.ordinal).coerceIn(-1f, 1f)
                            translationX = -away * this.size.width * LAG
                            scaleX = 1f - away.absoluteValue * SHRINK
                            scaleY = scaleX
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    BubbleSatellites(around = size)
                    PlayBubble(
                        size = size,
                        seed = page.ordinal * 2.3f + 1f,
                        thickness = page.film,
                        bubble = bubble,
                        modifier = Modifier.testTag(OnboardingTestTags.bubble(page)),
                    ) {
                        SculptedText(
                            stringResource(page.word),
                            size = (size.value * WORD_SIZE).sp,
                            heading = false,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                }
                Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(page.title),
                        style = AetherTheme.typography.headline,
                        color = colors.ink,
                        modifier = Modifier.testTag(OnboardingTestTags.title(page)).semantics { heading() },
                    )
                    Text(stringResource(page.body), style = AetherTheme.typography.body, color = colors.inkSecondary)
                }
            }
        }
    }
}

/** One bead per page in its hollow; the current one has rolled out into a pearl. */
@Composable
private fun PageBeads(pager: PagerState, modifier: Modifier = Modifier) {
    val matter = AetherTheme.matter
    val description = stringResource(R.string.onboarding_page_indicator, pager.currentPage + 1, pager.pageCount)
    Row(
        modifier.testTag(OnboardingTestTags.INDICATOR).semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(pager.pageCount) { index ->
            val current = index == pager.currentPage
            val width by animateDpAsState(if (current) 30.dp else 12.dp, AetherTheme.motion.bubblePop(), label = "bead")
            Box(
                Modifier
                    .size(width = width.coerceAtLeast(8.dp), height = 12.dp)
                    .matter(if (current) matter.mine else matter.well, MatterShape.Bead),
            )
        }
    }
}

private const val BUBBLE_WIDTH = 0.86f
private const val BUBBLE_HEIGHT = 0.6f
private const val WORD_SIZE = 0.27f
private const val LAG = 0.24f
private const val SHRINK = 0.36f
