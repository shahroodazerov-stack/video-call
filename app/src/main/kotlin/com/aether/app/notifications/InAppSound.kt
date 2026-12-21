package com.aether.app.notifications

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import com.aether.core.common.log.SafeLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The short, quiet tick played instead of a notification when a message arrives in the chat that is on screen
 * (Notification Studio → "In-app sounds"). Silent and vibrate ringer modes are respected.
 */
@Singleton
class InAppSound @Inject constructor(@ApplicationContext private val context: Context) {
    fun incomingMessage() {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, VOLUME)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, DURATION_MS)
            // ToneGenerator holds a native AudioTrack; release it once the tone has finished.
            Handler(context.mainLooper).postDelayed({ tone.release() }, DURATION_MS + RELEASE_SLACK_MS)
        } catch (e: RuntimeException) {
            // Constructing a ToneGenerator fails when the audio system has no free track; a missed tick is harmless.
            SafeLogger.w(TAG, e) { "in-app sound unavailable" }
        }
    }

    private companion object {
        const val TAG = "InAppSound"
        const val VOLUME = 35
        const val DURATION_MS = 70
        const val RELEASE_SLACK_MS = 200L
    }
}
