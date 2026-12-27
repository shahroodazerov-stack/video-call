package com.aether.feature.auth.number

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.network.http.ApiException
import com.aether.core.sync.account.PhoneVerification
import com.aether.feature.auth.phone.DefaultRegionSource
import com.aether.feature.auth.phone.PhoneNumbers
import com.aether.feature.auth.sms.SmsCodeExtractor
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ChangeNumberStep { Number, Code, Done }

enum class ChangeNumberError { InvalidNumber, WrongCode, WrongPin, NumberTaken, RateLimited, NotPrimary, Network, Unexpected }

@Immutable
data class ChangeNumberUiState(
    val step: ChangeNumberStep = ChangeNumberStep.Number,
    val number: String = "",
    val code: String = "",
    val pin: String = "",
    /** The account has a Two-Step PIN, so the change needs it. */
    val needsPin: Boolean = false,
    val busy: Boolean = false,
    val error: ChangeNumberError? = null,
)

/** Changing the number: the new number, then the code sent to it (and the Two-Step PIN when the account has one). */
@HiltViewModel
class ChangeNumberViewModel @Inject constructor(
    private val gateway: ChangeNumberGateway,
    private val numbers: PhoneNumbers,
    private val region: DefaultRegionSource,
    private val dispatchers: AetherDispatchers,
) : ViewModel() {
    private val _state = MutableStateFlow(ChangeNumberUiState())
    val state: StateFlow<ChangeNumberUiState> = _state.asStateFlow()
    private var verification: PhoneVerification? = null

    fun onNumberChanged(value: String) = _state.update { it.copy(number = value.take(MAX_NUMBER), error = null) }

    fun onCodeChanged(value: String) =
        _state.update { it.copy(code = value.filter(Char::isDigit).take(SmsCodeExtractor.CODE_LENGTH), error = null) }

    fun onPinChanged(value: String) = _state.update { it.copy(pin = value.filter(Char::isDigit).take(PIN_LENGTH), error = null) }

    fun sendCode() = work {
        val input = _state.value.number
        val phone = withContext(dispatchers.default) { numbers.toE164(region.regionCode(), input) }
        if (phone == null) {
            _state.update { it.copy(error = ChangeNumberError.InvalidNumber) }
        } else {
            verification = gateway.requestCode(phone)
            _state.update { it.copy(step = ChangeNumberStep.Code, code = "") }
        }
    }

    fun confirm() = work {
        val sent = verification ?: return@work
        val state = _state.value
        val pin = state.pin.takeIf { state.needsPin }?.toCharArray()
        try {
            gateway.confirm(sent, state.code, pin)
            _state.update { it.copy(step = ChangeNumberStep.Done, code = "", pin = "") }
        } finally {
            pin?.fill('\u0000')
        }
    }

    /** Back from the code to the number; false when there is nowhere to go back to inside this screen. */
    fun back(): Boolean {
        if (_state.value.step != ChangeNumberStep.Code || _state.value.busy) return false
        verification = null
        _state.update { it.copy(step = ChangeNumberStep.Number, code = "", pin = "", error = null) }
        return true
    }

    private fun work(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: IOException) {
                SafeLogger.w(TAG, e) { "number change failed" }
                onFailed(e)
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun onFailed(e: IOException) = _state.update {
        if (e !is ApiException) return@update it.copy(error = ChangeNumberError.Network)
        when (e.status) {
            LOCKED -> it.copy(needsPin = true, pin = "", error = ChangeNumberError.WrongPin.takeIf { _ -> it.needsPin })
            UNAUTHORIZED -> it.copy(code = "", error = ChangeNumberError.WrongCode)
            CONFLICT -> it.copy(error = ChangeNumberError.NumberTaken)
            TOO_MANY_REQUESTS -> it.copy(error = ChangeNumberError.RateLimited)
            FORBIDDEN -> it.copy(error = ChangeNumberError.NotPrimary)
            BAD_REQUEST -> it.copy(error = ChangeNumberError.InvalidNumber)
            else -> it.copy(error = ChangeNumberError.Unexpected)
        }
    }

    companion object {
        const val PIN_LENGTH = 6
        private const val MAX_NUMBER = 24
        private const val BAD_REQUEST = 400
        private const val UNAUTHORIZED = 401
        private const val FORBIDDEN = 403
        private const val CONFLICT = 409
        private const val LOCKED = 423
        private const val TOO_MANY_REQUESTS = 429
        private const val TAG = "ChangeNumber"
    }
}
