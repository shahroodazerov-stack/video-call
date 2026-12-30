package com.aether.feature.auth.phone

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.wipe
import com.aether.core.sync.account.PhoneVerification
import com.aether.feature.auth.data.AuthRepository
import com.aether.feature.auth.passkey.PasskeyCeremony
import com.aether.feature.auth.sms.SmsCodeExtractor
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AuthStep {
    /** Country + national number. */
    Phone,

    /** 6-digit SMS code (auto-filled through the SMS User Consent API). */
    Code,

    /** The number's account has Two-Step Verification: its 6-digit PIN unlocks re-registration. */
    Pin,

    /** Registered by phone: offer a passkey for passwordless re-authentication (skippable). */
    EnrollPasskey,

    /** Subtle passcode sign-up: step 1 enters the invitation passcode. */
    Passcode,

    /** Subtle passcode sign-up: step 2 enters the user's display name and opens Home directly. */
    PasscodeName,
}

@Immutable
data class PhoneAuthUiState(
    val step: AuthStep = AuthStep.Phone,
    val countries: ImmutableList<Country> = persistentListOf(),
    val country: Country? = null,
    /** What was typed: digits, with a leading "+" while an international number is being entered. */
    val number: String = "",
    /** [number] the way [country] writes it ("07400 123456"); display only, and it may lag behind [number]. */
    val formattedNumber: String = "",
    val e164: String? = null,
    /** [e164] in international display form ("+44 7400 123456"). */
    val internationalNumber: String? = null,
    val code: String = "",
    val pin: String = "",
    val passcode: String = "",
    val displayName: String = "",
    val busy: Boolean = false,
    val error: AuthError? = null,
    val resendInSeconds: Int = 0,
    /** A PIN was entered for a locked account; the next code completes re-registration with it. */
    val pinAccepted: Boolean = false,
) {
    val canSubmitNumber: Boolean get() = e164 != null && !busy
    val canContinuePasscode: Boolean get() = passcode.isNotBlank() && !busy
    val canSubmitPasscodeName: Boolean get() = passcode.isNotBlank() && displayName.isNotBlank() && !busy
}

/** One-shot navigation out of the auth flow. */
enum class AuthExit { ProfileSetup, Home }

/**
 * Phase 082 — phone number and passkey sign-up.
 *
 * Phone: country picker → libphonenumber validation → OTP (SMS User Consent auto-fill) → registered. If the gateway
 * answers 423 `registration_locked`, the account has Two-Step Verification: the code was consumed, so after the PIN
 * is entered the token is derived ([AuthRepository.registrationLockToken]) and a fresh code is requested; the next
 * verify carries the token. After a phone registration the user is offered a passkey for passwordless
 * re-authentication. Passkey: create a passkey-only account, or recover an existing account with one of its passkeys.
 */
@HiltViewModel
class PhoneAuthViewModel @Inject constructor(
    private val repository: AuthRepository,
    private val numbers: PhoneNumbers,
    private val defaultRegion: DefaultRegionSource,
    private val dispatchers: AetherDispatchers,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private val _state = MutableStateFlow(PhoneAuthUiState())
    val state: StateFlow<PhoneAuthUiState> = _state.asStateFlow()

    private val exits = Channel<AuthExit>(Channel.BUFFERED)
    val exit: Flow<AuthExit> = exits.receiveAsFlow()

    private var verification: PhoneVerification? = null
    private var lockToken: ByteArray? = null
    private var countdown: Job? = null

    /** The code request or PIN step in flight; leaving the step cancels it. A verification is never cancelled. */
    private var request: Job? = null
    private var verifying = false
    private var formatting: Job? = null

    init {
        viewModelScope.launch {
            val (countries, country) = withContext(dispatchers.default) {
                val all = numbers.countries(Locale.getDefault())
                val region = saved[KEY_REGION] ?: defaultRegion.regionCode()
                all to (all.firstOrNull { it.regionCode == region } ?: all.firstOrNull())
            }
            _state.update { it.copy(countries = countries.toImmutableList(), country = it.country ?: country) }
            restore()
        }
    }

    /** Android may end the process while the user reads the SMS in another app: go on where sign-up was. */
    private suspend fun restore() {
        val step = saved.get<String>(KEY_STEP)?.let(AuthStep::valueOf) ?: return
        if (step == AuthStep.EnrollPasskey) return _state.update { it.copy(step = step) }
        val phone = saved.get<String>(KEY_PHONE) ?: return
        val session = saved.get<String>(KEY_SESSION) ?: return
        verification = PhoneVerification(session, saved[KEY_EXPIRES] ?: 0, phone)
        val shown = display(phone)
        _state.update { it.copy(step = step, number = saved[KEY_NUMBER] ?: "", e164 = phone, internationalNumber = shown) }
    }

    fun selectCountry(country: Country) {
        _state.update { it.copy(country = country) }
        onNumberChanged(_state.value.number)
    }

    /**
     * Keeps exactly what was typed, at once: a text field whose value comes back later or reformatted loses digits
     * and misplaces the cursor. Validation and formatting follow in the background.
     */
    fun onNumberChanged(input: String) {
        val digits = input.filter(Char::isDigit).take(MAX_DIGITS)
        val number = if (input.trimStart().startsWith("+")) "+$digits" else digits
        _state.update { it.copy(number = number, formattedNumber = "", e164 = null, internationalNumber = null, error = null) }
        val country = _state.value.country ?: return
        formatting?.cancel()
        formatting = viewModelScope.launch {
            val (formatted, e164) = format(country, number)
            // A complete "+44 7400 123456" (pasted or auto-filled) picks its own country.
            val national = e164?.takeIf { number.startsWith("+") }?.let { withContext(dispatchers.default) { numbers.split(it) } }
            val owner = national?.let { (region, _) -> _state.value.countries.firstOrNull { it.regionCode == region } }
            if (national != null && owner != null) {
                _state.update { it.copy(country = owner) }
                return@launch onNumberChanged(national.second)
            }
            val shown = display(e164)
            _state.update { it.copy(formattedNumber = formatted, e164 = e164, internationalNumber = shown) }
        }
    }

    fun submitNumber() {
        val phone = _state.value.e164
        if (phone == null) {
            _state.update { it.copy(error = AuthError.InvalidNumber) }
            return
        }
        requestCode(phone)
    }

    fun resendCode() {
        val phone = _state.value.e164 ?: return
        if (_state.value.resendInSeconds > 0) return
        requestCode(phone)
    }

    /**
     * Back to the number step ("Wrong number?"); any entered PIN is forgotten, and a request still in flight is
     * dropped so it cannot move the screen on afterwards. Ignored while a code is being verified: the gateway may
     * already have registered this phone.
     */
    fun editNumber() {
        if (verifying) return
        request?.cancel()
        clearLock()
        verification = null
        saved.remove<String>(KEY_STEP)
        countdown?.cancel()
        _state.update {
            it.copy(
                step = AuthStep.Phone,
                code = "",
                pin = "",
                passcode = "",
                displayName = "",
                pinAccepted = false,
                busy = false,
                error = null,
                resendInSeconds = 0,
            )
        }
    }

    fun onCodeChanged(input: String) {
        val code = input.filter(Char::isDigit).take(SmsCodeExtractor.CODE_LENGTH)
        _state.update { it.copy(code = code, error = null) }
        if (code.length == SmsCodeExtractor.CODE_LENGTH) verifyCode(code)
    }

    fun onPinChanged(input: String) {
        val pin = input.filter(Char::isDigit).take(PIN_LENGTH)
        _state.update { it.copy(pin = pin, error = null) }
        if (pin.length == PIN_LENGTH) submitPin(pin)
    }

    fun openPasscodeLogin() {
        if (_state.value.busy) return
        _state.update { it.copy(step = AuthStep.Passcode, passcode = "", displayName = "", error = null) }
    }

    fun onPasscodeChanged(input: String) {
        _state.update { it.copy(passcode = input.take(MAX_PASSCODE_LENGTH), error = null) }
    }

    fun continueFromPasscode() {
        if (!_state.value.canContinuePasscode) return
        _state.update { it.copy(step = AuthStep.PasscodeName, error = null) }
    }

    fun onDisplayNameChanged(input: String) {
        _state.update { it.copy(displayName = input.take(MAX_DISPLAY_NAME_LENGTH), error = null) }
    }

    fun backFromPasscode() {
        if (_state.value.busy) return
        when (_state.value.step) {
            AuthStep.PasscodeName -> _state.update { it.copy(step = AuthStep.Passcode, error = null) }
            AuthStep.Passcode -> _state.update { it.copy(step = AuthStep.Phone, passcode = "", displayName = "", error = null) }
            else -> editNumber()
        }
    }

    fun submitPasscodeSignUp() {
        val current = _state.value
        if (!current.canSubmitPasscodeName) return
        val passcode = current.passcode.trim()
        val displayName = current.displayName.trim()
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                repository.registerWithPasscode(passcode = passcode, displayName = displayName)
                _state.update { it.copy(passcode = "", busy = false) }
                exits.send(AuthExit.Home)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "passcode sign-up failed" }
                val mapped = AuthErrors.forPasscode(e)
                _state.update {
                    if (mapped == AuthError.WrongPasscode) {
                        it.copy(step = AuthStep.Passcode, passcode = "", busy = false, error = mapped)
                    } else {
                        it.copy(busy = false, error = mapped)
                    }
                }
            }
        }
    }

    fun createPasskeyAccount(ceremony: PasskeyCeremony) = passkey { repository.createPasskeyAccount(ceremony) }

    fun recoverWithPasskey(ceremony: PasskeyCeremony) = passkey { repository.recoverWithPasskey(ceremony) }

    fun createAnonymousAccount() {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                repository.createAnonymousAccount()
                exits.send(AuthExit.ProfileSetup)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "anonymous PoW sign-up failed" }
                _state.update { it.copy(error = AuthErrors.forPhone(e, verifying = false)) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun enrollPasskey(ceremony: PasskeyCeremony) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                repository.enrollPasskey(ceremony)
                exits.send(AuthExit.ProfileSetup)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!AuthErrors.isCancellation(e)) SafeLogger.w(TAG, e) { "passkey enrollment failed" }
                val error = if (AuthErrors.isCancellation(e)) null else AuthErrors.forPasskey(e)
                _state.update { it.copy(error = error) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun skipPasskeyEnrollment() {
        viewModelScope.launch { exits.send(AuthExit.ProfileSetup) }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    override fun onCleared() {
        clearLock()
    }

    private suspend fun format(country: Country, input: String): Pair<String, String?> = withContext(dispatchers.default) {
        val formatted = if (input.startsWith("+")) input else numbers.formatAsYouType(country.regionCode, input)
        formatted to numbers.toE164(country.regionCode, input)
    }

    private suspend fun display(e164: String?): String? = e164?.let { withContext(dispatchers.default) { numbers.formatInternational(it) } }

    private fun requestCode(phone: String) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        request = viewModelScope.launch {
            try {
                awaitCode(repository.requestCode(phone))
                _state.update { it.copy(step = AuthStep.Code, code = "", busy = false) }
                startCountdown()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "code request failed" }
                _state.update { it.copy(busy = false, error = AuthErrors.forPhone(e, verifying = false)) }
            }
        }
    }

    /** The codes and PINs themselves are never saved. */
    private fun awaitCode(sent: PhoneVerification) {
        verification = sent
        saved[KEY_STEP] = AuthStep.Code.name
        saved[KEY_SESSION] = sent.sessionId
        saved[KEY_EXPIRES] = sent.expiresInSeconds
        saved[KEY_PHONE] = sent.phoneE164
        saved[KEY_NUMBER] = _state.value.number
        saved[KEY_REGION] = _state.value.country?.regionCode
    }

    private fun verifyCode(code: String) {
        val pending = verification ?: return run { _state.update { it.copy(error = AuthError.CodeExpired) } }
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        verifying = true
        viewModelScope.launch {
            try {
                repository.verifyCode(pending, code, lockToken)
                verification = null
                saved[KEY_STEP] = AuthStep.EnrollPasskey.name
                clearLock()
                countdown?.cancel()
                _state.update { it.copy(busy = false, step = AuthStep.EnrollPasskey, code = "", pin = "", resendInSeconds = 0) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onVerifyFailed(e)
            } finally {
                verifying = false
            }
        }
    }

    private fun onVerifyFailed(error: Exception) {
        if (AuthErrors.isRegistrationLocked(error)) {
            // The gateway consumed the code before checking the lock: the PIN step requests a fresh one.
            verification = null
            saved.remove<String>(KEY_STEP)
            val wrongPin = lockToken != null
            clearLock()
            countdown?.cancel()
            _state.update {
                it.copy(
                    busy = false,
                    step = AuthStep.Pin,
                    code = "",
                    pin = "",
                    pinAccepted = false,
                    resendInSeconds = 0,
                    error = if (wrongPin) AuthError.WrongPin else null,
                )
            }
            return
        }
        SafeLogger.w(TAG, error) { "code verification failed" }
        val mapped = AuthErrors.forPhone(error, verifying = true)
        if (mapped == AuthError.CodeExpired) {
            verification = null
            countdown?.cancel()
        }
        val expired = mapped == AuthError.CodeExpired
        _state.update { it.copy(busy = false, code = "", error = mapped, resendInSeconds = if (expired) 0 else it.resendInSeconds) }
    }

    private fun submitPin(pin: String) {
        val phone = _state.value.e164 ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        request = viewModelScope.launch {
            val chars = pin.toCharArray()
            try {
                clearLock()
                lockToken = repository.registrationLockToken(chars, phone)
                awaitCode(repository.requestCode(phone))
                _state.update { it.copy(busy = false, step = AuthStep.Code, code = "", pin = "", pinAccepted = true) }
                startCountdown()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, e) { "PIN step failed" }
                clearLock()
                _state.update { it.copy(busy = false, pin = "", error = AuthErrors.forPhone(e, verifying = false)) }
            } finally {
                chars.fill('\u0000')
            }
        }
    }

    private fun passkey(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                block()
                exits.send(AuthExit.ProfileSetup)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!AuthErrors.isCancellation(e)) SafeLogger.w(TAG, e) { "passkey sign-up failed" }
                val error = if (AuthErrors.isCancellation(e)) null else AuthErrors.forPasskey(e)
                _state.update { it.copy(error = error) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun startCountdown() {
        countdown?.cancel()
        countdown = viewModelScope.launch {
            for (left in RESEND_SECONDS downTo 0) {
                _state.update { it.copy(resendInSeconds = left) }
                if (left > 0) delay(SECOND_MILLIS)
            }
        }
    }

    private fun clearLock() {
        lockToken?.wipe()
        lockToken = null
    }

    companion object {
        const val PIN_LENGTH = 6
        const val RESEND_SECONDS = 60
        /** E.164 allows 15 digits; national forms add at most a short trunk prefix. */
        private const val MAX_DIGITS = 17
        private const val MAX_PASSCODE_LENGTH = 64
        private const val MAX_DISPLAY_NAME_LENGTH = 64
        private const val KEY_STEP = "step"
        private const val KEY_SESSION = "session"
        private const val KEY_EXPIRES = "expires"
        private const val KEY_PHONE = "phone"
        private const val KEY_NUMBER = "number"
        private const val KEY_REGION = "region"
        private const val SECOND_MILLIS = 1_000L
        private const val TAG = "PhoneAuth"
    }
}
