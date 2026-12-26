package com.aether.core.webrtc.notification

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** What a phone does by itself during a call: the caller hears it ringing, and the screen goes off at the ear. */
@Singleton
class CallDeviceFeedback @Inject constructor(@ApplicationContext private val context: Context) {
    private var tone: ToneGenerator? = null
    private val proximityLock: PowerManager.WakeLock? by lazy {
        context.getSystemService(PowerManager::class.java)
            ?.takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "aether:call-proximity")
            ?.apply { setReferenceCounted(false) }
    }

    fun setRingback(on: Boolean) {
        if (on == (tone != null)) return
        if (on) {
            tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, VOLUME).also { it.startTone(ToneGenerator.TONE_SUP_RINGTONE) }
        } else {
            tone?.stopTone()
            tone?.release()
            tone = null
        }
    }

    /** A couple of seconds of busy signal: the other side cannot or will not take the call. */
    fun playBusy() {
        val busy = ToneGenerator(AudioManager.STREAM_VOICE_CALL, VOLUME)
        busy.startTone(ToneGenerator.TONE_SUP_BUSY, BUSY_MS)
        Handler(Looper.getMainLooper()).postDelayed(busy::release, BUSY_MS.toLong())
    }

    /** Released when the call leaves the ear; the timeout only frees a lock whose release never came. */
    fun setScreenOffAtEar(on: Boolean) {
        val lock = proximityLock ?: return
        if (on) {
            lock.acquire(MAX_AT_EAR_MS)
        } else if (lock.isHeld) {
            // Not before the phone is away from the ear, or the screen lights up against the cheek.
            lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        }
    }

    private companion object {
        const val VOLUME = 80
        const val BUSY_MS = 2_000
        const val MAX_AT_EAR_MS = 8 * 60 * 60 * 1_000L
    }
}
