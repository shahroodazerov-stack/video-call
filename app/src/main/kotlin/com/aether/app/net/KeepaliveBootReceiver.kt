package com.aether.app.net

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aether.app.di.ApplicationScope
import com.aether.core.common.log.SafeLogger
import com.aether.core.database.prefs.StealthPreferencesRepository
import com.aether.core.sync.account.AccountManager
import com.aether.core.sync.account.AccountState
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Brings [StealthKeepaliveService] back after a restart of the phone or an update of the app. Without push nothing
 * else would until the app is opened, and calls would not ring. Both broadcasts allow a background app to start a
 * foreground service, but only for a short while, so the decision is made here, under [goAsync].
 */
@AndroidEntryPoint
class KeepaliveBootReceiver : BroadcastReceiver() {
    @Inject
    lateinit var accounts: AccountManager

    @Inject
    lateinit var preferences: StealthPreferencesRepository

    @Inject
    @ApplicationScope
    lateinit var scope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        scope.launch {
            try {
                withTimeoutOrNull(DECIDE_MS) {
                    val registered = accounts.load() is AccountState.Registered
                    if (registered && preferences.preferences.first().foregroundKeepalive) {
                        StealthKeepaliveService.start(context.applicationContext)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Unreadable preferences must not crash the phone's start; opening the app starts the service.
                SafeLogger.w(TAG, e) { "could not resume the keepalive service" }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "KeepaliveBoot"
        const val DECIDE_MS = 8_000L
    }
}
