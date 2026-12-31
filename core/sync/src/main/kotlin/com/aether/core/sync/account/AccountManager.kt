package com.aether.core.sync.account

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.crypto.device.DeviceLabel
import com.aether.core.crypto.device.ProvisionMessage
import com.aether.core.crypto.identity.IdentityKeyPair
import com.aether.core.crypto.identity.IdentityStore
import com.aether.core.crypto.identity.LocalKeyBootstrapper
import com.aether.core.crypto.identity.PreKeyGenerator
import com.aether.core.crypto.identity.PreKeyStore
import com.aether.core.crypto.prekey.PreKeyServerApi
import com.aether.core.crypto.prekey.PreKeyUpload
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.database.dao.UserDao
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.toImmutableBytes
import com.aether.core.network.http.ApiException
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The account lifecycle for the onboarding/auth UI (Phase 019, backend phase 009):
 *
 * 1. **Phone**: [requestOtp] → SMS (or the dev OTP) → [verifyOtp].
 * 2. **Passkey account**: [beginPasskeyRegistration] → Credential Manager create → [completePasskeyRegistration].
 * 3. **Passkey recovery onto a new phone**: [beginPasskeyRecovery] → Credential Manager get → [completePasskeyRecovery].
 * 4. **Account deletion**: [deleteAccount] (primary only), which also wipes this installation.
 *
 * Every registration presents the crypto identity (Ed25519 signing key + the X25519 agreement key with its binding
 * signature), a fresh per-device Ed25519 auth key and the registration id; the server answers with the account id
 * and device id. The record is persisted (hardware-sealed) before anything else, then the initial prekey set
 * (signed + 100 one-time X25519 + 100 ML-KEM-768 + last resort) is uploaded. A failed upload leaves
 * [AccountState.Registered.preKeysPublished] false and [publishPreKeysIfNeeded] retries it (`AppRuntime` does on start).
 *
 * All work runs on [AetherDispatchers.default]/`io`; callers may invoke from the main thread.
 */
class AccountManager(
    private val store: AccountStore,
    private val api: HttpAccountApi,
    private val identityStore: IdentityStore,
    private val preKeyStore: PreKeyStore,
    private val preKeyApi: PreKeyServerApi,
    private val users: UserDao,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val random: SecureRandom,
    private val wiper: LocalDataWiper,
) {
    private val mutex = Mutex()

    /** Registration state; [AccountState.Loading] until [load] (or any other call) read the sealed record. */
    val state: StateFlow<AccountState> get() = store.state

    /** True once this device is registered; false while unregistered (not emitted while loading/unavailable). */
    val isRegistered: Flow<Boolean> = store.state
        .filter { it is AccountState.Registered || it is AccountState.Unregistered }
        .map { it is AccountState.Registered }
        .distinctUntilChanged()

    /**
     * A linked device that was logged out from the primary erases itself: it waits for the server to disown it, then
     * wipes the chats and keys and goes back to the start. The primary never does; it only loses its place by
     * registering again elsewhere. Returns once it has erased.
     */
    suspend fun eraseIfRemoved() {
        store.unknownToServer.first { it }
        val erase = mutex.withLock {
            val record = store.current()
            if (record == null || record.isPrimary) return@withLock false
            SafeLogger.i(TAG) { "this linked device was removed from the account; erasing" }
            store.clear()
            true
        }
        if (erase) wiper.wipe()
    }

    suspend fun load(): AccountState = withContext(dispatchers.io) { store.load() }

    /** Starts phone verification; the code arrives by SMS. Throws `ApiException` (`invalid`, `rate_limited`, ...). */
    suspend fun requestOtp(phoneE164: String): PhoneVerification = withContext(dispatchers.io) { api.startPhone(phoneE164) }

    /**
     * Verifies the code and registers this phone as the account's primary device. [registrationLock] is the
     * Two-Step Verification token derived from the user's PIN, needed when the account has a registration lock
     * (the gateway then answers `ApiException(423, "registration_locked")`).
     */
    suspend fun verifyOtp(
        verification: PhoneVerification,
        code: String,
        displayName: String? = null,
        registrationLock: ByteArray? = null,
    ): AccountState.Registered = register(displayName, verification.phoneE164) {
        api.verifyPhone(verification.sessionId, code.trim(), it, registrationLock)
    }

    /** The E.164 number this account was registered with (phone accounts on their primary device), else null. */
    suspend fun phoneNumber(): String? = withContext(dispatchers.io) { store.current()?.phoneE164 }

    /** Sends a code to the number this account is moving to. */
    suspend fun requestPhoneChange(phoneE164: String): PhoneVerification = withContext(dispatchers.io) { api.startPhoneChange(phoneE164) }

    /**
     * Moves the account to the verified number. [currentLock] and [newLock] are the Two-Step Verification tokens of
     * the old and new number, needed when the account has a registration lock (`ApiException(423)` otherwise).
     */
    suspend fun changePhone(verification: PhoneVerification, code: String, currentLock: ByteArray?, newLock: ByteArray?) {
        withContext(dispatchers.io) {
            mutex.withLock {
                api.verifyPhoneChange(verification.sessionId, code.trim(), currentLock, newLock)
                store.update { it.copy(phoneE164 = verification.phoneE164) }
            }
        }
    }

    /**
     * Passkey enrollment for passwordless re-authentication on an already registered primary (`/v1/account/passkeys`):
     * returns creation options; pass the authenticator's attestation to [completePasskeyEnrollment].
     */
    suspend fun beginPasskeyEnrollment(): PasskeyCreationOptions = withContext(dispatchers.io) { api.startPasskeyAdd() }

    suspend fun completePasskeyEnrollment(options: PasskeyCreationOptions, attestation: PasskeyAttestation) =
        withContext(dispatchers.io) { api.finishPasskeyAdd(options.challenge, attestation) }

    suspend fun beginPasskeyRegistration(): PasskeyCreationOptions = withContext(dispatchers.io) { api.startPasskeyRegistration() }

    suspend fun completePasskeyRegistration(
        options: PasskeyCreationOptions,
        attestation: PasskeyAttestation,
        displayName: String? = null,
    ): AccountState.Registered = register(displayName) { api.finishPasskeyRegistration(options, attestation, it) }

    suspend fun beginPasskeyRecovery(): PasskeyAssertionOptions = withContext(dispatchers.io) { api.startPasskeyLogin() }

    suspend fun completePasskeyRecovery(
        options: PasskeyAssertionOptions,
        assertion: PasskeyAssertion,
        displayName: String? = null,
    ): AccountState.Registered = register(displayName) { api.finishPasskeyLogin(options, assertion, it) }

    /**
     * Phone-less blackout registration (`POST /v1/auth/anonymous/challenge` + `POST /v1/auth/anonymous/register`).
     * Requires zero SMS or Google Play Services: solves a lightweight SHA-256 PoW bound to the device's fresh auth key.
     */
    suspend fun registerAnonymous(
        username: String? = null,
        displayName: String? = null,
        deliveryKey: ByteArray? = null,
    ): AccountState.Registered {
        val challenge = withContext(dispatchers.io) { api.startAnonymousRegistration() }
        return register(displayName) { req ->
            val powNonce = withContext(dispatchers.default) {
                AnonymousPow.solve(challenge.challenge, req.authKey, challenge.difficultyBits)
            }
            api.finishAnonymousRegistration(
                challenge = challenge.challenge,
                powNonce = powNonce,
                registration = req,
                username = username,
                deliveryKey = deliveryKey,
            )
        }
    }

    /**
     * Join-passcode registration (`POST /v1/auth/passcode/register`): verifies the operator passcode server-side
     * (Argon2id) and registers this device immediately with the user's chosen [displayName].
     */
    suspend fun registerWithPasscode(
        passcode: String,
        displayName: String,
        username: String? = null,
        deliveryKey: ByteArray? = null,
    ): AccountState.Registered = register(displayName) { req ->
        api.finishPasscodeRegistration(
            passcode = passcode.trim(),
            registration = req,
            username = username,
            deliveryKey = deliveryKey,
        )
    }

    /** Uploads the initial prekey set if the registration-time upload did not complete. Returns true when published. */
    suspend fun publishPreKeysIfNeeded(): Boolean = withContext(dispatchers.default) {
        mutex.withLock {
            val record = store.current() ?: return@withLock false
            if (record.preKeysPublished) return@withLock true
            uploadInitialPreKeys()
            store.update { it.copy(preKeysPublished = true) }
            true
        }
    }

    /** Devices of this account (`GET /v1/devices`). */
    suspend fun linkedDevices(): List<LinkedDevice> = withContext(dispatchers.io) {
        val record = store.current() ?: throw NotRegisteredException()
        api.listDevices(record.deviceId)
    }

    /** Unlinks a companion device (primary only; the server enforces it). */
    suspend fun unlinkDevice(deviceId: Int) = withContext(dispatchers.io) {
        val record = store.current() ?: throw NotRegisteredException()
        require(deviceId != record.deviceId) { "use signOut() to unlink this device" }
        api.removeDevice(deviceId)
    }

    /**
     * Companion side of device linking (Phase 164): adopts the account identity from the primary's provisioning
     * message and registers this device with the primary's single-use link code. [label] is sealed under the
     * account's device-label key so the other devices (and only they) can name this one.
     */
    suspend fun registerCompanion(provision: ProvisionMessage, label: DeviceLabel): AccountState.Registered {
        identityStore.importLocalIdentity(provision.identity, PreKeyGenerator(random).registrationId())
        val sealedLabel = label.seal(provision.identity, random)
        val state = register(displayName = null) { api.linkWithCode(provision.provisioningCode, it, sealedLabel) }
        if (state.userId.toString() != provision.accountId) {
            signOut()
            throw IOException("the link code belongs to a different account")
        }
        return state
    }

    /** Changes the local profile name (also written to the self row of the encrypted database). */
    suspend fun updateDisplayName(displayName: String?) = withContext(dispatchers.io) {
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_NAME)
        store.update { it.copy(displayName = name) }
        val record = store.current() ?: return@withContext
        upsertSelf(record, identityStore.getIdentityKeyPair())
    }

    /**
     * Signs this device out: withdraws its push address, unlinks it at the server when it is a companion (a primary's
     * registration can only be replaced by re-registering), and forgets the local registration and tokens. The crypto
     * identity is kept, so re-registering the same phone keeps safety numbers stable.
     */
    suspend fun signOut() = withContext(dispatchers.io) {
        mutex.withLock {
            val record = store.current() ?: return@withLock
            bestEffort("push endpoint withdrawal") { api.clearPushEndpoint() }
            if (!record.isPrimary) bestEffort("companion unlink") { api.removeDevice(record.deviceId) }
            store.clear()
            SafeLogger.i(TAG) { "signed out" }
        }
    }

    /**
     * Deletes the account (gap G18). The primary device fetches a single-use deletion challenge, signs it with its
     * device auth key (a bearer token alone never deletes an account) and sends it with [registrationLock], the
     * Two-Step Verification token, which the server requires when the account has a registration lock. Once the
     * server confirms, the local registration is forgotten (the UI falls back to onboarding) and [LocalDataWiper]
     * erases the Keystore keys, the encrypted database, preferences, caches and media, then relaunches the app.
     *
     * Throws `IOException` for network failures; the server answers a retry of a completed deletion with success.
     */
    suspend fun deleteAccount(registrationLock: ByteArray? = null): AccountDeletionOutcome = withContext(dispatchers.io) {
        val outcome = mutex.withLock {
            val record = store.current() ?: throw NotRegisteredException()
            if (!record.isPrimary) return@withLock AccountDeletionOutcome.NotPrimary
            try {
                val nonce = api.startAccountDeletion()
                val proof = AccountDeletionProof.message(nonce, record.userId, record.deviceId)
                val signature = withContext(dispatchers.default) { Ed25519.sign(record.authPrivateKey, proof) }
                api.deleteAccount(nonce, signature, registrationLock)
            } catch (e: ApiException) {
                return@withLock when (e.status) {
                    HTTP_FORBIDDEN -> AccountDeletionOutcome.NotPrimary
                    HTTP_LOCKED -> AccountDeletionOutcome.RegistrationLockRequired
                    HTTP_TOO_MANY_REQUESTS -> AccountDeletionOutcome.RateLimited
                    else -> throw e
                }
            }
            SafeLogger.i(TAG) { "account deleted at the server" }
            store.clear()
            AccountDeletionOutcome.Deleted
        }
        if (outcome == AccountDeletionOutcome.Deleted) wiper.wipe()
        outcome
    }

    private suspend fun register(
        displayName: String?,
        phoneE164: String? = null,
        call: suspend (DeviceRegistrationRequest) -> RegisteredDevice,
    ): AccountState.Registered = withContext(dispatchers.default) {
        mutex.withLock {
            val identity = identityStore.createLocalIdentity()
            val authKey = Ed25519.generateKeyPair(random)
            try {
                val request = DeviceRegistrationRequest(
                    identityKey = identity.publicKey.signingKey,
                    identityAgreementKey = identity.publicKey.agreementKey,
                    identityAgreementSignature = PreKeyUpload.agreementSignature(identity),
                    authKey = authKey.publicKey,
                    registrationId = identityStore.getLocalRegistrationId(),
                )
                val device = withContext(dispatchers.io) { call(request) }
                val userId = Ulid.parseOrNull(device.userId) ?: throw IOException("server returned a malformed account id")
                val record = AccountRecord(
                    userId = userId,
                    deviceId = device.deviceId,
                    isPrimary = device.deviceId == PRIMARY_DEVICE,
                    displayName = displayName?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_NAME),
                    authPrivateKey = authKey.privateKey,
                    registeredAtMillis = clock.nowMillis(),
                    preKeysPublished = false,
                    phoneE164 = phoneE164,
                )
                store.save(record)
                withContext(dispatchers.io) { upsertSelf(record, identity) }
                SafeLogger.i(TAG) { "registered as device ${record.deviceId}" }
                val published = try {
                    uploadInitialPreKeys()
                    store.update { it.copy(preKeysPublished = true) }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    SafeLogger.w(TAG, e) { "initial prekey upload failed; retried by the runtime" }
                    false
                }
                record.copy(preKeysPublished = published).toState()
            } finally {
                authKey.privateKey.wipe()
            }
        }
    }

    /** Generates and uploads a complete initial prekey set; never-uploaded private keys are rolled back on failure. */
    private suspend fun uploadInitialPreKeys() {
        val keys = LocalKeyBootstrapper(identityStore, preKeyStore, clock, random).bootstrap()
        val identity = identityStore.getIdentityKeyPair()
        val upload = PreKeyUpload(
            identityKey = identity.publicKey,
            signedPreKey = keys.signedPreKey?.let(PreKeyUpload::signed),
            oneTimePreKeys = keys.oneTimePreKeys.map(PreKeyUpload::oneTime),
            kyberPreKeys = keys.kyberPreKeys.map(PreKeyUpload::kyber),
            lastResortKyberPreKey = keys.lastResortKyberPreKey?.let(PreKeyUpload::kyber),
            identityAgreementSignature = PreKeyUpload.agreementSignature(identity),
        )
        try {
            withContext(dispatchers.io) { preKeyApi.uploadPreKeys(upload) }
        } catch (e: Exception) {
            keys.signedPreKey?.let { preKeyStore.removeSignedPreKey(it.id) }
            keys.lastResortKyberPreKey?.let { preKeyStore.removeKyberPreKey(it.id) }
            keys.oneTimePreKeys.forEach { preKeyStore.removeOneTimePreKey(it.id) }
            keys.kyberPreKeys.forEach { preKeyStore.removeKyberPreKey(it.id) }
            throw e
        }
    }

    private suspend fun upsertSelf(record: AccountRecord, identity: IdentityKeyPair) {
        val now = Instant.ofEpochMilli(clock.nowMillis())
        val existing = users.get(record.userId.toString())
        val identityKey = identity.publicKey.serialize().toImmutableBytes()
        val displayName = record.displayName ?: existing?.displayName.orEmpty()
        users.upsert(
            existing?.copy(displayName = displayName, identityKey = identityKey, identityVerified = true, isSelf = true, updatedAt = now)
                ?: UserEntity(
                    id = record.userId.toString(),
                    displayName = displayName,
                    identityKey = identityKey,
                    identityVerified = true,
                    isSelf = true,
                    createdAt = now,
                    updatedAt = now,
                ),
        )
    }

    private suspend fun bestEffort(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SafeLogger.w(TAG, e) { "$what failed" }
        }
    }

    private companion object {
        const val TAG = "AccountManager"
        const val PRIMARY_DEVICE = 1
        const val MAX_NAME = 64
        const val HTTP_FORBIDDEN = 403
        const val HTTP_LOCKED = 423
        const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
