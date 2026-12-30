package com.aether.feature.auth.onboarding

import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.haptics.HapticEvent
import com.aether.core.designsystem.motion.AetherMotionScheme
import com.aether.core.designsystem.motion.LocalAetherMotion
import com.aether.core.designsystem.spatial.KintsugiOrb
import com.aether.core.designsystem.spatial.LocalSpatialLight
import com.aether.core.designsystem.spatial.SpatialLightMath
import com.aether.core.designsystem.spatial.SpatialLightState
import com.aether.core.designsystem.tactile.TactilePressSpec
import com.aether.core.designsystem.tactile.TactileSound
import com.aether.core.designsystem.tactile.aetherTactilePress
import com.aether.core.designsystem.theme.AetherColorScheme
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.wallpaper.AetherMeshGradient
import com.aether.feature.auth.R
import com.aether.feature.auth.ui.AuthQuietLink
import com.aether.feature.auth.ui.KintsugiGemColors
import com.aether.feature.auth.ui.resolveKintsugiGemColors
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The three value propositions of the onboarding carousel, in order. */
enum class OnboardingPage(@StringRes val eyebrow: Int, @StringRes val title: Int, @StringRes val body: Int) {
    Privacy(R.string.onboarding_privacy_eyebrow, R.string.onboarding_privacy_title, R.string.onboarding_privacy_body),
    Speed(R.string.onboarding_speed_eyebrow, R.string.onboarding_speed_title, R.string.onboarding_speed_body),
    Craft(R.string.onboarding_craft_eyebrow, R.string.onboarding_craft_title, R.string.onboarding_craft_body),
    ;

    val isLast: Boolean get() = ordinal == entries.lastIndex
}

object OnboardingTestTags {
    const val ROOT = "onboarding"
    const val HERO_ORB = "onboarding-hero-orb"
    const val PAGER = "onboarding-pager"
    const val LINK_DEVICE = "onboarding-link-device"
    const val SKIP = "onboarding-skip"
    const val PRIMARY = "onboarding-primary"
    const val INDICATOR = "onboarding-indicator"
    fun title(page: OnboardingPage) = "onboarding-title-${page.name}"
}

/**
 * Procedural mesh palettes per page, derived from the active theme so every palette (and a custom accent hue) gets a
 * matching backdrop: deep volcanic basalt plus the gemstone accent family of the page's story.
 */
object OnboardingMesh {
    fun colorsFor(page: OnboardingPage, colors: AetherColorScheme): ImmutableList<Color> = when (page) {
        OnboardingPage.Privacy -> persistentListOf(
            colors.canvas,
            colors.meshColors[1],
            colors.accent.copy(alpha = ACCENT_ALPHA),
            colors.canvas,
        )
        OnboardingPage.Speed -> persistentListOf(
            colors.canvas,
            colors.outgoingBubbleStart.copy(alpha = ACCENT_ALPHA),
            colors.meshColors[2],
            colors.outgoingBubbleEnd.copy(alpha = ACCENT_ALPHA),
        )
        OnboardingPage.Craft -> persistentListOf(
            colors.storyRingStart.copy(alpha = ACCENT_ALPHA),
            colors.canvas,
            colors.storyRingEnd.copy(alpha = ACCENT_ALPHA),
            colors.meshColors[3],
        )
    }

    private const val ACCENT_ALPHA = 0.42f
}

/**
 * Cinematic 3D «آتلیه فیروزه و بلور» onboarding: Smoked Volcanic Basalt atmospheric mesh with soft studio vignette,
 * sculpted interactive 3D Nishapur turquoise & brushed champagne-gold [KintsugiOrb] floating above a subtle caustic
 * reflection pool, calm editorial Persian typography, jewel page beads, and a hand-cut optical-crystal primary CTA.
 */
@Composable
fun OnboardingScreen(
    onGetStarted: () -> Unit,
    modifier: Modifier = Modifier,
    animateBackground: Boolean = true,
    onLinkDevice: (() -> Unit)? = null,
) {
    val pages = OnboardingPage.entries
    val pager = rememberPagerState { pages.size }
    val scope = rememberCoroutineScope()
    val motion = AetherTheme.motion
    val colors = AetherTheme.colors
    val fontScale = LocalDensity.current.fontScale
    val page = pages[pager.currentPage]
    val mesh = remember(page, colors) { OnboardingMesh.colorsFor(page, colors) }
    BoxWithConstraints(modifier.fillMaxSize().background(colors.canvas).testTag(OnboardingTestTags.ROOT)) {
        val compact = maxHeight < COMPACT_HEIGHT_THRESHOLD || fontScale > COMPACT_ORB_FONT_SCALE
        val heroSize = when {
            maxHeight < ULTRA_COMPACT_HEIGHT_THRESHOLD -> (maxHeight * 0.20f).coerceIn(72.dp, 104.dp)
            compact -> COMPACT_ORB_SIZE
            else -> HERO_ORB_SIZE
        }
        val ultraCompact = maxHeight < ULTRA_COMPACT_HEIGHT_THRESHOLD
        val verticalPad = if (ultraCompact) 8.dp else 12.dp
        val headerGap = if (compact) 4.dp else 16.dp
        val indicatorPad = if (ultraCompact) 8.dp else if (compact) 14.dp else 20.dp

        AetherMeshGradient(Modifier.fillMaxSize(), colors = mesh, animate = animateBackground)
        OnboardingStudioVignette(colors = colors)
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp, vertical = verticalPad)) {
            OnboardingHeader(onSkip = onGetStarted)
            Spacer(Modifier.height(headerGap))
            OnboardingHeroOrb(
                page = page,
                orbSize = heroSize,
                floorHeight = if (ultraCompact) 8.dp else 22.dp,
                animate = animateBackground,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f).testTag(OnboardingTestTags.PAGER),
            ) { index ->
                OnboardingPageContent(pages[index], revealed = pager.settledPage == index)
            }
            PageIndicator(
                pager = pager,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = indicatorPad),
            )
            AetherCrystalButton(
                text = stringResource(if (page.isLast) R.string.onboarding_get_started else R.string.onboarding_next),
                onClick = {
                    if (page.isLast) {
                        onGetStarted()
                    } else {
                        scope.launch { pager.animateScrollToPage(pager.currentPage + 1, animationSpec = motion.swipeSnap()) }
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(OnboardingTestTags.PRIMARY),
            )
            if (onLinkDevice != null) {
                Spacer(Modifier.height(if (ultraCompact) 2.dp else 8.dp))
                AuthQuietLink(
                    text = stringResource(R.string.onboarding_link_device),
                    onClick = onLinkDevice,
                    color = colors.inkSecondary,
                    style = AetherTheme.typography.label,
                    modifier = Modifier.fillMaxWidth().testTag(OnboardingTestTags.LINK_DEVICE),
                )
            }
        }
    }
}

@Composable
private fun OnboardingHeader(onSkip: () -> Unit) {
    val colors = AetherTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.onboarding_brand_name),
            style = AetherTheme.typography.titleSmall,
            color = if (colors.isDark) colors.specularHighlight.copy(alpha = 0.88f) else colors.ink.copy(alpha = 0.84f),
        )
        AuthQuietLink(
            text = stringResource(R.string.onboarding_skip),
            onClick = onSkip,
            color = colors.inkSecondary,
            style = AetherTheme.typography.label,
            modifier = Modifier.testTag(OnboardingTestTags.SKIP),
        )
    }
}

@Composable
private fun OnboardingStudioVignette(colors: AetherColorScheme) {
    Canvas(Modifier.fillMaxSize()) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val topAlpha = if (colors.isDark) DARK_TOP_SCRIM_ALPHA else LIGHT_TOP_SCRIM_ALPHA
        val bottomAlpha = if (colors.isDark) DARK_BOTTOM_SCRIM_ALPHA else LIGHT_BOTTOM_SCRIM_ALPHA
        drawRect(
            brush = Brush.verticalGradient(
                0.0f to colors.canvas.copy(alpha = topAlpha),
                0.38f to Color.Transparent,
                0.76f to colors.canvas.copy(alpha = bottomAlpha * 0.85f),
                1.0f to colors.canvas.copy(alpha = bottomAlpha),
            ),
        )
        if (colors.isDark) {
            val spotlightCenter = Offset(size.width * 0.5f, size.height * 0.28f)
            val spotlightRadius = size.width * 0.78f
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to colors.causticGlow.copy(alpha = 0.14f),
                    0.55f to colors.surfaceElevated.copy(alpha = 0.08f),
                    1.0f to Color.Transparent,
                    center = spotlightCenter,
                    radius = spotlightRadius.coerceAtLeast(1f),
                ),
                radius = spotlightRadius,
                center = spotlightCenter,
            )
        }
    }
}

@Composable
private fun OnboardingHeroOrb(
    page: OnboardingPage,
    orbSize: Dp,
    floorHeight: Dp,
    animate: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val motion = AetherTheme.motion
    val light = if (eco) SpatialLightState.StudioDefault else LocalSpatialLight.current
    val allowMotion = animate && !motion.reducedMotion && !eco

    val hoverOffsetDp = if (allowMotion) {
        val transition = rememberInfiniteTransition(label = "onboardingOrbHover")
        val offset by transition.animateFloat(
            initialValue = -HOVER_AMPLITUDE_DP,
            targetValue = HOVER_AMPLITUDE_DP,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = HOVER_PERIOD_MILLIS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "onboardingOrbHoverY",
        )
        offset
    } else {
        0f
    }

    val targetGem = remember(page, colors) { heroGemColorsFor(page, colors) }
    val primaryColor by animateColorAsState(targetGem.primary, motion.fade(), label = "heroOrbPrimary")
    val deepColor by animateColorAsState(targetGem.deep, motion.fade(), label = "heroOrbDeep")
    val goldColor by animateColorAsState(targetGem.gold, motion.fade(), label = "heroOrbGold")
    val frozenMotion = remember { AetherMotionScheme(animatorDurationScale = 0f) }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(orbSize)
                .graphicsLayer { translationY = hoverOffsetDp.dp.toPx() }
                .aetherTactilePress(
                    enabled = true,
                    spec = HeroOrbTactileSpec,
                    causticColor = colors.causticGlow,
                )
                .testTag(OnboardingTestTags.HERO_ORB),
            contentAlignment = Alignment.Center,
        ) {
            if (animate) {
                KintsugiOrb(
                    modifier = Modifier.fillMaxSize(),
                    primaryColor = primaryColor,
                    deepColor = deepColor,
                    goldColor = goldColor,
                    showOrbitalRing = true,
                    interactiveTilt = !eco,
                )
            } else {
                // Keep the brushed champagne-gold orbital ring visible while freezing infinite ticks for tests/goldens.
                CompositionLocalProvider(LocalAetherMotion provides frozenMotion) {
                    KintsugiOrb(
                        modifier = Modifier.fillMaxSize(),
                        primaryColor = primaryColor,
                        deepColor = deepColor,
                        goldColor = goldColor,
                        showOrbitalRing = true,
                        interactiveTilt = false,
                    )
                }
            }
        }
        if (!eco) {
            CausticFloorReflection(
                primaryColor = primaryColor,
                goldColor = goldColor,
                light = light,
                width = orbSize * FLOOR_WIDTH_RATIO,
                height = floorHeight,
                hoverProgress = (hoverOffsetDp + HOVER_AMPLITUDE_DP) / (HOVER_AMPLITUDE_DP * 2f),
            )
        }
    }
}

@Composable
private fun CausticFloorReflection(
    primaryColor: Color,
    goldColor: Color,
    light: SpatialLightState,
    width: Dp,
    height: Dp,
    hoverProgress: Float,
) {
    Canvas(Modifier.size(width = width, height = height)) {
        val (dx, _) = SpatialLightMath.causticOffset(light, maxShiftPx = 10.dp.toPx())
        val scale = 0.88f + hoverProgress.coerceIn(0f, 1f) * 0.14f
        val rx = (size.width * 0.5f * scale).coerceAtLeast(1f)
        val center = Offset(size.width * 0.5f + dx, size.height * 0.5f)
        drawOval(
            brush = Brush.radialGradient(
                0.0f to lerp(primaryColor, goldColor, 0.22f).copy(alpha = 0.30f),
                0.48f to primaryColor.copy(alpha = 0.13f),
                1.0f to Color.Transparent,
                center = center,
                radius = rx,
            ),
            topLeft = Offset(center.x - rx, 0f),
            size = Size(rx * 2f, size.height),
        )
    }
}

private fun heroGemColorsFor(page: OnboardingPage, colors: AetherColorScheme): KintsugiGemColors = when (page) {
    OnboardingPage.Privacy -> resolveKintsugiGemColors(colors, secondaryAccent = colors.causticGlow, blendRatio = 0.36f)
    OnboardingPage.Speed -> resolveKintsugiGemColors(colors, secondaryAccent = colors.online, blendRatio = 0.30f)
    OnboardingPage.Craft -> resolveKintsugiGemColors(colors, secondaryAccent = colors.storyRingEnd, blendRatio = 0.44f)
}

@Composable
private fun OnboardingPageContent(page: OnboardingPage, revealed: Boolean) {
    val typography = AetherTheme.typography
    val colors = AetherTheme.colors
    val eyebrowColor = if (colors.isDark) colors.specularHighlight else colors.alert
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportHeight = maxHeight
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = viewportHeight)
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.Bottom,
            ) {
                RevealText(stringResource(page.eyebrow), typography.label.copy(color = eyebrowColor), revealed, order = 0)
                Spacer(Modifier.height(10.dp))
                RevealText(
                    stringResource(page.title),
                    typography.display.copy(color = colors.ink),
                    revealed,
                    order = 1,
                    modifier = Modifier.testTag(OnboardingTestTags.title(page)).semantics { heading() },
                )
                Spacer(Modifier.height(12.dp))
                RevealText(stringResource(page.body), typography.body.copy(color = colors.inkSecondary), revealed, order = 2)
            }
        }
    }
}

/**
 * Spring typography reveal: the line fades in while rising [RISE] onto its baseline, staggered by [order]. Under
 * reduced motion the motion scheme hands back a snap, so the text simply appears.
 */
@Composable
private fun RevealText(text: String, style: TextStyle, revealed: Boolean, order: Int, modifier: Modifier = Modifier) {
    val motion = AetherTheme.motion
    val progress = remember { Animatable(if (motion.reducedMotion) 1f else 0f) }
    LaunchedEffect(revealed, motion.reducedMotion) {
        if (!revealed) return@LaunchedEffect
        if (!motion.reducedMotion) delay(order * STAGGER_MILLIS)
        progress.animateTo(1f, motion.heroTransition())
    }
    val rise = with(LocalDensity.current) { RISE.toPx() }
    Text(
        text = text,
        style = style,
        modifier = modifier.graphicsLayer {
            alpha = progress.value
            translationY = (1f - progress.value) * rise
        },
    )
}

@Composable
private fun PageIndicator(pager: PagerState, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val description = stringResource(R.string.onboarding_page_indicator, pager.currentPage + 1, pager.pageCount)
    Row(
        modifier.testTag(OnboardingTestTags.INDICATOR).semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(pager.pageCount) { index ->
            val selected = index == pager.currentPage
            val dotSize by animateDpAsState(
                targetValue = if (selected) 11.dp else 8.dp,
                animationSpec = AetherTheme.motion.swipeSnap(),
                label = "dot-size",
            )
            val fill by animateColorAsState(
                targetValue = if (selected) colors.causticGlow else colors.surfaceElevated,
                animationSpec = AetherTheme.motion.fade(),
                label = "dot-color",
            )
            val rim by animateColorAsState(
                targetValue = if (selected) colors.specularHighlight else colors.hairline,
                animationSpec = AetherTheme.motion.fade(),
                label = "dot-rim",
            )
            Canvas(Modifier.size(if (selected) 18.dp else 12.dp)) {
                val radius = dotSize.toPx() * 0.5f
                val center = Offset(size.width * 0.5f, size.height * 0.5f)
                if (selected && !eco) {
                    val glowRadius = (radius * 1.9f).coerceAtLeast(1f)
                    drawCircle(
                        brush = Brush.radialGradient(
                            0.0f to colors.causticGlow.copy(alpha = 0.42f),
                            1.0f to Color.Transparent,
                            center = center,
                            radius = glowRadius,
                        ),
                        radius = glowRadius,
                        center = center,
                    )
                }
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to if (selected) lerp(fill, Color.White, 0.46f) else fill,
                        0.68f to fill,
                        1.0f to lerp(fill, colors.canvas, 0.40f),
                        center = Offset(center.x - radius * 0.25f, center.y - radius * 0.28f),
                        radius = (radius * 1.45f).coerceAtLeast(1f),
                    ),
                    radius = radius,
                    center = center,
                )
                drawCircle(
                    color = rim.copy(alpha = if (selected) 0.72f else 0.55f),
                    radius = (radius - 0.5.dp.toPx()).coerceAtLeast(1f),
                    center = center,
                    style = Stroke(width = 0.9.dp.toPx()),
                )
            }
        }
    }
}

private val HeroOrbTactileSpec = TactilePressSpec(
    pressedScale = 0.94f,
    maxTiltDegrees = 7.0f,
    rippleMaxRadiusDp = 160f,
    hapticEvent = HapticEvent.OrbLift,
    sound = TactileSound.SoftChime,
)

private val HERO_ORB_SIZE = 188.dp
private val COMPACT_ORB_SIZE = 116.dp
private val COMPACT_HEIGHT_THRESHOLD = 700.dp
private val ULTRA_COMPACT_HEIGHT_THRESHOLD = 580.dp
private const val COMPACT_ORB_FONT_SCALE = 1.4f
private const val FLOOR_WIDTH_RATIO = 0.74f
private const val HOVER_AMPLITUDE_DP = 5f
private const val HOVER_PERIOD_MILLIS = 4_200
private val RISE = 24.dp
private const val STAGGER_MILLIS = 90L
private const val DARK_TOP_SCRIM_ALPHA = 0.48f
private const val LIGHT_TOP_SCRIM_ALPHA = 0.22f
private const val DARK_BOTTOM_SCRIM_ALPHA = 0.92f
private const val LIGHT_BOTTOM_SCRIM_ALPHA = 0.86f
