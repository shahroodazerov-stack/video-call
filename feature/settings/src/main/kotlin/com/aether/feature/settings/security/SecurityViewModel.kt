package com.aether.feature.settings.security

import androidx.compose.runtime.Immutable
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.crypto.keystore.HardwareKeyManager
import com.aether.core.crypto.keystore.KeySecurityLevel
import com.aether.core.crypto.keystore.MasterKeySpec
import com.aether.core.crypto.transparency.AuditEventType
import com.aether.core.crypto.transparency.AuditVerification
import com.aether.core.database.dao.DeviceDao
import com.aether.core.database.dao.UserDao
import com.aether.core.database.model.DevicePlatform
import com.aether.core.database.prefs.SecurityPreferences
import com.aether.core.database.prefs.SecurityPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class PasskeyUi(val credentialId: String, val label: String, val createdAtMillis: Long, val lastUsedAtMillis: Long?)

@Immutable
data class SessionUi(
    val deviceId: Int,
    val name: String?,
    val platform: DevicePlatform,
    val isCurrent: Boolean,
    val lastActiveAtMillis: Long?,
    val locationHint: String?,
)

@Immutable
data class AuditEntryUi(val sequence: Long, val type: AuditEventType, val atMillis: Long)

/** Integrity of the tamper-evident audit chain. */
@Immutable
sealed interface AuditIntegrity {
    data object Checking : AuditIntegrity

    data class Intact(val entries: Int) : AuditIntegrity

    data class Tampered(val atSequence: Long) : AuditIntegrity
}

/** One-shot feedback shown in a snackbar-like banner. */
@Immutable
sealed interface SecurityMessage {
    data object PinEnabled : SecurityMessage

    data object PinChanged : SecurityMessage

    data object PinDisabled : SecurityMessage

    data class PinWrong(val attemptsRemaining: Int) : SecurityMessage

    data class PinLocked(val untilMillis: Long) : SecurityMessage

    data object PasskeyAdded : SecurityMessage

    data object PasskeyCancelled : SecurityMessage

    data object PasskeyFailed : SecurityMessage

    data object PasskeyRemoved : SecurityMessage
}

@Immutable
data class SecurityUiState(
    val keystoreLevel: KeySecurityLevel? = null,
    val passkeys: ImmutableList<PasskeyUi> = persistentListOf(),
    val pin: TwoStepPinStatus = TwoStepPinStatus(),
    val preferences: SecurityPreferences = SecurityPreferences(),
    val sessions: ImmutableList<SessionUi> = persistentListOf(),
    val auditEntries: ImmutableList<AuditEntryUi> = persistentListOf(),
    val auditIntegrity: AuditIntegrity = AuditIntegrity.Checking,
    val pendingPasskeyRequestJson: String? = null,
    val busy: Boolean = false,
    val message: SecurityMessage? = null,
) {
    /** Count of identity-key changes recorded in the audit log (safety-number change alerts). */
    val securityCodeChanges: Int get() = auditEntries.count { it.type == AuditEventType.IDENTITY_KEY_CHANGED }
}

private data class LocalState(
    val keystoreLevel: KeySecurityLevel? = null,
    val auditEntries: ImmutableList<AuditEntryUi> = persistentListOf(),
    val auditIntegrity: AuditIntegrity = AuditIntegrity.Checking,
    val pendingPasskeyRequestJson: String? = null,
    val busy: Boolean = false,
    val message: SecurityMessage? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SecurityViewModel @Inject constructor(
    private val pinManager: TwoStepPinManager,
    private val passkeyGateway: PasskeyGateway,
    private val keyManager: HardwareKeyManager,
    private val auditLogProvider: SecurityAuditLogProvider,
    private val securityPreferences: SecurityPreferencesRepository,
    val passkeyCreator: PasskeyCreator,
    private val dispatchers: AetherDispatchers,
    userDao: UserDao,
    deviceDao: DeviceDao,
) : ViewModel() {

    private val local = MutableStateFlow(LocalState())

    private val sessions = userDao.observeSelf().flatMapLatest { self ->
        if (self == null) flowOf(emptyList()) else deviceDao.observeForUser(self.id)
    }.map { devices ->
        devices.filter { it.revokedAt == null }.map {
            SessionUi(
                deviceId = it.deviceId,
                name = it.name,
                platform = it.platform,
                isCurrent = it.isCurrentDevice,
                lastActiveAtMillis = it.lastActiveAt?.toEpochMilli(),
                locationHint = it.lastLocationHint,
            )
        }.toImmutableList()
    }

    private val passkeys = passkeyGateway.passkeys.map { list ->
        list.sortedByDescending { it.createdAtMillis }
            .map { PasskeyUi(it.credentialId, it.label, it.createdAtMillis, it.lastUsedAtMillis) }
            .toImmutableList()
    }

    val state: StateFlow<SecurityUiState> = combine(
        local,
        passkeys,
        pinManager.status,
        securityPreferences.preferences,
        sessions,
    ) { local, passkeys, pin, prefs, sessions ->
        SecurityUiState(
            keystoreLevel = local.keystoreLevel,
            passkeys = passkeys,
            pin = pin,
            preferences = prefs,
            sessions = sessions,
            auditEntries = local.auditEntries,
            auditIntegrity = local.auditIntegrity,
            pendingPasskeyRequestJson = local.pendingPasskeyRequestJson,
            busy = local.busy,
            message = local.message,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), SecurityUiState())

    init {
        viewModelScope.launch { pinManager.refresh() }
        viewModelScope.launch {
            val level = withContext(dispatchers.io) { keyManager.securityLevel(MasterKeySpec.STORAGE) }
            local.update { it.copy(keystoreLevel = level) }
        }
        refreshAudit()
    }

    fun refreshAudit() {
        viewModelScope.launch {
            local.update { it.copy(auditIntegrity = AuditIntegrity.Checking) }
            val log = auditLogProvider.get()
            val integrity = when (val result = log.verify()) {
                is AuditVerification.Intact -> AuditIntegrity.Intact(result.entries)
                is AuditVerification.Tampered -> AuditIntegrity.Tampered(result.atSequence)
            }
            val entries = runCatching { log.entries() }.getOrDefault(emptyList())
                .sortedByDescending { it.sequence }
                .take(MAX_AUDIT_ENTRIES)
                .map { AuditEntryUi(it.sequence, it.type, it.timestampMillis) }
                .toImmutableList()
            local.update { it.copy(auditIntegrity = integrity, auditEntries = entries) }
        }
    }

    fun enablePin(pin: CharArray) = pinAction {
        pinManager.enable(pin)
        SecurityMessage.PinEnabled
    }

    fun changePin(current: CharArray, new: CharArray) = pinAction {
        pinManager.change(current, new).toMessage(SecurityMessage.PinChanged)
    }

    fun disablePin(current: CharArray) = pinAction {
        pinManager.disable(current).toMessage(SecurityMessage.PinDisabled)
    }

    private fun pinAction(block: suspend () -> SecurityMessage) {
        viewModelScope.launch {
            local.update { it.copy(busy = true) }
            val message = try {
                block()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "two-step PIN update failed" }
                SecurityMessage.PinWrong(0)
            }
            local.update { it.copy(busy = false, message = message) }
        }
    }

    private fun PinVerification.toMessage(success: SecurityMessage): SecurityMessage = when (this) {
        PinVerification.Correct -> success
        is PinVerification.Wrong -> SecurityMessage.PinWrong(attemptsRemainingBeforeLockout)
        is PinVerification.LockedOut -> SecurityMessage.PinLocked(untilMillis)
        PinVerification.NotEnabled -> SecurityMessage.PinDisabled
    }

    fun setSafetyNumberAlerts(enabled: Boolean) {
        viewModelScope.launch { securityPreferences.setSafetyNumberChangeAlerts(enabled) }
    }

    fun setBlockSendOnVerifiedChange(enabled: Boolean) {
        viewModelScope.launch { securityPreferences.setBlockSendOnVerifiedChange(enabled) }
    }

    fun setPinReminders(enabled: Boolean) {
        viewModelScope.launch { securityPreferences.setTwoStepPinReminders(enabled) }
    }

    fun setIncognitoKeyboard(enabled: Boolean) {
        viewModelScope.launch { securityPreferences.setIncognitoKeyboard(enabled) }
    }

    fun setAppLock(enabled: Boolean) {
        viewModelScope.launch { securityPreferences.setAppLock(enabled) }
    }

    /** Fetches a server challenge; the screen then runs the platform UI with [SecurityUiState.pendingPasskeyRequestJson]. */
    fun startPasskeyCreation() {
        viewModelScope.launch {
            local.update { it.copy(busy = true) }
            val json = try {
                passkeyGateway.registrationOptionsJson()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "passkey options unavailable" }
                null
            }
            local.update {
                it.copy(
                    busy = json != null,
                    pendingPasskeyRequestJson = json,
                    message = if (json == null) SecurityMessage.PasskeyFailed else null,
                )
            }
        }
    }

    /** Called by the screen after the platform UI finished (or threw). */
    fun onPasskeyResult(result: Result<String>) {
        viewModelScope.launch {
            local.update { it.copy(pendingPasskeyRequestJson = null) }
            val message = result.fold(
                onSuccess = { json ->
                    try {
                        passkeyGateway.completeRegistration(json)
                        SecurityMessage.PasskeyAdded
                    } catch (e: IOException) {
                        SafeLogger.w(TAG, e) { "passkey registration rejected" }
                        SecurityMessage.PasskeyFailed
                    }
                },
                onFailure = { error ->
                    when (error) {
                        is CreateCredentialCancellationException -> SecurityMessage.PasskeyCancelled
                        is CreateCredentialException -> SecurityMessage.PasskeyFailed
                        else -> throw error
                    }
                },
            )
            local.update { it.copy(busy = false, message = message) }
        }
    }

    fun removePasskey(credentialId: String) {
        viewModelScope.launch {
            val message = try {
                passkeyGateway.revoke(credentialId)
                SecurityMessage.PasskeyRemoved
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "passkey revoke failed" }
                SecurityMessage.PasskeyFailed
            }
            local.update { it.copy(message = message) }
        }
    }

    fun consumeMessage() = local.update { it.copy(message = null) }

    private companion object {
        const val TAG = "SecurityCenter"
        const val STOP_TIMEOUT_MILLIS = 5_000L
        const val MAX_AUDIT_ENTRIES = 50
    }
}
