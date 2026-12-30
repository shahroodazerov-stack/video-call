package com.aether.core.designsystem.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.core.designsystem.adaptive.AetherEmptyDetail
import com.aether.core.designsystem.audio.AetherAudioScrubber
import com.aether.core.designsystem.audio.AetherVoiceRecorderWaveform
import com.aether.core.designsystem.audio.PlaybackSpeed
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AetherGroupAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.StoryRingState
import com.aether.core.designsystem.bubble.AetherBubbleSurface
import com.aether.core.designsystem.bubble.AetherMessageBubble
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.MessageBubbleUiModel
import com.aether.core.designsystem.bubble.ReplyQuote
import com.aether.core.designsystem.controls.AetherBadge
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherSlider
import com.aether.core.designsystem.controls.AetherSwitch
import com.aether.core.designsystem.controls.BubbleLoader
import com.aether.core.designsystem.controls.BubbleMenu
import com.aether.core.designsystem.controls.BubbleMenuItem
import com.aether.core.designsystem.controls.ButtonRole
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.TypingBubbles
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.icon.AnimatedMessageTick
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.matter.matter
import com.aether.core.designsystem.matter.soapBubble
import com.aether.core.designsystem.physics.BubblePool
import com.aether.core.designsystem.physics.PoolBubble
import com.aether.core.designsystem.placeholder.ChatListItemSkeleton
import com.aether.core.designsystem.placeholder.ConversationSkeleton
import com.aether.core.designsystem.placeholder.ShimmerHost
import com.aether.core.designsystem.placeholder.ThumbHashBytes
import com.aether.core.designsystem.placeholder.ThumbHashImage
import com.aether.core.designsystem.sheet.AetherBottomSheet
import com.aether.core.designsystem.sheet.AetherMessageActionOverlay
import com.aether.core.designsystem.sheet.MessageAction
import com.aether.core.designsystem.sheet.SheetDetent
import com.aether.core.designsystem.sheet.rememberAetherSheetState
import com.aether.core.designsystem.status.AetherNetworkStatusPill
import com.aether.core.designsystem.status.NetworkPillStatus
import com.aether.core.designsystem.status.NetworkPillUiState
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.core.designsystem.wallpaper.AetherChatWallpaper
import com.aether.core.designsystem.wallpaper.FilmWallpaper
import java.util.Base64
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Every core component showcased by [DesignSystemCatalog] and covered by the screenshot suite. */
enum class CatalogComponent(val title: String) {
    Palette("نقش‌های رنگ"),
    Typography("نوشتار و قلم"),
    Icons("نشانه‌ها"),
    MessageTicks("نشان‌های تحویل"),
    MessageBubbles("حباب‌های پیام"),
    Avatars("نمایه و حلقه داستان"),
    Sculpted("نوشته‌های برجسته"),
    Controls("دکمه و کلید"),
    Pool("استخر حباب‌ها"),
    Menu("فهرست حبابی"),
    NetworkStatus("نشان وضعیت شبکه"),
    AudioScrubber("پخش‌کننده پیام صوتی"),
    VoiceRecorder("موج زنده ضبط صدا"),
    Skeletons("پیکره بارگذاری"),
    ThumbHashPlaceholder("پیش‌نمایش تار نگاره"),
    Materials("جنس‌ها"),
    Wallpaper("پس‌زمینه گفتگو"),
    BottomSheet("برگه پایینی"),
    ActionOverlay("فهرست کارهای پیام"),
    EmptyDetail("بخش گفتگوی خالی"),
}

/** Pure Persian sample copy exercising RTL shaping and Vazirmatn numerals. */
@Immutable
data class CatalogSamples(
    val incomingName: String,
    val incomingTop: String,
    val incomingBottom: String,
    val outgoingTop: String,
    val outgoingLong: String,
    val outgoingShort: String,
    val typeSample: String,
    val sheetTitle: String,
    val sheetBody: String,
    val people: ImmutableList<String>,
) {
    companion object {
        val Persian = CatalogSamples(
            incomingName = "سارا",
            incomingTop = "امشب هنوز سر قراریم؟",
            incomingBottom = "همون جای همیشگی؟ 🌙",
            outgoingTop = "آره حتماً!",
            outgoingLong = "ساعت هشت اونجام — از مسیر دورتر میام چون پل بسته است",
            outgoingShort = "باشه",
            typeSample = "آرامش و خوانایی کامل ۰۱۲۳۴۵۶۷۸۹",
            sheetTitle = "هم‌رسانی با",
            sheetBody = "برای باز شدن کامل به بالا بکشید",
            people = persistentListOf("سارا رضایی", "آرش کریمی", "مریم نوری", "سهراب راد", "نیلوفر مهر"),
        )

        val English = Persian
        val Arabic = Persian

        fun forLanguage(@Suppress("UNUSED_PARAMETER") language: String): CatalogSamples = Persian
    }
}

/** Sample copy in Pure Persian. */
@Composable
fun rememberCatalogSamples(): CatalogSamples {
    val language = LocalConfiguration.current.locales[0].language
    return remember(language) { CatalogSamples.forLanguage(language) }
}

/**
 * Developer catalog of every Aether component, rendered with the ambient theme. Host it inside `AetherTheme` (e.g.
 * from a debug settings entry) to eyeball palettes, RTL and font scaling on a real device.
 */
@Composable
fun DesignSystemCatalog(
    modifier: Modifier = Modifier,
    components: ImmutableList<CatalogComponent> = CatalogComponent.entries.toImmutableList(),
    contentPadding: PaddingValues = PaddingValues(16.dp),
) {
    val colors = AetherTheme.colors
    LazyColumn(
        modifier = modifier.fillMaxSize().background(colors.canvas),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        items(components, key = { it.name }) { component ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(component.title, style = AetherTheme.typography.title, color = colors.ink)
                CatalogComponentSample(component)
            }
        }
    }
}

/** Renders the canonical sample for one [component]; also the unit rendered by each screenshot test. */
@Composable
fun CatalogComponentSample(component: CatalogComponent, modifier: Modifier = Modifier) {
    val samples = rememberCatalogSamples()
    Box(modifier.fillMaxWidth()) {
        when (component) {
            CatalogComponent.Palette -> PaletteSample()
            CatalogComponent.Typography -> TypographySample(samples)
            CatalogComponent.Icons -> IconsSample()
            CatalogComponent.MessageTicks -> TicksSample()
            CatalogComponent.MessageBubbles -> BubblesSample(samples)
            CatalogComponent.Avatars -> AvatarsSample(samples)
            CatalogComponent.Sculpted -> SculptedSample()
            CatalogComponent.Controls -> ControlsSample()
            CatalogComponent.Pool -> PoolSample(samples)
            CatalogComponent.Menu -> MenuSample()
            CatalogComponent.NetworkStatus -> NetworkSample()
            CatalogComponent.AudioScrubber -> AudioSample()
            CatalogComponent.VoiceRecorder -> RecorderSample()
            CatalogComponent.Skeletons -> SkeletonSample()
            CatalogComponent.ThumbHashPlaceholder -> ThumbHashSample()
            CatalogComponent.Materials -> MaterialsSample()
            CatalogComponent.Wallpaper -> WallpaperSample()
            CatalogComponent.BottomSheet -> SheetSample(samples)
            CatalogComponent.ActionOverlay -> OverlaySample(samples)
            CatalogComponent.EmptyDetail -> Box(Modifier.fillMaxWidth().height(160.dp)) { AetherEmptyDetail() }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PaletteSample() {
    val c = AetherTheme.colors
    val roles = listOf(
        "پس‌زمینه" to c.canvas, "لایه" to c.surface, "برجسته" to c.surfaceElevated, "نوشته" to c.ink,
        "تأکید" to c.accent, "ارسالی" to c.outgoingBubble, "کنترل" to c.control,
        "دریافتی" to c.incomingBubble, "خوانده‌شده" to c.tickRead, "هشدار" to c.alert, "خطا" to c.error,
        "برخط" to c.online,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        roles.forEach { (name, color) ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(c.hairline).padding(1.dp)) {
                    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(11.dp)).background(color))
                }
                Text(name, style = AetherTheme.typography.caption, color = c.inkSecondary)
            }
        }
    }
}

@Composable
private fun TypographySample(samples: CatalogSamples) {
    val t = AetherTheme.typography
    val styles: List<Pair<String, TextStyle>> = listOf(
        "نمایشی" to t.display, "سرتیتر" to t.headline, "عنوان" to t.title, "متن" to t.body,
        "برچسب" to t.label, "زیرنویس" to t.caption, "زمان ۱۲:۴۵" to t.timestamp, "تماس ۰۱:۲۳:۴۵" to t.callTimer,
        "امنیتی ۳۱۲۴۵ ۷۸۰۱۲" to t.safetyNumber,
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        styles.forEach { (name, style) ->
            Text("$name · ${samples.typeSample}", style = style, color = AetherTheme.colors.ink, maxLines = 1)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IconsSample() {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AetherIcon.entries.forEach { icon ->
            Icon(AetherIcons.vector(icon), contentDescription = icon.name, tint = AetherTheme.colors.ink)
        }
    }
}

@Composable
private fun TicksSample() {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        MessageTickStatus.entries.forEach { status ->
            Box(Modifier.clip(CircleShape).background(AetherTheme.colors.outgoingBubble).padding(8.dp)) {
                AnimatedMessageTick(status, contentDescription = status.name)
            }
        }
    }
}

@Composable
private fun BubblesSample(s: CatalogSamples) {
    Column {
        AetherMessageBubble(MessageBubbleUiModel("1", s.incomingTop, false, "21:04", ClusterPosition.Top))
        AetherMessageBubble(MessageBubbleUiModel("2", s.incomingBottom, false, "21:04", ClusterPosition.Bottom))
        AetherMessageBubble(
            MessageBubbleUiModel(
                id = "3",
                text = s.outgoingTop,
                isOutgoing = true,
                timestamp = "21:05",
                position = ClusterPosition.Top,
                tickStatus = MessageTickStatus.Read,
                replyQuote = ReplyQuote(s.incomingName, s.incomingTop),
            ),
        )
        AetherMessageBubble(MessageBubbleUiModel("4", s.outgoingLong, true, "21:05", ClusterPosition.Middle, MessageTickStatus.Delivered))
        AetherMessageBubble(MessageBubbleUiModel("5", s.outgoingShort, true, "21:06", ClusterPosition.Bottom, MessageTickStatus.Sent))
    }
}

@Composable
private fun AvatarsSample(s: CatalogSamples) {
    val people = s.people.mapIndexed { index, name ->
        AvatarUiModel(
            id = "user-$index",
            displayName = name,
            imageUrl = null,
            isOnline = index % 2 == 0,
            story = StoryRingState.entries[index % StoryRingState.entries.size],
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        people.take(4).forEach { AetherAvatar(it, size = 56.dp) }
        AetherGroupAvatar(people.toImmutableList(), size = 56.dp)
    }
}

@Composable
private fun SculptedSample() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SculptedText("گفتگوها")
        SculptedText("۱۲:۴۵", size = 34.sp, matter = AetherTheme.matter.danger)
    }
}

@Composable
private fun ControlsSample() {
    var on by remember { mutableStateOf(true) }
    var amount by remember { mutableFloatStateOf(0.4f) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            PebbleStyle.entries.forEachIndexed { index, style ->
                AetherPebble(onClick = {}, contentDescription = style.name, style = style, seed = index.toFloat()) {
                    Icon(AetherIcons.vector(AetherIcon.Calls), contentDescription = null)
                }
            }
        }
        AetherButton("شروع کن", onClick = {}, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AetherQuietButton("بعداً", onClick = {})
            AetherButton("حذف", onClick = {}, role = ButtonRole.Danger)
            AetherButton("ناموجود", onClick = {}, enabled = false)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            AetherSwitch(on, { on = it })
            AetherSwitch(!on, { on = !it })
            AetherBadge(count = 1)
            AetherBadge(count = 42)
            AetherBadge(count = 1_000, quiet = true)
            TypingBubbles()
            BubbleLoader(AetherTheme.colors.ink)
        }
        AetherSlider(amount, { amount = it }, steps = 4)
    }
}

@Composable
private fun PoolSample(s: CatalogSamples) {
    val bubbles = remember(s) { s.people.mapIndexed { index, name -> PoolBubble(name, 1f - index * 0.2f) }.toImmutableList() }
    BubblePool(bubbles, onClick = {}, modifier = Modifier.fillMaxWidth().height(170.dp)) { name, diameter, press ->
        AetherAvatar(AvatarUiModel(id = name, displayName = name), size = diameter, press = press)
    }
}

@Composable
private fun MenuSample() {
    val items = persistentListOf(
        BubbleMenuItem("chat", "گفتگوی تازه", AetherIcons.vector(AetherIcon.Chats)),
        BubbleMenuItem("group", "گروه تازه", AetherIcons.vector(AetherIcon.Communities)),
    )
    BubbleMenu(expanded = true, items = items, onPick = {})
}

@Composable
private fun NetworkSample() {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NetworkPillStatus.entries.filter { it.isVisible }.forEach { status ->
            AetherNetworkStatusPill(NetworkPillUiState(status, queuedCount = if (status == NetworkPillStatus.Offline) 3 else 0))
        }
    }
}

private val SampleWaveform: ImmutableList<Float> = List(96) { i ->
    val t = i / 96f
    (0.25f + 0.65f * abs(sin(t * PI * 5).toFloat()) * (0.55f + 0.45f * sin(t * PI * 13).toFloat().let(::abs))).coerceIn(0f, 1f)
}.toImmutableList()

@Composable
private fun AudioSample() {
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        listOf(false, true).forEach { outgoing ->
            AetherBubbleSurface(ClusterPosition.Single, outgoing, Modifier.fillMaxWidth()) {
                AetherAudioScrubber(
                    samples = SampleWaveform,
                    progress = if (outgoing) 0.7f else 0.35f,
                    isPlaying = outgoing,
                    speed = if (outgoing) PlaybackSpeed.Fast else PlaybackSpeed.Normal,
                    durationLabel = if (outgoing) "1:05" else "0:42",
                    onPlayPause = {},
                    onSeek = {},
                    onSpeedChange = {},
                    isOutgoing = outgoing,
                )
            }
        }
    }
}

@Composable
private fun RecorderSample() {
    AetherVoiceRecorderWaveform(amplitudes = SampleWaveform.take(60).toImmutableList(), modifier = Modifier.fillMaxWidth())
}

@Composable
private fun SkeletonSample() {
    Column {
        ShimmerHost {
            ChatListItemSkeleton()
            ChatListItemSkeleton()
        }
        ConversationSkeleton(rows = 3)
    }
}

private val SampleThumbHash = ThumbHashBytes(Base64.getDecoder().decode("4PcFnJqIiIiAiIeHeHeAhweoiA=="))

@Composable
private fun ThumbHashSample() {
    ThumbHashImage(
        hash = SampleThumbHash,
        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(18.dp)),
        contentDescription = null,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MaterialsSample() {
    val matter = AetherTheme.matter
    val all = listOf(
        matter.mine,
        matter.theirs,
        matter.tray,
        matter.control,
        matter.raised,
        matter.well,
        matter.danger,
        matter.accept,
        matter.dormant,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        all.forEach { Spacer(Modifier.size(96.dp, 64.dp).matter(it, MatterShape.Tray)) }
        Spacer(Modifier.size(120.dp).soapBubble(flowing = true))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WallpaperSample() {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FilmWallpaper.entries.forEach { film ->
            AetherChatWallpaper(
                settings = WallpaperSettings(film = film),
                modifier = Modifier.size(84.dp, 150.dp).clip(RoundedCornerShape(18.dp)),
            )
        }
    }
}

@Composable
private fun SheetSample(s: CatalogSamples) {
    val state = rememberAetherSheetState(initial = SheetDetent.Half)
    Box(Modifier.fillMaxWidth().height(320.dp).clip(RoundedCornerShape(24.dp))) {
        AetherChatWallpaper(settings = WallpaperSettings(film = FilmWallpaper.Aurora))
        AetherBottomSheet(state = state, onDismissRequest = {}) {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                Text(s.sheetTitle, style = AetherTheme.typography.title, color = AetherTheme.colors.ink)
                Text(s.sheetBody, style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
            }
        }
    }
}

private val SampleReactions = persistentListOf("❤️", "😂", "😮", "😢", "🙏", "👍")

@Composable
private fun OverlaySample(s: CatalogSamples) {
    val actions = persistentListOf(
        MessageAction("reply", "پاسخ", AetherIcon.Reply),
        MessageAction("forward", "بازارسال", AetherIcon.Forward),
        MessageAction("copy", "رونوشت", AetherIcon.Copy),
        MessageAction("pin", "سنجاق", AetherIcon.Pin),
        MessageAction("delete", "حذف", AetherIcon.Delete, destructive = true),
    )
    val model = MessageBubbleUiModel("o", s.outgoingTop, true, "21:05", ClusterPosition.Single, MessageTickStatus.Read)
    var anchor by remember { mutableStateOf<Rect?>(null) }
    Box(Modifier.fillMaxWidth().height(440.dp).clip(RoundedCornerShape(24.dp)).background(AetherTheme.colors.canvas)) {
        Box(
            Modifier.align(Alignment.Center).width(220.dp).padding(horizontal = 8.dp)
                .onGloballyPositioned { anchor = it.boundsInWindow() },
        ) { AetherMessageBubble(model.copy(id = "anchor")) }
        anchor?.let { bounds ->
            AetherMessageActionOverlay(
                visible = true,
                anchorBounds = bounds,
                isOutgoing = true,
                reactions = SampleReactions,
                actions = actions,
                onReaction = {},
                onAction = {},
                onDismiss = {},
                selectedReaction = SampleReactions.first(),
            ) { Box(Modifier.width(bounds.width.toDp())) { AetherMessageBubble(model) } }
        }
    }
}

@Composable
private fun Float.toDp() = with(LocalDensity.current) { this@toDp.toDp() }
