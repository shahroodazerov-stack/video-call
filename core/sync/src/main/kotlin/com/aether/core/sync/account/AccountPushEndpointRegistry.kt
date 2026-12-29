package com.aether.core.sync.account

import com.aether.core.sync.push.PushEndpointRegistry
import com.aether.core.sync.push.PushKind
import com.aether.core.sync.push.PushRegistration
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Publishes the device's push wake-up address to the gateway (`PUT/DELETE /v1/devices/self/push`). A null
 * registration (no push transport available, e.g. no Firebase config and no UnifiedPush distributor) withdraws any
 * previous address; the device then relies on its persistent relay connection and periodic sync.
 */
class AccountPushEndpointRegistry(private val store: AccountStore, private val api: HttpAccountApi) : PushEndpointRegistry {
    private val mutex = Mutex()

    override suspend fun publish(registration: PushRegistration?) = mutex.withLock {
        val account = store.current() ?: return@withLock
        if (registration == null) {
            if (!account.pushWithdrawn) {
                api.clearPushEndpoint()
                markWithdrawal(account, true)
            }
        } else {
            // Invalidate first, since even a timed-out PUT could reach the gateway.
            if (account.pushWithdrawn) markWithdrawal(account, false)
            api.setPushEndpoint(registration.kind.wireName(), registration.address)
        }
    }

    private suspend fun markWithdrawal(account: AccountRecord, confirmed: Boolean) {
        store.update { current ->
            if (current === account) current.copy(pushWithdrawn = confirmed)
            else if (confirmed) current
            else throw java.io.IOException("registration changed during push update")
        }
    }

    private fun PushKind.wireName(): String = when (this) {
        PushKind.FCM -> "fcm"
        PushKind.UNIFIED_PUSH -> "unifiedpush"
    }
}
