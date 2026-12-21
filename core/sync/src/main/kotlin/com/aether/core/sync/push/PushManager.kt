package com.aether.core.sync.push

import com.aether.core.common.log.SafeLogger
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Chooses the push transport (FCM when configured and Play services are present, otherwise UnifiedPush when a
 * distributor is installed, otherwise none — the app then relies on its foreground connection and the periodic
 * outbox and message checks) and keeps the backend informed of the current address.
 */
class PushManager(
    private val providers: List<PushProvider>,
    private val tokens: PushTokens,
    private val registry: PushEndpointRegistry,
) {
    fun active(): PushProvider? = providers.firstOrNull { it.isAvailable() }

    fun start(scope: CoroutineScope): Job = scope.launch {
        launch { tokens.updates.collect { publish(it) } }
        val provider = active()
        if (provider == null) {
            SafeLogger.i(TAG) { "no push transport available" }
            publish(null)
            return@launch
        }
        providers.filter { it !== provider && it.isAvailable() }.forEach { it.unregister() }
        try {
            provider.register()?.let { tokens.report(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Firebase reports being offline or misconfigured with exceptions of its own. This runs again on every start.
            SafeLogger.w(TAG, e) { "push registration failed" }
        }
    }

    private suspend fun publish(registration: PushRegistration?) {
        try {
            registry.publish(registration)
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "publishing the push address failed; retried on the next token event" }
        }
    }

    private companion object {
        const val TAG = "PushManager"
    }
}
