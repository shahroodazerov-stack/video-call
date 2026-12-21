package com.aether.feature.settings.backup

import androidx.compose.runtime.Immutable
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.log.SafeLogger
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.KdfDescriptor
import com.aether.core.crypto.backup.RecoveryKey
import com.aether.core.crypto.primitives.CryptoRandom
import com.aether.core.crypto.primitives.wipeAll
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

enum class RestoreStep {
    /** Asking the server whether this account has a backup. */
    Checking,

    /** That could not be found out. */
    Unreachable,

    /** There is one; waiting for its recovery key or passkey. */
    Offer,
    Restoring,

    /** Restored, declined or nothing to restore: sign-up goes on. */
    Done,
}

enum class RestoreError { WrongKey, NotAKey, Damaged, Connection, PasskeyUnsupported, PasskeyFailed }

@Immutable
data class RestoreUiState(
    val step: RestoreStep = RestoreStep.Checking,
    val withPasskey: Boolean = false,
    /** 0..1 while restoring. */
    val progress: Float = 0f,
    val error: RestoreError? = null,
    val pendingPasskeyRequestJson: String? = null,
)

/** Offers a new phone the chats of the old one, right after the number was verified. */
@HiltViewModel
class RestoreBackupViewModel @Inject constructor(
    private val coordinator: BackupCoordinator,
    private val relyingParty: BackupRelyingParty,
    val prfClient: PasskeyPrfClient,
) : ViewModel() {
    private val _state = MutableStateFlow(RestoreUiState())
    val state: StateFlow<RestoreUiState> = _state.asStateFlow()
    private var descriptor: KdfDescriptor? = null

    init {
        check()
    }

    fun check() {
        _state.value = RestoreUiState()
        viewModelScope.launch {
            _state.value = try {
                val found = coordinator.findBackup()
                descriptor = found
                if (found == null) {
                    RestoreUiState(RestoreStep.Done)
                } else {
                    RestoreUiState(RestoreStep.Offer, withPasskey = found.type == KdfDescriptor.Type.PASSKEY_PRF)
                }
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "could not look for a backup" }
                RestoreUiState(RestoreStep.Unreachable)
            } catch (e: MalformedDataException) {
                SafeLogger.w(TAG, e) { "the backup is not readable" }
                RestoreUiState(RestoreStep.Unreachable)
            }
        }
    }

    fun skip() {
        if (_state.value.step != RestoreStep.Restoring) _state.update { it.copy(step = RestoreStep.Done) }
    }

    fun restoreWithKey(input: String) {
        val key = try {
            RecoveryKey.parse(input)
        } catch (expected: MalformedDataException) {
            _state.update { it.copy(error = RestoreError.NotAKey) }
            return
        }
        restore(BackupCredential.Recovery(key), passkeyCredentialId = null) { key.destroy() }
    }

    fun startPasskey() {
        val backup = descriptor ?: return
        val request = PasskeyPrfJson.requestJson(
            rpId = relyingParty.rpId,
            challenge = CryptoRandom.bytes(CHALLENGE_BYTES),
            prfInput = PasskeyPrfJson.prfInput(backup),
            allowCredentialId = null,
        )
        _state.update { it.copy(pendingPasskeyRequestJson = request, error = null) }
    }

    fun onPasskeyResult(result: Result<String>) {
        _state.update { it.copy(pendingPasskeyRequestJson = null) }
        val json = result.getOrElse { error ->
            if (error !is GetCredentialException) throw error
            if (error !is GetCredentialCancellationException) _state.update { it.copy(error = RestoreError.PasskeyFailed) }
            return
        }
        val assertion = try {
            PasskeyPrfJson.parseAssertion(json)
        } catch (expected: PrfUnsupportedException) {
            _state.update { it.copy(error = RestoreError.PasskeyUnsupported) }
            return
        } catch (expected: SerializationException) {
            _state.update { it.copy(error = RestoreError.PasskeyFailed) }
            return
        }
        restore(BackupCredential.PasskeyPrf(assertion.output), assertion.credentialId) { wipeAll(assertion.output) }
    }

    private fun restore(credential: BackupCredential, passkeyCredentialId: String?, wipe: () -> Unit) {
        val backup = descriptor
        if (backup == null || _state.value.step != RestoreStep.Offer) return wipe()
        _state.update { it.copy(step = RestoreStep.Restoring, progress = 0f, error = null) }
        viewModelScope.launch {
            val outcome = try {
                coordinator.restore(backup, credential, passkeyCredentialId) { restored, total ->
                    if (total > 0) _state.update { it.copy(progress = (restored.toFloat() / total).coerceIn(0f, 1f)) }
                }
            } finally {
                wipe()
            }
            _state.update {
                when (outcome) {
                    RestoreOutcome.Restored -> it.copy(step = RestoreStep.Done)
                    RestoreOutcome.WrongKey -> it.copy(step = RestoreStep.Offer, error = RestoreError.WrongKey)
                    RestoreOutcome.Damaged -> it.copy(step = RestoreStep.Offer, error = RestoreError.Damaged)
                    RestoreOutcome.Unreachable -> it.copy(step = RestoreStep.Offer, error = RestoreError.Connection)
                }
            }
        }
    }

    private companion object {
        const val TAG = "RestoreBackup"
        const val CHALLENGE_BYTES = 32
    }
}
