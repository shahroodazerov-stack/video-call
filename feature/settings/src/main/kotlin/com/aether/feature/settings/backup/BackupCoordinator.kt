package com.aether.feature.settings.backup

import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.crypto.CryptoException
import com.aether.core.crypto.InvalidKeyException
import com.aether.core.crypto.InvalidMessageException
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.WrongBackupKeyException
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.BackupEngine
import com.aether.core.crypto.backup.BackupKeys
import com.aether.core.crypto.backup.BackupRestoreSink
import com.aether.core.crypto.backup.BackupRestorer
import com.aether.core.crypto.backup.KdfDescriptor
import com.aether.core.crypto.backup.MediaManifestEntry
import com.aether.core.crypto.backup.RecoveryKey
import com.aether.core.crypto.backup.RestoreInfo
import com.aether.core.crypto.primitives.Argon2Params
import com.aether.core.database.prefs.BackupMethod
import com.aether.core.database.prefs.BackupPreferencesRepository
import com.aether.core.database.prefs.BackupVerificationStatus
import java.io.FileNotFoundException
import javax.inject.Provider
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class BackupActivity { Idle, BackingUp, Verifying, Restoring }

enum class BackupOutcome { Succeeded, NotConfigured, Failed }

enum class RestoreOutcome { Restored, WrongKey, Damaged, Unreachable }

/** Counts verified plaintext and discards it: a full restore dry-run that never touches the live database. */
internal class VerificationSink : BackupRestoreSink {
    var bytes = 0L
        private set
    var committed = false
        private set

    override suspend fun begin(info: RestoreInfo) = Unit

    override suspend fun writeChunk(stream: String, data: ByteArray) {
        bytes += data.size
    }

    override suspend fun endStream(stream: String, totalLength: Long) = Unit

    override suspend fun restoreMedia(entries: List<MediaManifestEntry>) = Unit

    override suspend fun commit() {
        committed = true
    }

    override suspend fun abort() = Unit
}

/**
 * Owns the encrypted-backup lifecycle: credential setup (recovery key or passkey PRF), incremental runs, schedule
 * and health verification. Key derivation (Argon2id) runs on the default dispatcher; I/O on io.
 */
class BackupCoordinator(
    private val vault: BackupCredentialVault,
    private val preferences: BackupPreferencesRepository,
    private val engine: Provider<BackupEngine>,
    private val restorer: Provider<BackupRestorer>,
    private val scheduler: BackupScheduler,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
    private val restoreSink: Provider<BackupRestoreSink>,
    /** Arms what depends on time (scheduled and disappearing messages) for the rows a restore added. */
    private val onRestored: suspend () -> Unit = {},
    private val kdfParams: Argon2Params = Argon2Params.BACKUP,
) {
    private val mutex = Mutex()
    private val _activity = MutableStateFlow(BackupActivity.Idle)
    val activity: StateFlow<BackupActivity> = _activity.asStateFlow()

    /** Fresh descriptor (new salt) for a new backup chain protected by [type]. */
    fun newDescriptor(type: KdfDescriptor.Type): KdfDescriptor = BackupKeys.newDescriptor(type, kdfParams)

    suspend fun enableWithRecoveryKey(key: RecoveryKey) {
        val descriptor = newDescriptor(KdfDescriptor.Type.RECOVERY_KEY_ARGON2ID)
        vault.save(descriptor, BackupCredential.Recovery(key))
        preferences.enable(BackupMethod.RecoveryKey)
        reschedule()
        scheduler.runNow()
    }

    /** [descriptor] must be the one whose [PasskeyPrfJson.prfInput] produced [assertion]. */
    suspend fun enableWithPasskey(descriptor: KdfDescriptor, assertion: PrfAssertion) {
        require(descriptor.type == KdfDescriptor.Type.PASSKEY_PRF) { "descriptor is not a PRF descriptor" }
        vault.save(descriptor, BackupCredential.PasskeyPrf(assertion.output))
        preferences.enable(BackupMethod.Passkey, passkeyCredentialId = assertion.credentialId)
        reschedule()
        scheduler.runNow()
    }

    suspend fun disable() = mutex.withLock {
        vault.clear()
        preferences.disable()
        reschedule()
    }

    suspend fun reschedule() = scheduler.apply(preferences.preferences.first())

    fun backUpNow() = scheduler.runNow()

    /** Re-entry check that the user still holds the right recovery key (constant-time comparison). */
    suspend fun matchesStoredRecoveryKey(input: String): Boolean {
        val candidate = try {
            RecoveryKey.parse(input)
        } catch (expected: MalformedDataException) {
            return false
        }
        val stored = vault.load()
        return try {
            val credential = stored?.credential
            credential is BackupCredential.Recovery && credential.key == candidate
        } finally {
            candidate.destroy()
            stored?.destroy()
        }
    }

    suspend fun runBackup(): BackupOutcome = mutex.withLock {
        val stored = vault.load() ?: return@withLock BackupOutcome.NotConfigured
        _activity.value = BackupActivity.BackingUp
        try {
            val sequence = preferences.preferences.first().lastSequence + 1
            val keys = withContext(dispatchers.default) { BackupKeys.derive(stored.credential, stored.descriptor) }
            val result = try {
                engine.get().createBackup(keys, sequence)
            } finally {
                keys.destroy()
            }
            preferences.recordSuccess(sequence, clock.nowMillis(), result.backupIdHex, result.uploadedBytes, result.reusedChunks)
            BackupOutcome.Succeeded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "backup run failed" }
            preferences.recordFailure()
            BackupOutcome.Failed
        } finally {
            stored.destroy()
            _activity.value = BackupActivity.Idle
        }
    }

    /** Downloads and fully verifies the latest backup (header MAC, manifest, Merkle root, every chunk). */
    suspend fun verify(): BackupVerificationStatus = mutex.withLock {
        val stored = vault.load() ?: return@withLock BackupVerificationStatus.Never
        _activity.value = BackupActivity.Verifying
        val status = try {
            val sink = VerificationSink()
            val backupId = preferences.preferences.first().lastBackupIdHex
            restorer.get().restore(stored.credential, sink, backupIdHex = backupId)
            if (sink.committed) BackupVerificationStatus.Healthy else BackupVerificationStatus.Corrupt
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            classify(e).also { SafeLogger.w(TAG, e) { "backup verification failed: $it" } }
        } finally {
            stored.destroy()
            _activity.value = BackupActivity.Idle
        }
        preferences.recordVerification(status, clock.nowMillis())
        status
    }

    /**
     * How the account's latest backup is protected, or null if it has none.
     * @throws java.io.IOException when that cannot be found out now.
     */
    suspend fun findBackup(): KdfDescriptor? = try {
        restorer.get().descriptor()
    } catch (expected: FileNotFoundException) {
        null
    }

    /**
     * Brings the account's latest backup into this phone and keeps backing up under the same [credential] from then on.
     * [passkeyCredentialId] names the passkey that produced it, if one did.
     */
    suspend fun restore(
        descriptor: KdfDescriptor,
        credential: BackupCredential,
        passkeyCredentialId: String? = null,
        onProgress: (restored: Long, total: Long) -> Unit = { _, _ -> },
    ): RestoreOutcome = mutex.withLock {
        _activity.value = BackupActivity.Restoring
        try {
            val result = restorer.get().restore(credential, restoreSink.get(), onProgress = onProgress)
            vault.save(descriptor, credential)
            val method = if (credential is BackupCredential.Recovery) BackupMethod.RecoveryKey else BackupMethod.Passkey
            preferences.enable(method, passkeyCredentialId)
            preferences.recordSuccess(result.sequence, result.createdAtMillis, result.backupIdHex, uploadedBytes = 0, reusedChunks = 0)
            reschedule()
            onRestored()
            RestoreOutcome.Restored
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, e) { "restore failed" }
            when (classify(e)) {
                BackupVerificationStatus.WrongKey -> RestoreOutcome.WrongKey
                BackupVerificationStatus.Corrupt -> RestoreOutcome.Damaged
                else -> RestoreOutcome.Unreachable
            }
        } finally {
            _activity.value = BackupActivity.Idle
        }
    }

    private companion object {
        const val TAG = "BackupCoordinator"

        fun classify(error: Exception): BackupVerificationStatus = when (error) {
            is WrongBackupKeyException, is InvalidKeyException -> BackupVerificationStatus.WrongKey
            is InvalidMessageException, is CryptoException -> BackupVerificationStatus.Corrupt
            else -> BackupVerificationStatus.Unreachable
        }
    }
}
