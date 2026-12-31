package com.aether.core.sync.account

import com.aether.core.common.id.Ulid
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.wipe
import com.aether.core.crypto.keystore.SecureBlobStore
import com.aether.core.crypto.primitives.Ed25519
import com.aether.core.network.relay.AuthTokenCache
import com.aether.core.network.relay.CachedAuthToken
import com.aether.core.network.relay.DeviceCredentials
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The registration of this device. [authPrivateKey] is the Ed25519 device-auth key registered at the server (the
 * account identity key lives in the crypto identity store). Persisted only inside a [SecureBlobStore] blob, i.e.
 * AES-GCM sealed by the hardware-backed master key.
 */
class AccountRecord(
    val userId: Ulid,
    val deviceId: Int,
    val isPrimary: Boolean,
    val displayName: String?,
    authPrivateKey: ByteArray,
    val registeredAtMillis: Long,
    val preKeysPublished: Boolean,
    /** E.164 number of a phone-registered primary (re-derives the registration-lock token); `null` otherwise. */
    val phoneE164: String? = null,
    val pushWithdrawn: Boolean = false,
) {
    internal val authPrivateKey: ByteArray = authPrivateKey.copyOf()

    init {
        require(deviceId in 1..MAX_DEVICE_ID) { "device id out of range" }
        require(authPrivateKey.size == Ed25519.PRIVATE_KEY_BYTES) { "device auth key must be 32 bytes" }
    }

    fun copy(
        displayName: String? = this.displayName,
        preKeysPublished: Boolean = this.preKeysPublished,
        phoneE164: String? = this.phoneE164,
        pushWithdrawn: Boolean = this.pushWithdrawn,
    ) = AccountRecord(
        userId, deviceId, isPrimary, displayName, authPrivateKey, registeredAtMillis, preKeysPublished, phoneE164, pushWithdrawn,
    )

    fun toState() = AccountState.Registered(userId, deviceId, isPrimary, displayName, preKeysPublished)

    fun encode(): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeUTF(userId.toString())
            out.writeByte(deviceId)
            out.writeBoolean(isPrimary)
            out.writeBoolean(displayName != null)
            displayName?.let(out::writeUTF)
            out.write(authPrivateKey)
            out.writeLong(registeredAtMillis)
            out.writeBoolean(preKeysPublished)
            out.writeBoolean(phoneE164 != null)
            phoneE164?.let(out::writeUTF)
            out.writeBoolean(pushWithdrawn)
        }
    }.toByteArray()

    override fun toString(): String = "AccountRecord(device=$deviceId, primary=$isPrimary, authKey=[REDACTED], phone=[REDACTED])"

    companion object {
        /** Older versions have no confirmed withdrawal and must reconcile once. */
        private const val VERSION = 3
        private const val VERSION_WITH_PHONE = 2
        private const val VERSION_WITHOUT_PHONE = 1
        private const val MAX_DEVICE_ID = 127

        fun decode(bytes: ByteArray): AccountRecord = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readUnsignedByte()
            if (version !in VERSION_WITHOUT_PHONE..VERSION) throw IOException("unknown account record version")
            val user = Ulid.parseOrNull(input.readUTF()) ?: throw IOException("corrupt account record")
            val device = input.readUnsignedByte()
            val primary = input.readBoolean()
            val name = if (input.readBoolean()) input.readUTF() else null
            val key = ByteArray(Ed25519.PRIVATE_KEY_BYTES).also(input::readFully)
            try {
                val registeredAt = input.readLong()
                val published = input.readBoolean()
                val phone = if (version >= VERSION_WITH_PHONE && input.readBoolean()) input.readUTF() else null
                val withdrawn = version == VERSION && input.readBoolean()
                AccountRecord(user, device, primary, name, key, registeredAt, published, phone, withdrawn)
            } catch (e: IllegalArgumentException) {
                throw IOException("corrupt account record", e)
            } finally {
                key.wipe()
            }
        }
    }
}

/**
 * Persisted account state (Phase 019): the single source of truth for "is this device registered", the device-auth
 * signer behind [DeviceCredentials] (relay / REST token flow), and the encrypted [AuthTokenCache] for access tokens.
 *
 * Reads happen off the main thread on first use ([load]); [state] starts as [AccountState.Loading]. A record that
 * exists but cannot be unsealed yields [AccountState.Unavailable] rather than "signed out", so a transient Keystore
 * failure can never push the user into re-registration (which would reset the account server-side).
 */
class AccountStore(private val blobs: SecureBlobStore) : DeviceCredentials, AuthTokenCache {
    private val mutex = Mutex()
    private var record: AccountRecord? = null
    private var loaded = false
    private val _state = MutableStateFlow<AccountState>(AccountState.Loading)

    val state: StateFlow<AccountState> = _state.asStateFlow()

    /** Reads the record once; later calls return the cached state. */
    suspend fun load(): AccountState = mutex.withLock { loadLocked() }

    /** The current record, or null when unregistered. */
    suspend fun current(): AccountRecord? = mutex.withLock {
        loadLocked()
        record
    }

    suspend fun save(next: AccountRecord) = mutex.withLock {
        blobs.write(RECORD, next.encode())
        record = next
        loaded = true
        _state.value = next.toState()
    }

    suspend fun update(transform: (AccountRecord) -> AccountRecord) = mutex.withLock {
        loadLocked()
        val current = record ?: throw NotRegisteredException()
        val next = transform(current)
        blobs.write(RECORD, next.encode())
        record = next
        _state.value = next.toState()
    }

    /** Forgets the registration and any cached token (the crypto identity is kept for a later re-registration). */
    suspend fun clear() = mutex.withLock {
        blobs.delete(TOKEN)
        blobs.delete(RECORD)
        record?.authPrivateKey?.wipe()
        record = null
        loaded = true
        _unknownToServer.value = false
        _state.value = AccountState.Unregistered
    }

    private val _unknownToServer = MutableStateFlow(false)

    /** True once the server has refused to know this registration; see [AccountManager.eraseIfRemoved]. */
    val unknownToServer: StateFlow<Boolean> = _unknownToServer.asStateFlow()

    override fun onUnknownDevice() {
        _unknownToServer.value = true
    }

    override suspend fun userId(): Ulid = registered().userId

    override suspend fun deviceId(): Int = registered().deviceId

    override suspend fun sign(message: ByteArray): ByteArray = Ed25519.sign(registered().authPrivateKey, message)

    override suspend fun loadToken(): CachedAuthToken? = try {
        blobs.read(TOKEN)?.let(::decodeToken)
    } catch (e: IOException) {
        SafeLogger.w(TAG, e) { "cached access token unreadable" }
        null
    }

    override suspend fun storeToken(token: CachedAuthToken) = blobs.write(TOKEN, encodeToken(token))

    override suspend fun clearToken() = blobs.delete(TOKEN)

    private suspend fun registered(): AccountRecord = mutex.withLock {
        loadLocked()
        record ?: throw NotRegisteredException()
    }

    private suspend fun loadLocked(): AccountState {
        if (loaded) return _state.value
        val next = try {
            val bytes = blobs.read(RECORD)
            record = bytes?.let(AccountRecord::decode)
            bytes?.wipe()
            loaded = true
            record?.toState() ?: AccountState.Unregistered
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SafeLogger.e(TAG, e) { "account record unreadable" }
            AccountState.Unavailable(e.javaClass.simpleName)
        } catch (e: GeneralSecurityException) {
            SafeLogger.e(TAG, e) { "account record cannot be unsealed" }
            AccountState.Unavailable(e.javaClass.simpleName)
        }
        _state.value = next
        return next
    }

    private fun encodeToken(token: CachedAuthToken): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeByte(TOKEN_VERSION)
            out.writeUTF(token.userId.toString())
            out.writeByte(token.deviceId)
            out.writeUTF(token.token)
            out.writeLong(token.expiresAtMillis)
        }
    }.toByteArray()

    private fun decodeToken(bytes: ByteArray): CachedAuthToken? = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        if (input.readUnsignedByte() != TOKEN_VERSION) return@use null
        val user = Ulid.parseOrNull(input.readUTF()) ?: return@use null
        CachedAuthToken(user, input.readUnsignedByte(), input.readUTF(), input.readLong())
    }

    private companion object {
        const val TAG = "AccountStore"
        const val RECORD = "account.record.v1"
        const val TOKEN = "account.token.v1"
        const val TOKEN_VERSION = 1
    }
}
