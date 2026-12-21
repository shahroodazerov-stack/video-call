package com.aether.core.sync.push

import android.content.Context
import android.os.PowerManager
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.sync.engine.BackgroundCatchUp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Keeps the CPU awake for at most a few seconds while a push is handled. */
interface WakeLockHolder {
    fun acquire(timeoutMillis: Long)

    fun release()
}

class AndroidWakeLock(context: Context) : WakeLockHolder {
    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aether:push")
        .apply { setReferenceCounted(false) }

    override fun acquire(timeoutMillis: Long) = lock.acquire(timeoutMillis)

    override fun release() {
        if (lock.isHeld) lock.release()
    }
}

/**
 * Entry point for FCM/UnifiedPush wake-ups (Phase 073): keeps the CPU awake while [BackgroundCatchUp] brings the phone
 * up to date over the app's relay connection, for at most [MAX_WAKE_MS]. Notifications follow from
 * `SyncEngine.applied` via [NotificationDispatcher], and a waiting call rings through the call manager.
 */
class PushWakeHandler(
    private val catchUp: BackgroundCatchUp,
    private val wakeLock: WakeLockHolder,
    dispatchers: AetherDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private var running: Job? = null

    /**
     * Starts catching up, or joins a run that is under way: its connection receives whatever the second push announced.
     * The returned job ends when the phone may sleep again.
     */
    @Synchronized
    fun onWake(): Job {
        running?.takeIf { it.isActive }?.let { return it }
        wakeLock.acquire(MAX_WAKE_MS)
        return scope.launch {
            try {
                val done = catchUp.run(MAX_WAKE_MS)
                SafeLogger.d(TAG) { "push handled, up to date=$done" }
            } finally {
                wakeLock.release()
            }
        }.also { running = it }
    }

    companion object {
        private const val TAG = "PushWake"

        /** A high-priority push allows about 20 s of work; stay inside it. */
        const val MAX_WAKE_MS = 18_000L
    }
}
