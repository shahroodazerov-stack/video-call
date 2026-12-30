//! Registration, access tokens, the device registry, prekeys and account management: every route of the Go
//! gateway's `auth` package (contracts 01 and 02), on the embedded store.
//!
//! Cross-service effects go through hooks installed after construction: phone-number publication for contact
//! discovery ([`Discovery`]), purging an account's blobs ([`AccountPurger`]), closing a deleted account's live
//! relay sessions ([`SessionRevoker`]) and SMS delivery ([`OtpSender`]).

mod body;
pub mod cbor;
mod error;
pub mod fetch;
mod handlers;
pub mod kt;
pub mod passcode;
pub mod phone;
pub mod sealed;
pub mod webauthn;

use aether_core::{Authenticator, Clock, Ulid};
use aether_store::Store;
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, OnceLock, RwLock};
use std::time::Duration;

pub use error::Error;
pub use handlers::{ANONYMOUS_POW_DIFFICULTY_BITS, routes, solve_anonymous_pow, verify_anonymous_pow, wire_bundle};
pub use passcode::PasscodeVerifier;

/// A boxed, sendable future.
pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// Delivers one-time codes (the Go webhook sender).
pub trait OtpSender: Send + Sync {
    /// Sends `code` to `e164`, valid for `ttl`.
    fn send<'a>(&'a self, e164: &'a str, code: &'a str, ttl: Duration) -> BoxFuture<'a, Result<(), String>>;
}

/// Contact-discovery entries for verified numbers (the OPRF directory).
pub trait Discovery: Send + Sync {
    /// The `(bucket, tag)` published for `e164`.
    fn entry(&self, e164: &str) -> Result<(i32, Vec<u8>), String>;
}

/// Deletes an account's objects outside the store (media chunks, backups); returns how many were removed.
pub trait AccountPurger: Send + Sync {
    fn purge(&self, user: Ulid) -> BoxFuture<'_, Result<u64, String>>;
}

/// Ends the live relay sessions of a deleted account's devices.
pub trait SessionRevoker: Send + Sync {
    fn revoke(&self, user: Ulid, devices: &[u8]);
}

/// Static configuration.
#[derive(Debug, Clone)]
pub struct AuthConfig {
    /// HMAC key for phone hashes (≥ 32 bytes).
    pub pepper: Vec<u8>,
    /// A fixed accepted code that disables SMS (development only); empty in production.
    pub dev_otp: String,
    pub rp: webauthn::RelyingParty,
    /// Optional Argon2id verifier for `POST /v1/auth/passcode/register` (`None` disables passcode sign-up).
    pub join_passcode: Option<PasscodeVerifier>,
}

#[derive(Default)]
struct Hooks {
    sender: Option<Arc<dyn OtpSender>>,
    discovery: Option<Arc<dyn Discovery>>,
    purgers: Vec<Arc<dyn AccountPurger>>,
    revoker: Option<Arc<dyn SessionRevoker>>,
}

/// The auth service.
pub struct AuthService {
    store: Store,
    auth: Authenticator,
    clock: Clock,
    cfg: AuthConfig,
    otp_rate: phone::Limiter,
    delete_lock_rate: phone::Limiter,
    sms_budget: phone::SmsBudget,
    passcode_budget: phone::SmsBudget,
    fetch_budget: fetch::FetchBudget,
    hooks: RwLock<Hooks>,
    sender_certs: OnceLock<sealed::SenderCertificates>,
    kt_log: OnceLock<kt::KtLog>,
}

impl AuthService {
    pub fn new(store: Store, auth: Authenticator, clock: Clock, cfg: AuthConfig) -> Arc<AuthService> {
        Arc::new(AuthService {
            store,
            auth,
            clock,
            cfg,
            otp_rate: phone::Limiter::new(Duration::from_secs(30)),
            delete_lock_rate: phone::Limiter::new(Duration::from_secs(30)),
            sms_budget: phone::SmsBudget::new(phone::SmsLimits::default()),
            passcode_budget: phone::SmsBudget::new(phone::SmsLimits { per_network_hourly: 20, global_hourly: 2000 }),
            fetch_budget: fetch::FetchBudget::new(fetch::FetchLimits::default()),
            hooks: RwLock::new(Hooks::default()),
            sender_certs: OnceLock::new(),
            kt_log: OnceLock::new(),
        })
    }

    /// Enables `GET /v1/certificate/sender` (once; later calls are ignored). Without it the route answers 503.
    pub fn set_sender_certificates(&self, certs: sealed::SenderCertificates) {
        let _ = self.sender_certs.set(certs);
    }

    /// Enables `GET /v1/kt/{user}` (once; later calls are ignored). Without it the route answers 503.
    pub fn set_kt_log(&self, log: kt::KtLog) {
        let _ = self.kt_log.set(log);
    }

    /// The token verifier shared with other services.
    pub fn authenticator(&self) -> &Authenticator {
        &self.auth
    }

    /// Replaces the default [`phone::SmsLimits`] (10 codes an hour per network, 1000 per gateway).
    pub fn set_sms_limits(&self, limits: phone::SmsLimits) {
        self.sms_budget.set_limits(limits);
    }

    /// Replaces the default [`fetch::FetchLimits`] (20 bundle fetches an hour per requester and target user, 600
    /// per requester).
    pub fn set_fetch_limits(&self, limits: fetch::FetchLimits) {
        self.fetch_budget.set_limits(limits);
    }

    pub fn set_otp_sender(&self, s: Arc<dyn OtpSender>) {
        if let Ok(mut h) = self.hooks.write() {
            h.sender = Some(s);
        }
    }

    pub fn set_discovery(&self, d: Arc<dyn Discovery>) {
        if let Ok(mut h) = self.hooks.write() {
            h.discovery = Some(d);
        }
    }

    /// Appends a purger (they run in registration order; the first failure stops the deletion).
    pub fn add_purger(&self, p: Arc<dyn AccountPurger>) {
        if let Ok(mut h) = self.hooks.write() {
            h.purgers.push(p);
        }
    }

    pub fn set_revoker(&self, r: Arc<dyn SessionRevoker>) {
        if let Ok(mut h) = self.hooks.write() {
            h.revoker = Some(r);
        }
    }

    fn sender(&self) -> Option<Arc<dyn OtpSender>> {
        self.hooks.read().ok().and_then(|h| h.sender.clone())
    }

    fn discovery(&self) -> Option<Arc<dyn Discovery>> {
        self.hooks.read().ok().and_then(|h| h.discovery.clone())
    }

    fn purgers(&self) -> Vec<Arc<dyn AccountPurger>> {
        self.hooks.read().map(|h| h.purgers.clone()).unwrap_or_default()
    }

    fn revoker(&self) -> Option<Arc<dyn SessionRevoker>> {
        self.hooks.read().ok().and_then(|h| h.revoker.clone())
    }
}
