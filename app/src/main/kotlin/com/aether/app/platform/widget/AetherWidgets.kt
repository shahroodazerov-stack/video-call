package com.aether.app.platform.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.aether.app.MainActivity
import com.aether.app.R
import com.aether.core.common.navigation.AetherLinks
import com.aether.core.designsystem.matter.MatterPictures
import com.aether.core.designsystem.theme.AetherColorSchemes
import com.aether.core.designsystem.theme.AetherPalette
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow

/** Widgets are created by the launcher, not by Hilt; they reach the graph through this entry point. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun chatsWidgetData(): ChatsWidgetData
}

private fun widgetData(context: Context): Flow<ChatsWidgetState> =
    EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java).chatsWidgetData().observe()

/** Intents the widgets fire; all of them land in [MainActivity], which maps them onto typed destinations. */
internal object WidgetIntents {
    fun openApp(context: Context): Intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)

    fun openChat(context: Context, chatId: String): Intent =
        Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(AetherLinks.chat(chatId)))

    fun voiceNote(context: Context, chatId: String?): Intent = Intent(context, MainActivity::class.java)
        .setAction(MainActivity.ACTION_QUICK_VOICE_NOTE)
        .apply { if (chatId != null) putExtra(MainActivity.EXTRA_CHAT_ID, chatId).setData(Uri.parse(AetherLinks.chat(chatId))) }
}

/**
 * Phase 178 — "Chats" widget: pinned chats first, then the most recent, each with its unread badge; tapping a
 * row opens that conversation. Shows names and counts only, never message text, and only the unread total when
 * Notification Studio hides all content.
 */
class ChatsWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val states = widgetData(context)
        provideContent {
            val state by states.collectAsState(initial = null)
            ChatsWidgetContent(state)
        }
    }
}

/** Phase 178 — "Quick voice note": one tap to record into a chosen chat, plus shortcuts to the top conversations. */
class QuickVoiceNoteWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val states = widgetData(context)
        provideContent {
            val state by states.collectAsState(initial = null)
            QuickVoiceNoteContent(state)
        }
    }
}

class ChatsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ChatsWidget()
}

class QuickVoiceNoteWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = QuickVoiceNoteWidget()
}

private val ROW_HEIGHT = 52.dp

/** The colours of the app by day and by night; a widget follows the phone, since it cannot ask the app. */
private object WidgetInk {
    private val day = AetherColorSchemes.forPalette(AetherPalette.Day)
    private val night = AetherColorSchemes.forPalette(AetherPalette.Night)
    val canvas = ColorProvider(day.canvas, night.canvas)
    val ink = ColorProvider(day.ink, night.ink)
    val inkSecondary = ColorProvider(day.inkSecondary, night.inkSecondary)
    val badge = ColorProvider(day.outgoingBubble, night.outgoingBubble)
    val onBadge = ColorProvider(day.onOutgoingBubble, night.onOutgoingBubble)
    val muted = ColorProvider(day.control, night.control)
    val onMuted = ColorProvider(day.onControl, night.onControl)
}

@Composable
private fun Ground(onClick: Action, content: @Composable () -> Unit) {
    Box(
        GlanceModifier.fillMaxSize()
            .cornerRadius(28.dp)
            .background(WidgetInk.canvas)
            .padding(12.dp)
            .clickable(onClick),
    ) { content() }
}

@Composable
private fun ChatsWidgetContent(state: ChatsWidgetState?) {
    val context = LocalContext.current
    Ground(onClick = actionStartActivity(WidgetIntents.openApp(context))) {
        Column(GlanceModifier.fillMaxSize()) {
            val ready = state as? ChatsWidgetState.Ready
            Header(
                title = context.getString(R.string.widget_chats_title),
                unread = ready?.totalUnread ?: 0,
            )
            Spacer(GlanceModifier.height(8.dp))
            when {
                state == null -> Unit
                state is ChatsWidgetState.SignedOut -> Message(context.getString(R.string.widget_signed_out))
                ready != null && ready.hideNames -> Message(
                    context.resources.getQuantityString(R.plurals.widget_unread_total, ready.totalUnread, ready.totalUnread),
                )
                ready != null && ready.chats.isEmpty() -> Message(context.getString(R.string.widget_no_chats))
                ready != null -> LazyColumn(GlanceModifier.fillMaxSize()) {
                    items(ready.chats, itemId = { it.chatId.hashCode().toLong() }) { chat -> ChatRow(chat) }
                }
            }
        }
    }
}

@Composable
private fun Header(title: String, unread: Int) {
    val context = LocalContext.current
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Image(
            ImageProvider(R.drawable.ic_notification),
            contentDescription = null,
            modifier = GlanceModifier.size(20.dp),
            colorFilter = ColorFilter.tint(WidgetInk.ink),
        )
        Spacer(GlanceModifier.width(8.dp))
        Text(
            title,
            style = TextStyle(color = WidgetInk.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold),
            modifier = GlanceModifier.defaultWeight(),
        )
        if (unread > 0) {
            Badge(unread, context.resources.getQuantityString(R.plurals.widget_unread_total, unread, unread))
        }
    }
}

@Composable
private fun ChatRow(chat: WidgetChat) {
    val context = LocalContext.current
    val description = if (chat.unread > 0) {
        context.resources.getQuantityString(R.plurals.widget_chat_unread, chat.unread, chat.title, chat.unread)
    } else {
        chat.title
    }
    Row(
        GlanceModifier.fillMaxWidth().height(ROW_HEIGHT)
            .clickable(actionStartActivity(WidgetIntents.openChat(context, chat.chatId)))
            .semantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PersonBubble(chat)
        Spacer(GlanceModifier.width(10.dp))
        Text(
            chat.title,
            maxLines = 1,
            style = TextStyle(
                color = WidgetInk.ink,
                fontSize = 14.sp,
                fontWeight = if (chat.unread > 0) FontWeight.Bold else FontWeight.Normal,
            ),
            modifier = GlanceModifier.defaultWeight(),
        )
        if (chat.pinned) {
            Image(
                ImageProvider(R.drawable.ic_widget_pin),
                contentDescription = context.getString(R.string.widget_pinned),
                modifier = GlanceModifier.size(16.dp),
                colorFilter = ColorFilter.tint(WidgetInk.inkSecondary),
            )
            Spacer(GlanceModifier.width(6.dp))
        }
        if (chat.unread > 0) Badge(chat.unread, null, muted = chat.muted)
    }
}

/** The same bubble the person has inside the app. */
@Composable
private fun PersonBubble(chat: WidgetChat) {
    val context = LocalContext.current
    val picture = remember(chat.chatId, chat.title) {
        MatterPictures.person(context, id = chat.chatId, name = chat.title.removePrefix("@"), side = context.px(PERSON))
    }
    Image(ImageProvider(picture), contentDescription = null, modifier = GlanceModifier.size(PERSON.dp))
}

private fun Context.px(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

@Composable
private fun Badge(count: Int, description: String?, muted: Boolean = false) {
    val label = if (count > MAX_BADGE) "$MAX_BADGE+" else count.toString()
    Box(
        GlanceModifier.height(22.dp).cornerRadius(11.dp)
            .background(if (muted) WidgetInk.muted else WidgetInk.badge)
            .padding(horizontal = 7.dp)
            .let { if (description != null) it.semantics { contentDescription = description } else it },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = TextStyle(color = if (muted) WidgetInk.onMuted else WidgetInk.onBadge, fontSize = 12.sp, fontWeight = FontWeight.Bold),
        )
    }
}

@Composable
private fun Message(text: String) {
    Text(text, style = TextStyle(color = WidgetInk.inkSecondary, fontSize = 14.sp))
}

@Composable
private fun QuickVoiceNoteContent(state: ChatsWidgetState?) {
    val context = LocalContext.current
    val ready = state as? ChatsWidgetState.Ready
    val signedIn = ready != null
    val tap = if (signedIn) {
        actionStartActivity(WidgetIntents.voiceNote(context, null))
    } else {
        actionStartActivity(WidgetIntents.openApp(context))
    }
    Ground(onClick = tap) {
        Column(GlanceModifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            val bubble = remember { MatterPictures.bubble(side = context.px(MIC_BUBBLE), seed = MIC_SEED) }
            Box(
                GlanceModifier.size(MIC_BUBBLE.dp).background(ImageProvider(bubble))
                    .clickable(tap)
                    .semantics { contentDescription = context.getString(R.string.widget_voice_note_action) },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    ImageProvider(R.drawable.ic_widget_mic),
                    contentDescription = null,
                    modifier = GlanceModifier.size(28.dp),
                    colorFilter = ColorFilter.tint(WidgetInk.ink),
                )
            }
            Spacer(GlanceModifier.height(6.dp))
            Text(
                context.getString(if (signedIn) R.string.widget_voice_note_title else R.string.widget_signed_out),
                maxLines = 2,
                style = TextStyle(color = WidgetInk.ink, fontSize = 13.sp, fontWeight = FontWeight.Medium),
            )
            if (ready != null && !ready.hideNames) {
                Spacer(GlanceModifier.height(6.dp))
                ready.chats.take(VOICE_SHORTCUTS).forEach { chat ->
                    Row(
                        GlanceModifier.fillMaxWidth().height(ROW_HEIGHT)
                            .clickable(actionStartActivity(WidgetIntents.voiceNote(context, chat.chatId)))
                            .semantics { contentDescription = context.getString(R.string.widget_voice_note_to, chat.title) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PersonBubble(chat)
                        Spacer(GlanceModifier.width(8.dp))
                        Text(chat.title, maxLines = 1, style = TextStyle(color = WidgetInk.ink, fontSize = 13.sp))
                    }
                }
            }
        }
    }
}

/** Diameters, in dp. */
private const val PERSON = 40
private const val MIC_BUBBLE = 76
private const val MIC_SEED = 2.8f
private const val MAX_BADGE = 99
private const val VOICE_SHORTCUTS = 3
