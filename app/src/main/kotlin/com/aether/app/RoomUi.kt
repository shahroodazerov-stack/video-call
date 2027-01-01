@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package com.aether.app

import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.avatar.PersonBubble
import com.aether.core.designsystem.bubble.AetherMessageBubble
import com.aether.core.designsystem.bubble.ClusterPosition
import com.aether.core.designsystem.bubble.MessageBubbleUiModel
import com.aether.core.designsystem.controls.AetherPebble
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherSwitch
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.BackPebble
import com.aether.core.designsystem.controls.PebbleStyle
import com.aether.core.designsystem.controls.SectionTitle
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.MessageTickStatus
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.ProvideStudioLight
import com.aether.core.designsystem.matter.SculptedText
import com.aether.core.designsystem.physics.BubblePool
import com.aether.core.designsystem.physics.PoolBubble
import com.aether.core.designsystem.scaffold.AetherPage
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.auth.ui.AuthPage
import com.aether.feature.auth.ui.AuthTextField
import com.aether.feature.auth.ui.Body
import com.aether.feature.auth.ui.OtherWay
import com.aether.feature.auth.ui.PeekPebble
import com.aether.feature.auth.ui.PrimaryButton
import com.aether.feature.auth.ui.Problem
import com.aether.feature.auth.ui.Title
import com.aether.feature.calls.ui.CallControlButton
import com.aether.feature.calls.ui.CallGlyph
import com.aether.feature.calls.ui.HangUpButton
import com.aether.feature.calls.ui.LocalOverVideo
import com.aether.feature.home.model.ChatKind
import com.aether.feature.home.model.ChatPreview
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.PreviewKind
import com.aether.feature.home.ui.ChatRow
import kotlinx.collections.immutable.toImmutableList
import org.json.JSONArray
import org.json.JSONObject

/** The room transport publishes state, never markup. All controls are the application's Compose UI. */
class RoomUi(private val host: RoomActivity, private val engine: WebView) {
    private var state by mutableStateOf(JSONObject())
    private var menu by mutableStateOf(false)
    private var search by mutableStateOf(false)

    init {
        host.enableEdgeToEdge()
        host.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                AetherTheme {
                    ProvideStudioLight {
                        Box(Modifier.fillMaxSize().background(AetherTheme.colors.canvas)) {
                            AndroidView(factory = { engine }, modifier = Modifier.fillMaxSize())
                            val s = state
                            val call = s.optJSONObject("call")
                            when {
                                call != null -> AetherTheme(palette = AetherPalette.Night) { Calling(call) }
                                !s.optBoolean("ready") -> Box(
                                    Modifier.fillMaxSize().background(AetherTheme.colors.canvas),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    SculptedText("پیام‌رسان", size = 38.sp)
                                }
                                s.optInt("id") == 0 -> SignIn(s)
                                menu -> Preferences(s)
                                s.has("peer") -> Conversation(s)
                                else -> Directory(s)
                            }
                        }
                        BackHandler {
                            when {
                                state.has("call") -> host.roomBack()
                                menu -> menu = false
                                search -> search = false
                                else -> host.roomBack()
                            }
                        }
                    }
                }
            }
        }
    }

    fun update(data: JSONObject) {
        state = data
    }

    private fun action(kind: String, value: String = "") {
        engine.evaluateJavascript("window.act && window.act(" + JSONObject.quote(kind) + "," + JSONObject.quote(value) + ")", null)
    }

    @Composable
    private fun SignIn(s: JSONObject) {
        val step = s.optInt("step")
        var value by remember(step) { mutableStateOf(s.optString("initial")) }
        var reveal by remember(step) { mutableStateOf(false) }
        val busy = s.optBoolean("busy")
        val error = s.optString("error")
        val title = listOf("شمارهٔ سرور", "گذرواژه", "نام شما")[step]
        val valid = if (step == 0) value.length == 6 else value.isNotBlank()
        val submit = { if (valid && !busy) action("join", value) }
        AuthPage(onBack = if (step == 0) null else ({ action("startBack") }), error = error.ifBlank { null }) {
            Title(title)
            Body(s.optString("hint"))
            AuthTextField(
                value = value,
                onValueChange = { input ->
                    value = if (step == 2) input.take(40) else input.filter(Char::isDigit).take(if (step == 0) 6 else 24)
                },
                label = title,
                fieldTag = "room-step-" + step,
                keyboardOptions = KeyboardOptions(
                    keyboardType = when (step) {
                        0 -> KeyboardType.Number
                        1 -> KeyboardType.NumberPassword
                        else -> KeyboardType.Text
                    },
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                textDirection = if (step == 2) TextDirection.Content else TextDirection.Ltr,
                visualTransformation = if (step == 1 && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
                trailingContent = if (step == 1) ({ PeekPebble(reveal, { reveal = !reveal }) }) else null,
            )
            if (error.isNotBlank()) Problem(error, "room-error")
            PrimaryButton(if (step == 2) "ورود به سرور" else "ادامه", valid && !busy, "room-join", submit, busy)
            if (step == 0) OtherWay("حساب پیشین", { action("classic") }, Modifier.align(Alignment.CenterHorizontally))
        }
    }

    @Composable
    private fun Tool(icon: AetherIcon, label: String, clicked: () -> Unit) {
        AetherPebble(onClick = clicked, contentDescription = label, size = 46.dp) {
            Icon(icon.image, contentDescription = null, modifier = Modifier.size(24.dp))
        }
    }

    private fun JSONObject.avatar() = AvatarUiModel(optString("id"), optString("name"), isOnline = optInt("online") == 1)

    @Composable
    private fun Directory(s: JSONObject) {
        var query by remember { mutableStateOf("") }
        val raw = s.optJSONArray("p") ?: JSONArray()
        val people = (0 until raw.length()).map { raw.getJSONObject(it) }
            .filter { !search || it.optString("name").contains(query, true) }
            .sortedByDescending { it.optInt("online") }
        AetherPage(
            title = "گفتگوها",
            subtitle = s.optString("name") + " · " + s.optString("status"),
            actions = {
                Tool(AetherIcon.Search, "جستجو") {
                    query = ""
                    search = !search
                }
                Tool(AetherIcon.Settings, "تنظیمات") { menu = true }
            },
            below = {
                if (search) {
                    AetherTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), placeholder = "جستجوی اعضا")
                }
            },
        ) {
            if (people.isNotEmpty() && !search) item {
                val shown = people.take(8)
                BubblePool(
                    bubbles = shown.map { PoolBubble(it.optString("id"), if (it.optInt("online") == 1) .7f else .25f) }.toImmutableList(),
                    onClick = { action("chat", it) },
                    modifier = Modifier.fillMaxWidth().height(162.dp),
                ) { id, diameter, press ->
                    val p = shown.firstOrNull { it.optString("id") == id }
                    if (p != null) AetherAvatar(p.avatar(), size = diameter, press = press)
                }
            }
            item { SectionTitle("اعضای سرور " + s.optString("code")) }
            if (people.isEmpty()) item {
                Text(if (search) "کسی پیدا نشد." else "هنوز عضو دیگری وارد نشده است.", Modifier.padding(24.dp),
                    style = AetherTheme.typography.body, color = AetherTheme.colors.inkSecondary)
            }
            items(people.size, key = { people[it].optInt("id") }) { i ->
                val p = people[i]
                ChatRow(
                    row = ChatRowUi(
                        p.optString("id"), p.optString("name"), p.avatar(), ChatKind.Direct,
                        ChatPreview.Message(
                            PreviewKind.Text,
                            p.optString("last").ifBlank { if (p.optInt("online") == 1) "برخط" else "آفلاین" },
                            false, null,
                        ),
                        p.optString("time"), p.optInt("unread"), 0, false, false, false, null, null, null,
                    ),
                    onClick = { action("chat", p.optString("id")) },
                )
            }
        }
    }

    @Composable
    private fun Conversation(s: JSONObject) {
        val p = s.getJSONObject("peer")
        val messages = s.optJSONArray("messages") ?: JSONArray()
        val list = rememberLazyListState()
        var draft by remember(p.optInt("id")) { mutableStateOf(s.optString("draft")) }
        val send = {
            if (draft.isNotBlank()) {
                action("send", draft)
                draft = ""
            }
        }
        Column(Modifier.fillMaxSize().background(AetherTheme.colors.canvas).safeDrawingPadding().imePadding()) {
            Row(
                Modifier.fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BackPebble({ action("goBack") })
                AetherAvatar(p.avatar(), size = 46.dp)
                Column(Modifier.weight(1f)) {
                    Text(p.optString("name"), style = AetherTheme.typography.label, color = AetherTheme.colors.ink, maxLines = 1)
                    Text(s.optString("peerStatus"), style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary)
                }
                Tool(AetherIcon.CallAccept, "تماس صوتی") { action("voice") }
                Tool(AetherIcon.VideoOn, "تماس تصویری") { action("cam") }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                state = list,
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                items(messages.length(), key = { messages.getJSONObject(it).optString("nonce") }) { i ->
                    val m = messages.getJSONObject(i)
                    val mine = m.optBoolean("mine")
                    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
                        val tick = when {
                            !mine -> null
                            m.optBoolean("queued") -> MessageTickStatus.Queued
                            else -> MessageTickStatus.Sent
                        }
                        AetherMessageBubble(
                            MessageBubbleUiModel(
                                m.optString("nonce"), m.optString("text"), mine, m.optString("time"),
                                ClusterPosition.Single, tick,
                            ),
                        )
                    }
                }
            }
            LaunchedEffect(messages.length()) { if (messages.length() > 0) list.scrollToItem(messages.length() - 1) }
            Row(
                Modifier.fillMaxWidth().padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AetherTextField(
                    draft, { draft = it.take(1800) }, Modifier.weight(1f),
                    placeholder = "پیام", singleLine = false, maxLines = 4,
                )
                AetherPebble(send, "فرستادن", style = PebbleStyle.Film) { Icon(AetherIcon.Send.image, null) }
            }
        }
    }

    @Composable
    private fun Preferences(s: JSONObject) {
        AetherPage(title = "تنظیمات", onBack = { menu = false }) {
            item { SectionTitle("سرور " + s.optString("code")) }
            item { AetherRow("اینترنت بسیار ضعیف", subtitle = "صدا در اولویت است. تصویر آهسته‌تر فرستاده می‌شود.",
                trailing = { AetherSwitch(s.optBoolean("low"), { action("low") }) }) }
            item { AetherRow("حساب پیشین", onClick = { menu = false; action("classic") }) }
            item { AetherRow("خروج از سرور", onClick = { menu = false; action("logout") }) }
        }
    }

    @Composable
    private fun Calling(c: JSONObject) {
        val visual = c.optBoolean("visual")
        val incoming = c.optBoolean("incoming")
        val video = c.optBoolean("video")
        CompositionLocalProvider(LocalOverVideo provides visual) {
            Column(
                Modifier.fillMaxSize().background(if (visual) Color.Transparent else AetherTheme.colors.canvas)
                    .safeDrawingPadding().padding(horizontal = 12.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(c.optString("name"), color = AetherTheme.colors.ink, style = AetherTheme.typography.headline)
                Text(c.optString("status"), color = AetherTheme.colors.inkSecondary, style = AetherTheme.typography.body)
                if (c.optString("time").isNotBlank()) SculptedText(c.optString("time"), size = 34.sp)
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (!visual) PersonBubble(c.avatar(), size = minOf(maxWidth * .80f, maxHeight * .85f))
                }
                if (c.optString("quality").isNotBlank()) {
                    Text(c.optString("quality"), color = AetherTheme.colors.ink, style = AetherTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    if (incoming) {
                        CallControlButton(
                            CallGlyph.Aether(AetherIcon.CallDecline), "رد تماس", { action("hang") }, style = PebbleStyle.Danger,
                        )
                        CallControlButton(
                            CallGlyph.Aether(AetherIcon.CallAccept), "پاسخ", { action("answer") }, style = PebbleStyle.Accept,
                        )
                    } else {
                        CallControlButton(
                            CallGlyph.Aether(AetherIcon.Speaker), "بلندگو", { action("speaker") }, checked = c.optBoolean("speaker"),
                        )
                        if (video) {
                            val cameraIcon = if (c.optBoolean("cam")) AetherIcon.VideoOn else AetherIcon.VideoOff
                            CallControlButton(CallGlyph.Aether(cameraIcon), "تصویر", { action("camera") })
                        }
                        val muted = c.optBoolean("muted")
                        CallControlButton(
                            CallGlyph.Aether(if (muted) AetherIcon.MicOff else AetherIcon.Mic),
                            "بی‌صدا", { action("mute") }, checked = muted,
                        )
                        if (video) CallControlButton(CallGlyph.Aether(AetherIcon.FlipCamera), "چرخش", { action("flip") })
                    }
                }
                if (!incoming) {
                    Spacer(Modifier.height(18.dp))
                    HangUpButton("پایان تماس", { action("hang") })
                }
            }
        }
    }
}
