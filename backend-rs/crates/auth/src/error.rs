//! Service errors and Go's `WriteServiceError` mapping (contract 01 §1.5; first match wins).

use aether_core::http::ApiError;
use aether_store::StoreError;
use http::StatusCode;
use std::borrow::Cow;

/// A failure of an auth operation.
#[derive(Debug)]
pub enum Error {
    /// `auth: invalid request[: detail]` → 400.
    Invalid(Option<&'static str>),
    /// Malformed JSON or another verbatim 400 message.
    InvalidMsg(Cow<'static, str>),
    BadPhone,
    BadCode,
    Unauthorized,
    IdentityMismatch,
    RegistrationLocked,
    Forbidden,
    /// The operator set no join passcode, so passcode sign-up is off.
    PasscodeDisabled,
    /// Moderation suspended the account.
    AccountSuspended,
    TooManyAttempts,
    RateLimited,
    /// An SMS spend limit or the pre-key fetch budget is reached: 429 with `Retry-After` (milliseconds here,
    /// whole seconds rounded up on the wire).
    Throttled(u64),
    OtpUnavailable,
    SealedSenderUnavailable,
    KtUnavailable,
    NoAgreementKey,
    Store(StoreError),
    Internal(String),
}

pub type Result<T> = std::result::Result<T, Error>;

impl From<StoreError> for Error {
    fn from(e: StoreError) -> Error {
        Error::Store(e)
    }
}

impl From<ApiError> for Error {
    fn from(e: ApiError) -> Error {
        Error::InvalidMsg(e.message)
    }
}

impl Error {
    /// The response Go's `WriteServiceError` gives.
    pub fn api(self) -> ApiError {
        use StatusCode as S;
        match self {
            Error::Invalid(None) => ApiError::invalid("auth: invalid request"),
            Error::Invalid(Some(d)) => ApiError::invalid(format!("auth: invalid request: {d}")),
            Error::InvalidMsg(m) => ApiError::invalid(m),
            Error::BadPhone => ApiError::invalid("auth: phone number must be E.164 (+ and 8-15 digits)"),
            Error::BadCode => ApiError::new(S::UNAUTHORIZED, "bad_code", "wrong or expired code"),
            Error::Unauthorized => ApiError::new(S::UNAUTHORIZED, "unauthorized", "authentication failed"),
            Error::IdentityMismatch => ApiError::new(
                S::CONFLICT,
                "identity_mismatch",
                "auth: identity key does not match the registered identity",
            ),
            Error::RegistrationLocked => {
                ApiError::new(S::LOCKED, "registration_locked", "two-step verification PIN required")
            }
            Error::Forbidden => ApiError::new(S::FORBIDDEN, "forbidden", "not allowed for this device"),
            Error::PasscodeDisabled => {
                ApiError::new(S::FORBIDDEN, "passcode_disabled", "no join passcode is set on this server")
            }
            Error::AccountSuspended => ApiError::new(S::FORBIDDEN, "account_suspended", "this account is suspended"),
            Error::TooManyAttempts => ApiError::new(S::TOO_MANY_REQUESTS, "rate_limited", "auth: too many attempts"),
            Error::RateLimited => ApiError::new(S::TOO_MANY_REQUESTS, "rate_limited", "auth: rate limited"),
            Error::Throttled(ms) => {
                let secs = ms.div_ceil(1000).max(1);
                let e = ApiError::new(S::TOO_MANY_REQUESTS, "rate_limited", "auth: too many requests, retry later");
                match http::HeaderValue::from_str(&secs.to_string()) {
                    Ok(v) => e.with_header("retry-after", v),
                    Err(_) => e,
                }
            }
            Error::OtpUnavailable => {
                ApiError::new(S::SERVICE_UNAVAILABLE, "otp_unavailable", "auth: no OTP delivery configured")
            }
            Error::SealedSenderUnavailable => {
                ApiError::new(S::SERVICE_UNAVAILABLE, "sealed_sender_unavailable", "sealed sender is not configured")
            }
            Error::KtUnavailable => {
                ApiError::new(S::SERVICE_UNAVAILABLE, "kt_unavailable", "key transparency is not configured")
            }
            Error::NoAgreementKey => {
                ApiError::new(S::CONFLICT, "no_agreement_key", "publish the identity agreement key first")
            }
            Error::Store(StoreError::InvalidInput(_)) => ApiError::invalid("store: invalid input"),
            Error::Store(StoreError::NotFound) => ApiError::not_found(),
            Error::Store(StoreError::Conflict) => ApiError::new(S::CONFLICT, "conflict", "already exists"),
            Error::Store(StoreError::DeviceLimit) => {
                ApiError::new(S::CONFLICT, "device_limit", "at most 5 companion devices")
            }
            Error::Store(StoreError::Full) => ApiError::storage_full(),
            Error::Store(StoreError::QuotaExceeded) => {
                ApiError::new(S::PAYLOAD_TOO_LARGE, "quota_exceeded", "the account's storage quota is used up")
            }
            Error::Store(e) => {
                tracing::error!(error = %e, "auth: store failure");
                ApiError::internal()
            }
            Error::Internal(e) => {
                tracing::error!(error = %e, "auth: internal failure");
                ApiError::internal()
            }
        }
    }
}
