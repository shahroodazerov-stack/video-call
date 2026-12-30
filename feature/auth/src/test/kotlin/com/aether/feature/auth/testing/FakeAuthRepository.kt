package com.aether.feature.auth.testing

import com.aether.core.sync.account.PhoneVerification
import com.aether.feature.auth.data.AuthRepository
import com.aether.feature.auth.passkey.PasskeyCeremony
import kotlinx.coroutines.CompletableDeferred

/** Records every call; each operation's outcome is scripted through the `next*` queues (default: success). */
class FakeAuthRepository : AuthRepository {
    val requested = mutableListOf<String>()
    val verified = mutableListOf<Triple<String, String, ByteArray?>>()
    val pins = mutableListOf<Pair<String, String>>()
    val passkeyCalls = mutableListOf<String>()
    var anonymousCalls = 0
    val passcodeCalls = mutableListOf<Pair<String, String>>()
    val verifyFailures = ArrayDeque<Exception>()
    val requestFailures = ArrayDeque<Exception>()
    var passkeyFailure: Exception? = null
    var anonymousFailure: Exception? = null
    var passcodeFailure: Exception? = null
    private var sessions = 0

    /** While set, a code request stays in flight until it is completed. */
    var requestGate: CompletableDeferred<Unit>? = null

    override suspend fun requestCode(phoneE164: String): PhoneVerification {
        requested += phoneE164
        requestGate?.await()
        requestFailures.removeFirstOrNull()?.let { throw it }
        return PhoneVerification("session-${++sessions}", 600, phoneE164)
    }

    override suspend fun verifyCode(verification: PhoneVerification, code: String, registrationLock: ByteArray?) {
        verified += Triple(verification.sessionId, code, registrationLock?.copyOf())
        verifyFailures.removeFirstOrNull()?.let { throw it }
    }

    override suspend fun registrationLockToken(pin: CharArray, phoneE164: String): ByteArray {
        pins += String(pin) to phoneE164
        return ByteArray(32) { pin[it % pin.size].code.toByte() }
    }

    override suspend fun createPasskeyAccount(ceremony: PasskeyCeremony) = passkey("create", ceremony)

    override suspend fun recoverWithPasskey(ceremony: PasskeyCeremony) = passkey("recover", ceremony)

    override suspend fun enrollPasskey(ceremony: PasskeyCeremony) = passkey("enroll", ceremony)

    override suspend fun createAnonymousAccount() {
        anonymousCalls++
        anonymousFailure?.let { throw it }
    }

    override suspend fun registerWithPasscode(passcode: String, displayName: String) {
        passcodeCalls += passcode to displayName
        passcodeFailure?.let { throw it }
    }

    private suspend fun passkey(kind: String, ceremony: PasskeyCeremony) {
        passkeyCalls += kind
        passkeyFailure?.let { throw it }
        ceremony.create("{}")
    }
}

/** A ceremony that answers immediately (the real one shows the system sheet). */
object InstantCeremony : PasskeyCeremony {
    override suspend fun create(requestJson: String): String = "{}"
    override suspend fun get(requestJson: String): String = "{}"
}
