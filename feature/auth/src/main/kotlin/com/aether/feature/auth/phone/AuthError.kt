package com.aether.feature.auth.phone

import androidx.compose.runtime.Immutable
import com.aether.core.network.http.ApiException
import com.aether.feature.auth.passkey.NoPasskeyException
import com.aether.feature.auth.passkey.PasskeyCancelledException
import com.aether.feature.auth.passkey.PasskeyFailedException
import java.io.IOException

/** User-facing failure of a sign-up step. */
@Immutable
sealed interface AuthError {
    data object InvalidNumber : AuthError
    data object WrongCode : AuthError

    /** The code was consumed (too many wrong attempts, or expired): a new one must be requested. */
    data object CodeExpired : AuthError
    data class RateLimited(val retryAfterSeconds: Long?) : AuthError
    data object WrongPin : AuthError
    data object WrongPasscode : AuthError

    data object PasscodeDisabled : AuthError
    data object SmsUnavailable : AuthError

    /** Moderation closed this account. */
    data object AccountSuspended : AuthError
    data object NoPasskey : AuthError
    data object PasskeyFailed : AuthError
    data object PasskeyInUse : AuthError
    data object Network : AuthError
    data object Unexpected : AuthError
}

/** Outcome classes of a failed gateway call (`backend/internal/auth/http.go` `WriteServiceError`). */
internal object AuthErrors {
    const val REGISTRATION_LOCKED = 423
    private const val TOO_MANY_REQUESTS = 429
    private const val UNAUTHORIZED = 401
    private const val BAD_REQUEST = 400
    private const val CONFLICT = 409
    private const val UNAVAILABLE = 503
    private const val MILLIS_PER_SECOND = 1_000L

    fun isRegistrationLocked(error: Throwable): Boolean = error is ApiException && error.status == REGISTRATION_LOCKED

    fun isCancellation(error: Throwable): Boolean = error is PasskeyCancelledException

    /** Maps a failure while requesting or verifying a code. */
    fun forPhone(error: Throwable, verifying: Boolean): AuthError = when {
        error is ApiException && error.status == TOO_MANY_REQUESTS && verifying -> AuthError.CodeExpired
        error is ApiException && error.status == TOO_MANY_REQUESTS -> AuthError.RateLimited(error.retryAfterMillis?.div(MILLIS_PER_SECOND))
        error is ApiException && (error.errorCode == "bad_code" || error.status == UNAUTHORIZED) -> AuthError.WrongCode
        error is ApiException && error.status == BAD_REQUEST -> if (verifying) AuthError.WrongCode else AuthError.InvalidNumber
        error is ApiException && (error.errorCode == "otp_unavailable" || error.status == UNAVAILABLE) -> AuthError.SmsUnavailable
        else -> generic(error)
    }

    fun forPasscode(error: Throwable): AuthError = when {
        error is ApiException && error.status == TOO_MANY_REQUESTS -> AuthError.RateLimited(error.retryAfterMillis?.div(MILLIS_PER_SECOND))
        error is ApiException && error.errorCode == "passcode_disabled" -> AuthError.PasscodeDisabled
        error is ApiException && (error.status == UNAUTHORIZED || error.errorCode == "invalid_passcode" || error.status == BAD_REQUEST) ->
            AuthError.WrongPasscode
        else -> generic(error)
    }

    fun forPasskey(error: Throwable): AuthError = when {
        error is NoPasskeyException -> AuthError.NoPasskey
        error is PasskeyFailedException -> AuthError.PasskeyFailed
        error is ApiException && error.status == CONFLICT -> AuthError.PasskeyInUse
        error is ApiException && error.status == UNAUTHORIZED -> AuthError.PasskeyFailed
        else -> generic(error)
    }

    private fun generic(error: Throwable): AuthError = when {
        error is ApiException && error.errorCode == "account_suspended" -> AuthError.AccountSuspended
        error is ApiException -> AuthError.Unexpected
        error is IOException -> AuthError.Network
        else -> AuthError.Unexpected
    }
}
