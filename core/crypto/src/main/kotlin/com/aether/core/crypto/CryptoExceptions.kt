package com.aether.core.crypto

import com.aether.core.common.result.AppError
import com.aether.core.common.result.AppResult
import kotlinx.coroutines.CancellationException

/**
 * Root of all cryptographic failures. Messages are fixed strings: they never contain key material,
 * plaintext or identifiers, so they are safe to pass to [com.aether.core.common.log.SafeLogger].
 */
sealed class CryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Ciphertext/tag failed authentication, or a message is structurally invalid. */
class InvalidMessageException(message: String, cause: Throwable? = null) : CryptoException(message, cause)

/** Serialized data could not be parsed. */
class MalformedDataException(message: String, cause: Throwable? = null) : CryptoException(message, cause)

/** A signature over a prekey, certificate, log head or message did not verify. */
class InvalidSignatureException(message: String) : CryptoException(message)

/** A key is malformed (wrong length, low-order point, unknown type). */
class InvalidKeyException(message: String, cause: Throwable? = null) : CryptoException(message, cause)

/** The remote identity differs from the trusted one and the policy rejects it. */
class UntrustedIdentityException(message: String) : CryptoException(message)

/** A message key for this counter was already consumed (replay). */
class DuplicateMessageException(val counter: Int) : CryptoException("duplicate message")

/**
 * A sealed envelope opened and its certificate is valid, but the ratchet message inside could not be decrypted
 * ([cause]). The certified author is known, so it can be asked to send the message again.
 */
class SealedMessageException(val senderAccountId: String, val senderDeviceId: Int, override val cause: CryptoException) :
    CryptoException("sealed message could not be decrypted", cause)

/** No ratchet session exists for the peer and the message cannot bootstrap one. */
class NoSessionException(message: String) : CryptoException(message)

/** A referenced prekey (signed, one-time or post-quantum) is unknown or already consumed. */
class InvalidPreKeyException(message: String) : CryptoException(message)

/** Hardware keystore failures (key invalidated, user not authenticated, unavailable, corrupted blob). */
class KeyStoreFailureException(val reason: Reason, cause: Throwable? = null) : CryptoException(reason.description, cause) {
    enum class Reason(val description: String) {
        KEY_INVALIDATED("keystore key permanently invalidated"),
        USER_NOT_AUTHENTICATED("user authentication required"),
        UNAVAILABLE("keystore unavailable"),
        CORRUPTED("wrapped blob corrupted or tampered"),
    }
}

/** The backup credential (recovery key / passkey) does not match the backup header MAC. */
class WrongBackupKeyException : CryptoException("backup key does not match")

/** Maps a crypto failure onto the shared [AppError] hierarchy. */
fun CryptoException.toAppError(): AppError.Crypto = when (this) {
    is InvalidSignatureException -> AppError.Crypto.InvalidSignature
    is SealedMessageException -> cause.toAppError()
    is UntrustedIdentityException -> AppError.Crypto.UntrustedIdentity
    is NoSessionException -> AppError.Crypto.NoSession
    is DuplicateMessageException -> AppError.Crypto.DuplicateMessage(counter)
    is KeyStoreFailureException -> AppError.Crypto.KeyStore(reason.description)
    is InvalidMessageException, is MalformedDataException, is InvalidKeyException, is InvalidPreKeyException, is WrongBackupKeyException ->
        AppError.Crypto.DecryptionFailed
}

/** Runs [block] and converts [CryptoException]s into typed [AppResult] errors. */
inline fun <T> cryptoResult(block: () -> T): AppResult<T, AppError.Crypto> = try {
    AppResult.Ok(block())
} catch (e: CancellationException) {
    throw e
} catch (e: CryptoException) {
    AppResult.Err(e.toAppError())
}
