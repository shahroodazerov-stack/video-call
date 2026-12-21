package com.aether.feature.settings.notifications

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationChannelGroupCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import com.aether.core.database.prefs.ChatNotificationSettings
import com.aether.core.database.prefs.NotificationChannelIds
import com.aether.core.database.prefs.NotificationPreferences
import com.aether.core.database.prefs.VibrationPattern
import com.aether.feature.settings.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** One channel the manager wants to exist (pure description; unit-tested without Android). */
data class ChannelSpec(
    val id: String,
    val name: String,
    val groupId: String,
    val highImportance: Boolean,
    /** `null` = system default sound, [ChatNotificationSettings.SILENT_TONE] = silent. */
    val toneUri: String?,
    val vibration: VibrationPattern,
)

/** Computes the full set of Aether channels for the given preferences. */
object ChannelPlanner {
    fun plan(prefs: NotificationPreferences, chatTitles: Map<String, String>, names: ChannelNames): List<ChannelSpec> = buildList {
        add(
            ChannelSpec(
                NotificationChannelIds.messages(prefs.globalChannelVersion),
                names.messages,
                NotificationChannelIds.GROUP_CONVERSATIONS,
                highImportance = true,
                toneUri = prefs.messageToneUri,
                vibration = prefs.messageVibration,
            ),
        )
        add(
            ChannelSpec(
                NotificationChannelIds.groups(prefs.globalChannelVersion),
                names.groups,
                NotificationChannelIds.GROUP_CONVERSATIONS,
                highImportance = true,
                toneUri = prefs.groupToneUri,
                vibration = prefs.groupVibration,
            ),
        )
        prefs.chats.forEach { (chatId, settings) ->
            add(
                ChannelSpec(
                    id = settings.channelId(chatId),
                    name = chatTitles[chatId] ?: names.unnamedChat,
                    groupId = NotificationChannelIds.GROUP_CUSTOM,
                    highImportance = settings.highPriority,
                    toneUri = settings.toneUri ?: prefs.messageToneUri,
                    vibration = settings.vibration ?: prefs.messageVibration,
                ),
            )
        }
    }

    /** Aether-managed channels that exist on the device but are no longer wanted (old versions, removed chats). */
    fun stale(existingIds: Collection<String>, wanted: List<ChannelSpec>): List<String> {
        val keep = wanted.mapTo(HashSet()) { it.id }
        return existingIds.filter { NotificationChannelIds.isManaged(it) && it !in keep }
    }
}

data class ChannelNames(val messages: String, val groups: String, val unnamedChat: String)

/**
 * Phase 172 — owns every Aether notification channel. Channels are immutable after creation, so preference changes
 * create new versioned channels and the stale ones are deleted. `:app` calls [sync] at start-up; the notification
 * poster picks ids via [NotificationPreferences.channelFor].
 */
@Singleton
class NotificationChannelManager @Inject constructor(@ApplicationContext private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    fun sync(prefs: NotificationPreferences, chatTitles: Map<String, String>) {
        val names = ChannelNames(
            messages = context.getString(R.string.settings_channel_messages),
            groups = context.getString(R.string.settings_channel_groups),
            unnamedChat = context.getString(R.string.settings_channel_unnamed_chat),
        )
        manager.createNotificationChannelGroupsCompat(
            listOf(
                NotificationChannelGroupCompat.Builder(NotificationChannelIds.GROUP_CONVERSATIONS)
                    .setName(context.getString(R.string.settings_channel_group_conversations)).build(),
                NotificationChannelGroupCompat.Builder(NotificationChannelIds.GROUP_CUSTOM)
                    .setName(context.getString(R.string.settings_channel_group_custom)).build(),
            ),
        )
        val wanted = ChannelPlanner.plan(prefs, chatTitles, names)
        manager.createNotificationChannelsCompat(wanted.map(::toChannel))
        ChannelPlanner.stale(manager.notificationChannelsCompat.map { it.id }, wanted).forEach(manager::deleteNotificationChannel)
    }

    private fun toChannel(spec: ChannelSpec): NotificationChannelCompat {
        val importance = if (spec.highImportance) {
            NotificationManagerCompat.IMPORTANCE_HIGH
        } else {
            NotificationManagerCompat.IMPORTANCE_DEFAULT
        }
        val builder = NotificationChannelCompat.Builder(spec.id, importance)
            .setName(spec.name)
            .setGroup(spec.groupId)
            .setVibrationEnabled(spec.vibration.timings.isNotEmpty())
        if (spec.vibration.timings.isNotEmpty()) builder.setVibrationPattern(spec.vibration.timings.toLongArray())
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        when (spec.toneUri) {
            ChatNotificationSettings.SILENT_TONE -> builder.setSound(null, null)
            null -> builder.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, attributes)
            else -> builder.setSound(spec.toneUri.toUri(), attributes)
        }
        return builder.build()
    }
}

/** Plays a vibration pattern once so the user can feel it while editing. */
class VibrationPreviewer @Inject constructor(@ApplicationContext private val context: Context) {
    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
    }

    fun play(pattern: VibrationPattern) {
        val device = vibrator ?: return
        if (!device.hasVibrator() || pattern.timings.size < 2) return
        device.cancel()
        device.vibrate(VibrationEffect.createWaveform(pattern.timings.toLongArray(), -1))
    }
}
