//! Route handlers. Each "processing order" of contracts 01/02 is followed step by step: the first failing step
//! decides the response, and single-use state is consumed exactly where Go consumes it.

use crate::body::{self, Reg};
use crate::error::{Error, Result};
use crate::phone::{self, DELETE_CODE_DOMAIN};
use crate::webauthn::ed25519_verify;
use crate::{AuthService, BoxFuture};
use aether_core::b64;
use aether_core::clock::rfc3339_ms;
use aether_core::http::{self as h, ApiError, BodyError, Request, Response, json, protobuf, read_body};
use aether_core::token::key_fingerprint;
use aether_core::{Params, Principal, Router, Ulid};
use aether_proto::wire;
use aether_store::{
    AccountDeletion, AccountPasskey, Challenge, ChallengePurpose, DeletionChannel, Device, IdentityAgreement,
    PushEndpoint, PushKind, Registration, StoreError, User, VerificationSession,
};
use bytes::Bytes;
use http::header::CONTENT_TYPE;
use http::{HeaderValue, StatusCode};
use prost::Message;
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::future::Future;
use std::sync::Arc;
use std::time::Duration;
use subtle::ConstantTimeEq;

type Svc = Arc<AuthService>;

const OTP_TTL_MS: i64 = 10 * 60 * 1000;
const OTP_MAX_ATTEMPTS: i32 = 5;
const CHALLENGE_TTL_MS: i64 = 2 * 60 * 1000;
const LINK_TTL_MS: i64 = 10 * 60 * 1000;
const PROVISIONING_TTL_MS: i64 = 10 * 60 * 1000;
const HISTORY_TTL_MS: i64 = 24 * 3600 * 1000;
const MAX_ONE_TIME_UPLOAD: usize = 200;
const PQ_KEY_BYTES: usize = 1184;
const MAX_PUSH_ADDRESS: usize = 2048;
/// Every device id an account can have: a new registration replaces them all.
const ALL_DEVICES: [u8; 6] = [1, 2, 3, 4, 5, 6];
const _: () = assert!(ALL_DEVICES.len() == aether_store::MAX_DEVICES as usize);
const MAX_ENVELOPE: usize = 16 * 1024;
const MAX_HISTORY_CHUNK: usize = 1 << 20;
const AUTH_DOMAIN: &[u8] = b"AETHER-AUTH-V1";
const DELETE_DOMAIN: &[u8] = b"AETHER-DELETE-V1";
const ANON_POW_DOMAIN: &[u8] = b"AETHER-ANON-POW-V1";
/// Leading zero bits required on `SHA-256("AETHER-ANON-POW-V1" || challenge || auth_key || pow_nonce_be)`.
pub const ANONYMOUS_POW_DIFFICULTY_BITS: u8 = 14;

/// Registers every route of the auth package.
pub fn routes(svc: &Svc, r: &mut Router) {
    anon(r, svc, "POST /v1/auth/phone/start", |s, req, _| s.phone_start(req, Vec::new()));
    anon(r, svc, "POST /v1/auth/phone/verify", |s, req, _| s.phone_verify(req));
    anon(r, svc, "POST /v1/auth/passkey/register/start", |s, _, _| s.passkey_register_start());
    anon(r, svc, "POST /v1/auth/passkey/register/finish", |s, req, _| s.passkey_register_finish(req));
    anon(r, svc, "POST /v1/auth/passkey/login/start", |s, _, _| s.passkey_login_start());
    anon(r, svc, "POST /v1/auth/passkey/login/finish", |s, req, _| s.passkey_login_finish(req));
    anon(r, svc, "POST /v1/auth/anonymous/challenge", |s, _, _| s.anonymous_challenge());
    anon(r, svc, "POST /v1/auth/anonymous/register", |s, req, _| s.anonymous_register(req));
    anon(r, svc, "POST /v1/auth/passcode/register", |s, req, _| s.passcode_register(req));
    anon(r, svc, "POST /v1/auth/challenge", |s, req, _| s.challenge(req));
    anon(r, svc, "POST /v1/auth/token", |s, req, _| s.token(req));

    authed(r, svc, "GET /v1/devices", |s, p, _, _| s.list_devices(p));
    authed(r, svc, "POST /v1/devices", |s, p, req, _| s.add_device(p, req));
    authed(r, svc, "DELETE /v1/devices/{device}", |s, p, _, a| s.remove_device(p, a));
    authed(r, svc, "PUT /v1/devices/self/push", |s, p, req, _| s.set_push(p, req));
    authed(r, svc, "DELETE /v1/devices/self/push", |s, p, _, _| s.clear_push(p));
    authed(r, svc, "PUT /v1/keys", |s, p, req, _| s.put_keys(p, req));
    authed(r, svc, "GET /v1/keys/count", |s, p, _, _| s.key_count(p));
    authed(r, svc, "GET /v1/keys/{user}/{device}", |s, p, _, a| s.bundle(p, a));
    authed(r, svc, "GET /v1/certificate/sender", |s, p, _, _| s.sender_certificate(p));
    authed(r, svc, "GET /v1/kt/{user}", |s, _, req, a| s.kt_proof(req, a));
    authed(r, svc, "GET /v1/kt/consistency", |s, _, req, _| s.kt_consistency(req));

    authed(r, svc, "POST /v1/account/phone/start", |s, p, req, _| s.change_phone_start(p, req));
    authed(r, svc, "POST /v1/account/phone/verify", |s, p, req, _| s.change_phone_verify(p, req));
    authed(r, svc, "PUT /v1/account/registration-lock", |s, p, req, _| s.set_lock(p, req));
    authed(r, svc, "DELETE /v1/account/registration-lock", |s, p, _, _| s.clear_lock(p));
    authed(r, svc, "PUT /v1/account/delivery-key", |s, p, req, _| s.set_delivery_key(p, req));
    authed(r, svc, "DELETE /v1/account/delivery-key", |s, p, _, _| s.clear_delivery_key(p));
    authed(r, svc, "POST /v1/account/passkeys/start", |s, p, _, _| s.add_passkey_start(p));
    authed(r, svc, "POST /v1/account/passkeys/finish", |s, p, req, _| s.add_passkey_finish(p, req));
    authed(r, svc, "GET /v1/account/passkeys", |s, p, _, _| s.list_passkeys(p));
    authed(r, svc, "DELETE /v1/account/passkeys/{credential}", |s, p, _, a| s.remove_passkey(p, a));
    authed(r, svc, "POST /v1/devices/link-code", |s, p, _, _| s.link_code(p));
    authed(r, svc, "PUT /v1/provisioning/{id}", |s, p, req, a| s.put_provisioning(p, req, a));
    anon(r, svc, "GET /v1/provisioning/{id}", |s, _, a| s.take_provisioning(a));
    anon(r, svc, "POST /v1/devices/link", |s, req, _| s.link_device(req));
    authed(r, svc, "PUT /v1/history/{transfer}/{index}", |s, p, req, a| s.put_history(p, req, a));
    authed(r, svc, "GET /v1/history/{transfer}/{index}", |s, p, _, a| s.get_history(p, a));
    authed(r, svc, "DELETE /v1/history/{transfer}", |s, p, _, a| s.delete_history(p, a));
    authed(r, svc, "POST /v1/account/delete/challenge", |s, p, _, _| s.delete_challenge(p));
    anon(r, svc, "DELETE /v1/account", |s, req, _| s.delete_account(req));
    anon(r, svc, "POST /v1/account/delete/web/start", |s, req, _| s.phone_start(req, DELETE_CODE_DOMAIN.to_vec()));
    anon(r, svc, "POST /v1/account/delete/web/confirm", |s, req, _| s.web_confirm(req));

    for (path, ctype, data) in WEB_PAGES {
        r.route(path, move |_, _| async move { static_page(ctype, data) });
    }
}

const WEB_PAGES: [(&str, &str, &[u8]); 3] = [
    ("GET /account/delete", "text/html; charset=utf-8", include_bytes!("../web/delete.html")),
    ("GET /account/delete/delete.js", "text/javascript; charset=utf-8", include_bytes!("../web/delete.js")),
    ("GET /account/delete/delete.css", "text/css; charset=utf-8", include_bytes!("../web/delete.css")),
];

fn static_page(ctype: &'static str, data: &'static [u8]) -> Response {
    let mut r = Response::new(h::full(Bytes::from_static(data)));
    let hd = r.headers_mut();
    hd.insert(CONTENT_TYPE, HeaderValue::from_static(ctype));
    hd.insert(
        "content-security-policy",
        HeaderValue::from_static(
            "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'none'; \
             form-action 'none'; frame-ancestors 'none'; base-uri 'none'",
        ),
    );
    hd.insert("x-content-type-options", HeaderValue::from_static("nosniff"));
    hd.insert("referrer-policy", HeaderValue::from_static("no-referrer"));
    hd.insert("x-frame-options", HeaderValue::from_static("DENY"));
    hd.insert(http::header::CACHE_CONTROL, HeaderValue::from_static("public, max-age=300"));
    r
}

fn finish(r: Result<Response>) -> Response {
    r.unwrap_or_else(|e| e.api().into_response())
}

fn anon<F, Fut>(r: &mut Router, svc: &Svc, pattern: &'static str, f: F)
where
    F: Fn(Svc, Request, Params) -> Fut + Send + Sync + 'static,
    Fut: Future<Output = Result<Response>> + Send + 'static,
{
    let svc = svc.clone();
    r.route(pattern, move |req, params| {
        let fut = f(svc.clone(), req, params);
        async move { finish(fut.await) }
    });
}

fn authed<F, Fut>(r: &mut Router, svc: &Svc, pattern: &'static str, f: F)
where
    F: Fn(Svc, Principal, Request, Params) -> Fut + Send + Sync + 'static,
    Fut: Future<Output = Result<Response>> + Send + 'static,
{
    let svc = svc.clone();
    r.route(pattern, move |req, params| -> BoxFuture<'static, Response> {
        match svc.auth.require(&req) {
            Ok(p) => {
                let fut = f(svc.clone(), p, req, params);
                Box::pin(async move { finish(fut.await) })
            }
            Err(e) => Box::pin(async move { e.into_response() }),
        }
    });
}

async fn json_body<T: serde::de::DeserializeOwned>(req: Request) -> Result<T> {
    h::read_json(req).await.map_err(Error::from)
}

fn ok<T: Serialize>(status: StatusCode, v: &T) -> Result<Response> {
    Ok(json(status, v))
}

fn no_content() -> Result<Response> {
    Ok(h::status(StatusCode::NO_CONTENT))
}

#[derive(Serialize)]
struct Registered {
    user_id: String,
    device_id: u8,
}

fn registered(status: StatusCode, user: Ulid, device: u8) -> Result<Response> {
    ok(status, &Registered { user_id: user.to_string(), device_id: device })
}

fn sha256(parts: &[&[u8]]) -> [u8; 32] {
    let mut h = Sha256::new();
    for p in parts {
        h.update(p);
    }
    h.finalize().into()
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    bool::from(a.ct_eq(b))
}

/// Go `strconv.ParseUint(s, 10, 8)`.
fn parse_u8(s: &str) -> Option<u8> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let digits = s.trim_start_matches('0');
    if digits.len() > 3 {
        return None;
    }
    if digits.is_empty() { Some(0) } else { digits.parse::<u16>().ok().and_then(|v| u8::try_from(v).ok()) }
}

/// Go `strconv.Atoi`.
fn atoi(s: &str) -> Option<i64> {
    let (neg, digits) = match s.as_bytes().first() {
        Some(b'+') => (false, &s[1..]),
        Some(b'-') => (true, &s[1..]),
        _ => (false, s),
    };
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let mut v: i64 = 0;
    for b in digits.bytes() {
        v = v.checked_mul(10)?;
        v = if neg { v.checked_sub(i64::from(b - b'0'))? } else { v.checked_add(i64::from(b - b'0'))? };
    }
    Some(v)
}

/// Registration body validation (contract 01 §6); returns the identity agreement for a primary.
fn validate(r: &Reg<'_>, primary: bool) -> Result<Option<IdentityAgreement>> {
    let mut agreement = None;
    if primary {
        if r.identity_key.len() != 32 {
            return Err(Error::Invalid(Some("identity key must be 32 bytes")));
        }
        if !(r.agreement_key.is_empty() && r.agreement_signature.is_empty()) {
            verify_agreement(r.identity_key, r.agreement_key, r.agreement_signature)?;
            agreement =
                Some(IdentityAgreement { key: r.agreement_key.to_vec(), signature: r.agreement_signature.to_vec() });
        }
    }
    if r.auth_key.len() != 32 {
        return Err(Error::Invalid(Some("auth key must be 32 bytes")));
    }
    if r.registration_id == 0 || r.registration_id > i32::MAX as u32 {
        return Err(Error::Invalid(Some("registration id")));
    }
    if r.encrypted_name.len() > 512 {
        return Err(Error::Invalid(Some("device name too long")));
    }
    Ok(agreement)
}

fn verify_agreement(identity: &[u8], key: &[u8], sig: &[u8]) -> Result<()> {
    if key.len() != 32 {
        return Err(Error::Invalid(Some("identity agreement key must be 32 bytes")));
    }
    let msg = [&[0x05u8][..], key].concat();
    if sig.len() != 64 || identity.len() != 32 || !ed25519_verify(identity, &msg, sig) {
        return Err(Error::Unauthorized);
    }
    Ok(())
}

/// A prekey signature: over the raw key or the type-prefixed key (0x0A for ML-KEM-768, else 0x05).
fn verify_prekey(identity: &[u8], public: &[u8], sig: &[u8]) -> bool {
    if sig.len() != 64 {
        return false;
    }
    let prefix = if public.len() == PQ_KEY_BYTES { 0x0A } else { 0x05 };
    ed25519_verify(identity, public, sig) || ed25519_verify(identity, &[&[prefix][..], public].concat(), sig)
}

fn device_auth_message(domain: &[u8], nonce: &[u8], user: &Ulid, device: u8) -> Vec<u8> {
    [domain, nonce, &user.0, &[device]].concat()
}

fn primary_device(user: Ulid, r: &Reg<'_>, now: i64) -> Device {
    Device {
        user_id: user,
        device_id: 1,
        auth_key: r.auth_key.to_vec(),
        registration_id: r.registration_id,
        encrypted_name: r.encrypted_name.to_vec(),
        created_at: now,
        last_seen_at: now,
        push: None,
    }
}

/// The request's single-use challenge, or 401 for any failure (store errors included).
async fn take(s: &AuthService, nonce: &[u8]) -> Result<Challenge> {
    s.store.take_challenge(nonce, s.clock.now_ms()).await.map_err(|_| Error::Unauthorized)
}

#[derive(Serialize)]
struct StartResponse {
    expires_in: i64,
    session_id: String,
}

#[derive(Serialize)]
struct NonceResponse {
    expires_in: i64,
    nonce: String,
}

#[derive(Serialize)]
struct PasskeyStart {
    challenge: String,
    rp_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    user_handle: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    user_id: Option<String>,
}

#[derive(Serialize)]
struct DeviceResponse {
    device_id: u8,
    registration_id: u32,
    #[serde(skip_serializing_if = "Option::is_none")]
    encrypted_name: Option<String>,
    created_at: String,
    last_seen_at: String,
}

#[derive(Serialize)]
struct PasskeyResponse {
    credential_id: String,
    created_at: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    last_used_at: Option<String>,
}

fn passkey_response(p: &AccountPasskey) -> PasskeyResponse {
    PasskeyResponse {
        credential_id: b64::encode(&p.credential_id),
        created_at: rfc3339_ms(p.created_at),
        last_used_at: (p.last_used_at != 0).then(|| rfc3339_ms(p.last_used_at)),
    }
}

fn store_upload(u: wire::PreKeyUpload) -> aether_store::PreKeyUpload {
    let pq = |k: wire::PqPreKey, last_resort: bool| aether_store::PqPreKey {
        key_id: k.key_id,
        public_key: k.public_key.to_vec(),
        signature: k.signature.to_vec(),
        last_resort,
    };
    aether_store::PreKeyUpload {
        signed_pre_key: u.signed_prekey.map(|k| aether_store::SignedPreKey {
            key_id: k.key_id,
            public_key: k.public_key.to_vec(),
            signature: k.signature.to_vec(),
        }),
        one_time_pre_keys: u
            .one_time_prekeys
            .into_iter()
            .map(|k| aether_store::OneTimePreKey { key_id: k.key_id, public_key: k.public_key.to_vec() })
            .collect(),
        pq_pre_keys: u.pq_prekeys.into_iter().map(|k| pq(k, false)).collect(),
        last_resort_pq: u.last_resort_pq_prekey.map(|k| pq(k, true)),
    }
}

/// The wire form of a consumed prekey bundle (shared with the relay's `prekey_request`).
pub fn wire_bundle(b: aether_store::Bundle) -> wire::PreKeyBundle {
    let (ak, asig) = b.identity_agreement.map_or((Vec::new(), Vec::new()), |a| (a.key, a.signature));
    wire::PreKeyBundle {
        user_id: Bytes::copy_from_slice(&b.user_id.0),
        device_id: u32::from(b.device_id),
        registration_id: b.registration_id,
        identity_key: b.identity_key.into(),
        signed_prekey: Some(wire::SignedPreKey {
            key_id: b.signed_pre_key.key_id,
            public_key: b.signed_pre_key.public_key.into(),
            signature: b.signed_pre_key.signature.into(),
            created_at: 0,
        }),
        one_time_prekey: b
            .one_time_pre_key
            .map(|k| wire::OneTimePreKey { key_id: k.key_id, public_key: k.public_key.into() }),
        pq_prekey: b.pq_pre_key.map(|k| wire::PqPreKey {
            key_id: k.key_id,
            public_key: k.public_key.into(),
            signature: k.signature.into(),
            last_resort: k.last_resort,
        }),
        identity_agreement_key: ak.into(),
        identity_agreement_signature: asig.into(),
    }
}

/// Domain of the code hash for a number change: bound to the account that asked for the code.
fn change_domain(user: Ulid) -> Vec<u8> {
    [b"AETHER-CHANGE-NUMBER-V1".as_slice(), &user.0].concat()
}

/// How long an account must be unused before its registration lock no longer guards the number.
const LOCK_IDLE_MS: i64 = 7 * 24 * 3600 * 1000;

impl AuthService {
    fn now(&self) -> i64 {
        self.clock.now_ms()
    }

    // ---- phone registration and web deletion ----

    /// `POST /v1/auth/phone/start` (`domain` empty) and `POST /v1/account/delete/web/start`.
    async fn phone_start(self: Svc, req: Request, domain: Vec<u8>) -> Result<Response> {
        let peer = req.extensions().get::<h::RemoteAddr>().map(|a| a.0.ip());
        let b: body::Phone = json_body(req).await?;
        let e164 = phone::normalize(&b.phone).ok_or(Error::BadPhone)?;
        let sender = self.sender();
        if self.cfg.dev_otp.is_empty() && sender.is_none() {
            return Err(Error::OtpUnavailable);
        }
        let hash = phone::phone_hash(&self.cfg.pepper, &e164);
        let now = self.now();
        if !self.otp_rate.allow(&hash, now) {
            return Err(Error::RateLimited);
        }
        // Only codes that cost an SMS count against the spend limits.
        if self.cfg.dev_otp.is_empty() {
            self.sms_budget.take(peer, now).map_err(Error::Throttled)?;
        }
        let id = Ulid::new();
        let code = if self.cfg.dev_otp.is_empty() { phone::random_code() } else { self.cfg.dev_otp.clone() };
        let (mut bucket, mut tag) = (0, None);
        if domain != DELETE_CODE_DOMAIN
            && let Some(d) = self.discovery()
        {
            let (b, t) = d.entry(&e164).map_err(Error::Internal)?;
            bucket = b;
            tag = Some(t);
        }
        self.store
            .create_verification(VerificationSession {
                id,
                phone_hash: hash,
                code_hash: phone::code_hash(&domain, &id.0, &code),
                attempts: 0,
                expires_at: now + OTP_TTL_MS,
                discovery_bucket: bucket,
                discovery_tag: tag,
            })
            .await?;
        if self.cfg.dev_otp.is_empty()
            && let Some(sender) = sender
            && let Err(e) = sender.send(&e164, &code, Duration::from_millis(OTP_TTL_MS as u64)).await
        {
            let _ = self.store.delete_verification(id).await;
            return Err(Error::Internal(format!("deliver code: {e}")));
        }
        ok(StatusCode::OK, &StartResponse { expires_in: OTP_TTL_MS / 1000, session_id: id.to_string() })
    }

    /// Go `checkCode`: the session, its attempt budget and the code; consumes the session on success.
    async fn check_code(&self, id: Ulid, code: &str, domain: &[u8]) -> Result<VerificationSession> {
        let v = match self.store.get_verification(id) {
            Ok(v) => v,
            Err(StoreError::NotFound) => return Err(Error::BadCode),
            Err(e) => return Err(e.into()),
        };
        if self.now() >= v.expires_at {
            return Err(Error::BadCode);
        }
        let attempts = self.store.bump_verification_attempts(id).await?;
        if attempts > OTP_MAX_ATTEMPTS {
            let _ = self.store.delete_verification(id).await;
            return Err(Error::TooManyAttempts);
        }
        if !ct_eq(&phone::code_hash(domain, &id.0, code), &v.code_hash) {
            return Err(Error::BadCode);
        }
        self.store.delete_verification(id).await?;
        Ok(v)
    }

    /// No device of `user` has signed in or been connected to the relay for [`LOCK_IDLE_MS`].
    fn idle(&self, user: Ulid) -> Result<bool> {
        let since = self.now() - LOCK_IDLE_MS;
        Ok(self.store.list_devices(user)?.iter().all(|d| d.last_seen_at <= since))
    }

    async fn phone_verify(self: Svc, req: Request) -> Result<Response> {
        let b: body::PhoneVerify = json_body(req).await?;
        let id = Ulid::parse(&b.session_id).map_err(|_| Error::BadCode)?;
        let agreement = validate(&b.reg(), true)?;
        let v = self.check_code(id, &b.code, &[]).await?;
        match self.store.user_by_phone_hash(&v.phone_hash) {
            Ok(u) => {
                let lock = u.registration_lock.as_deref().filter(|l| !l.is_empty());
                let proven =
                    lock.is_some_and(|l| b.registration_lock.len() == 32 && ct_eq(&sha256(&[&b.registration_lock]), l));
                if lock.is_some() && !proven {
                    // A forgotten PIN must not lose the number for good: once the account has been idle for a
                    // week, the SMS code alone is enough and the lock is removed.
                    if !self.idle(u.id)? {
                        return Err(Error::RegistrationLocked);
                    }
                    self.store.set_registration_lock(u.id, None).await?;
                }
                // Without the PIN the SMS code proves only that the caller holds the number, which may have been
                // recycled: passkeys added by whoever held the account before must not recover it later.
                if !proven {
                    for p in self.store.list_passkeys(u.id)? {
                        self.store.remove_passkey(u.id, &p.credential_id).await?;
                    }
                }
            }
            Err(StoreError::NotFound) => {}
            Err(e) => return Err(e.into()),
        }
        let now = self.now();
        let new_id = Ulid::new();
        let user = self
            .store
            .register(Registration {
                user: User { id: new_id, phone_hash: Some(v.phone_hash.clone()), created_at: now, ..User::default() },
                identity_key: b.identity_key.to_vec(),
                identity_agreement: agreement,
                primary: primary_device(new_id, &b.reg(), now),
            })
            .await?;
        self.end_sessions(user.id, &ALL_DEVICES);
        if let Some(tag) = &v.discovery_tag
            && let Err(e) = self.store.set_discovery(user.id, v.discovery_bucket, tag).await
        {
            tracing::warn!(error = %e, "discovery entry not published");
        }
        registered(StatusCode::OK, user.id, 1)
    }

    // ---- changing the number of an account ----

    /// `POST /v1/account/phone/start` (primary only): a code to the new number, usable only by this account.
    async fn change_phone_start(self: Svc, p: Principal, req: Request) -> Result<Response> {
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        self.phone_start(req, change_domain(p.user_id)).await
    }

    /// `POST /v1/account/phone/verify` (primary only): moves the account to the verified number. The lock token is
    /// salted with the number, so a locked account proves the old one and sends the one for the new number; this is
    /// checked before the code so that a missing or wrong PIN does not use the code up. `409` when another account
    /// has the number.
    async fn change_phone_verify(self: Svc, p: Principal, req: Request) -> Result<Response> {
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        let b: body::PhoneChange = json_body(req).await?;
        let id = Ulid::parse(&b.session_id).map_err(|_| Error::BadCode)?;
        let u = self.store.get_user(p.user_id)?;
        let mut new_lock = None;
        if u.registration_lock.as_ref().is_some_and(|l| !l.is_empty()) {
            if b.registration_lock.is_empty() || b.new_registration_lock.len() != 32 {
                return Err(Error::RegistrationLocked);
            }
            self.check_deletion_lock(&u, &b.registration_lock)?;
            new_lock = Some(sha256(&[&b.new_registration_lock]).to_vec());
        }
        let v = self.check_code(id, &b.code, &change_domain(p.user_id)).await?;
        self.store.change_phone(p.user_id, v.phone_hash.clone(), new_lock).await?;
        if let Some(tag) = &v.discovery_tag
            && let Err(e) = self.store.set_discovery(p.user_id, v.discovery_bucket, tag).await
        {
            tracing::warn!(error = %e, "discovery entry not published");
        }
        no_content()
    }

    // ---- passkeys ----

    async fn put_nonce(&self, purpose: ChallengePurpose, user: Ulid, device: u8, ttl_ms: i64) -> Result<[u8; 32]> {
        let nonce = aether_core::rand::bytes::<32>();
        self.store
            .put_challenge(Challenge {
                nonce: nonce.to_vec(),
                purpose,
                user_id: user,
                device_id: device,
                expires_at: self.now() + ttl_ms,
            })
            .await?;
        Ok(nonce)
    }

    async fn passkey_register_start(self: Svc) -> Result<Response> {
        let user = Ulid::new();
        let nonce = self.put_nonce(ChallengePurpose::Passkey, user, 0, CHALLENGE_TTL_MS).await?;
        ok(
            StatusCode::OK,
            &PasskeyStart {
                challenge: b64::encode_url(&nonce),
                rp_id: self.cfg.rp.id.clone(),
                user_handle: Some(b64::encode_url(&user.0)),
                user_id: Some(user.to_string()),
            },
        )
    }

    async fn passkey_register_finish(self: Svc, req: Request) -> Result<Response> {
        let b: body::PasskeyRegisterFinish = json_body(req).await?;
        let agreement = validate(&b.reg(), true)?;
        let c = take(&self, &b.challenge).await?;
        if c.purpose != ChallengePurpose::Passkey || c.user_id.is_zero() {
            return Err(Error::Unauthorized);
        }
        let cred = self
            .cfg
            .rp
            .verify_registration(&b.challenge, &b.client_data_json, &b.attestation_object, b.credential_id.0.as_deref())
            .map_err(|_| Error::Unauthorized)?;
        match self.store.user_by_passkey(&cred.id) {
            Ok(_) => return Err(Error::Store(StoreError::Conflict)),
            Err(StoreError::NotFound) => {}
            Err(e) => return Err(e.into()),
        }
        let now = self.now();
        let user = self
            .store
            .register(Registration {
                user: User {
                    id: c.user_id,
                    passkey_credential_id: Some(cred.id),
                    passkey_public_key: Some(cred.public_key),
                    passkey_sign_count: cred.sign_count,
                    created_at: now,
                    ..User::default()
                },
                identity_key: b.identity_key.to_vec(),
                identity_agreement: agreement,
                primary: primary_device(c.user_id, &b.reg(), now),
            })
            .await?;
        registered(StatusCode::OK, user.id, 1)
    }

    async fn passkey_login_start(self: Svc) -> Result<Response> {
        let nonce = self.put_nonce(ChallengePurpose::Passkey, Ulid::default(), 0, CHALLENGE_TTL_MS).await?;
        ok(
            StatusCode::OK,
            &PasskeyStart {
                challenge: b64::encode_url(&nonce),
                rp_id: self.cfg.rp.id.clone(),
                user_handle: None,
                user_id: None,
            },
        )
    }

    async fn passkey_login_finish(self: Svc, req: Request) -> Result<Response> {
        let b: body::PasskeyLoginFinish = json_body(req).await?;
        let agreement = validate(&b.reg(), true)?;
        let c = take(&self, &b.challenge).await?;
        if c.purpose != ChallengePurpose::Passkey || !c.user_id.is_zero() {
            return Err(Error::Unauthorized);
        }
        let now = self.now();
        let user = match self.store.user_by_passkey(&b.credential_id) {
            Ok(u) => {
                let key = u.passkey_public_key.clone().unwrap_or_default();
                let n = self
                    .cfg
                    .rp
                    .verify_assertion(
                        &b.challenge,
                        &b.client_data_json,
                        &b.authenticator_data,
                        &b.signature,
                        &key,
                        u.passkey_sign_count,
                    )
                    .map_err(|_| Error::Unauthorized)?;
                self.store.update_passkey_sign_count(u.id, n).await?;
                User { passkey_sign_count: n, ..u }
            }
            Err(StoreError::NotFound) => {
                let pk = self.store.passkey_by_credential(&b.credential_id).map_err(|_| Error::Unauthorized)?;
                let n = self
                    .cfg
                    .rp
                    .verify_assertion(
                        &b.challenge,
                        &b.client_data_json,
                        &b.authenticator_data,
                        &b.signature,
                        &pk.public_key,
                        pk.sign_count,
                    )
                    .map_err(|_| Error::Unauthorized)?;
                self.store.touch_passkey(pk.user_id, &b.credential_id, n, now).await?;
                self.store.get_user(pk.user_id)?
            }
            Err(e) => return Err(e.into()),
        };
        let id = user.id;
        let user = self
            .store
            .register(Registration {
                user,
                identity_key: b.identity_key.to_vec(),
                identity_agreement: agreement,
                primary: primary_device(id, &b.reg(), now),
            })
            .await?;
        self.end_sessions(user.id, &ALL_DEVICES);
        registered(StatusCode::OK, user.id, 1)
    }

    // ---- phone-less anonymous PoW registration ----

    async fn anonymous_challenge(self: Svc) -> Result<Response> {
        let nonce = self.put_nonce(ChallengePurpose::AnonymousRegister, Ulid::default(), 0, CHALLENGE_TTL_MS).await?;
        #[derive(Serialize)]
        struct AnonChallenge {
            challenge: String,
            difficulty_bits: u8,
            expires_in: i64,
        }
        ok(
            StatusCode::OK,
            &AnonChallenge {
                challenge: b64::encode_url(&nonce),
                difficulty_bits: ANONYMOUS_POW_DIFFICULTY_BITS,
                expires_in: CHALLENGE_TTL_MS / 1000,
            },
        )
    }

    async fn anonymous_register(self: Svc, req: Request) -> Result<Response> {
        let b: body::AnonymousRegister = json_body(req).await?;
        let agreement = validate(&b.reg(), true)?;
        let username = match b.username.as_deref().map(str::trim).filter(|u| !u.is_empty()) {
            Some(raw) => {
                let normalized = raw.to_ascii_lowercase();
                if !aether_store::valid_username(&normalized) {
                    return Err(Error::Invalid(Some("username")));
                }
                Some(normalized)
            }
            None => None,
        };
        if !b.delivery_key.is_empty() && !(16..=64).contains(&b.delivery_key.len()) {
            return Err(Error::Invalid(Some("delivery_key")));
        }
        let c = take(&self, &b.challenge).await?;
        if c.purpose != ChallengePurpose::AnonymousRegister || !c.user_id.is_zero() {
            return Err(Error::Unauthorized);
        }
        if !verify_anonymous_pow(&b.challenge, &b.auth_key, b.pow_nonce, ANONYMOUS_POW_DIFFICULTY_BITS) {
            return Err(Error::Unauthorized);
        }
        if let Some(ref normalized) = username {
            match self.store.user_by_username(normalized) {
                Ok(_) => return Err(Error::Store(StoreError::Conflict)),
                Err(StoreError::NotFound) => {}
                Err(e) => return Err(e.into()),
            }
        }
        let now = self.now();
        let new_id = Ulid::new();
        let user = self
            .store
            .register_anonymous(Registration {
                user: User { id: new_id, phone_hash: None, created_at: now, ..User::default() },
                identity_key: b.identity_key.to_vec(),
                identity_agreement: agreement,
                primary: primary_device(new_id, &b.reg(), now),
            })
            .await?;
        if let Some(name) = username {
            self.store.set_username(user.id, &name).await?;
        }
        if !b.delivery_key.is_empty() {
            self.store.set_delivery_key(user.id, salted_delivery_key(&b.delivery_key)).await?;
        }
        registered(StatusCode::CREATED, user.id, 1)
    }

    // ---- shared join-passcode registration (salted Argon2id) ----

    async fn passcode_register(self: Svc, req: Request) -> Result<Response> {
        let peer = req.extensions().get::<h::RemoteAddr>().map(|a| a.0.ip());
        let Some(verifier) = self.cfg.join_passcode.clone() else {
            return Err(Error::PasscodeDisabled);
        };
        let b: body::PasscodeRegister = json_body(req).await?;
        let agreement = validate(&b.reg(), true)?;
        let username = match b.username.as_deref().map(str::trim).filter(|u| !u.is_empty()) {
            Some(raw) => {
                let normalized = raw.to_ascii_lowercase();
                if !aether_store::valid_username(&normalized) {
                    return Err(Error::Invalid(Some("username")));
                }
                Some(normalized)
            }
            None => None,
        };
        if !b.delivery_key.is_empty() && !(16..=64).contains(&b.delivery_key.len()) {
            return Err(Error::Invalid(Some("delivery_key")));
        }
        let now = self.now();
        self.passcode_budget.take(peer, now).map_err(Error::Throttled)?;
        let candidate = b.passcode.clone();
        let verified = tokio::task::spawn_blocking(move || verifier.verify(&candidate))
            .await
            .map_err(|_| Error::Internal("passcode verifier task failed".into()))?;
        if !verified {
            return Err(Error::Unauthorized);
        }
        if let Some(ref normalized) = username {
            match self.store.user_by_username(normalized) {
                Ok(_) => return Err(Error::Store(StoreError::Conflict)),
                Err(StoreError::NotFound) => {}
                Err(e) => return Err(e.into()),
            }
        }
        let new_id = Ulid::new();
        let user = self
            .store
            .register_anonymous(Registration {
                user: User { id: new_id, phone_hash: None, created_at: now, ..User::default() },
                identity_key: b.identity_key.to_vec(),
                identity_agreement: agreement,
                primary: primary_device(new_id, &b.reg(), now),
            })
            .await?;
        if let Some(name) = username {
            self.store.set_username(user.id, &name).await?;
        }
        if !b.delivery_key.is_empty() {
            self.store.set_delivery_key(user.id, salted_delivery_key(&b.delivery_key)).await?;
        }
        registered(StatusCode::CREATED, user.id, 1)
    }

    // ---- device tokens ----

    async fn challenge(self: Svc, req: Request) -> Result<Response> {
        let b: body::DeviceRef = json_body(req).await?;
        let user = Ulid::parse(&b.user_id).map_err(|_| Error::Unauthorized)?;
        match self.store.get_device(user, b.device_id) {
            Ok(_) => {}
            Err(StoreError::NotFound) => return Err(Error::Unauthorized),
            Err(e) => return Err(e.into()),
        }
        let nonce = self.put_nonce(ChallengePurpose::Device, user, b.device_id, CHALLENGE_TTL_MS).await?;
        ok(StatusCode::OK, &NonceResponse { expires_in: CHALLENGE_TTL_MS / 1000, nonce: b64::encode(&nonce) })
    }

    async fn token(self: Svc, req: Request) -> Result<Response> {
        let b: body::TokenRequest = json_body(req).await?;
        let user = Ulid::parse(&b.user_id).map_err(|_| Error::Unauthorized)?;
        let c = take(&self, &b.nonce).await?;
        if c.purpose != ChallengePurpose::Device || c.user_id != user || c.device_id != b.device_id {
            return Err(Error::Unauthorized);
        }
        let d = self.store.get_device(user, b.device_id).map_err(|_| Error::Unauthorized)?;
        let msg = device_auth_message(AUTH_DOMAIN, &b.nonce, &user, b.device_id);
        if b.signature.len() != 64 || !ed25519_verify(&d.auth_key, &msg, &b.signature) {
            return Err(Error::Unauthorized);
        }
        if self.store.suspended(&user)? {
            return Err(Error::AccountSuspended);
        }
        let _ = self.store.touch_device(user, b.device_id, self.now()).await;
        let tokens = self.auth.tokens();
        let token = tokens.issue(Principal { user_id: user, device_id: b.device_id }, &key_fingerprint(&d.auth_key));
        #[derive(Serialize)]
        struct TokenResponse {
            access_token: String,
            expires_in: u64,
            token_type: &'static str,
        }
        ok(
            StatusCode::OK,
            &TokenResponse { access_token: token, expires_in: tokens.ttl().as_secs(), token_type: "Bearer" },
        )
    }

    // ---- device registry ----

    async fn list_devices(self: Svc, p: Principal) -> Result<Response> {
        let mut devices = self.store.list_devices(p.user_id)?;
        devices.sort_by_key(|d| d.device_id);
        let out: Vec<DeviceResponse> = devices
            .iter()
            .map(|d| DeviceResponse {
                device_id: d.device_id,
                registration_id: d.registration_id,
                encrypted_name: (!d.encrypted_name.is_empty()).then(|| b64::encode(&d.encrypted_name)),
                created_at: rfc3339_ms(d.created_at),
                last_seen_at: rfc3339_ms(d.last_seen_at),
            })
            .collect();
        #[derive(Serialize)]
        struct List {
            devices: Vec<DeviceResponse>,
        }
        ok(StatusCode::OK, &List { devices: out })
    }

    async fn add_device(self: Svc, p: Principal, req: Request) -> Result<Response> {
        let b: body::DeviceAdd = json_body(req).await?;
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        validate(&b.reg(), false)?;
        let now = self.now();
        let d = self.store.add_device(Device { device_id: 0, ..primary_device(p.user_id, &b.reg(), now) }).await?;
        registered(StatusCode::CREATED, p.user_id, d.device_id)
    }

    async fn remove_device(self: Svc, p: Principal, a: Params) -> Result<Response> {
        let device = parse_u8(a.get("device")).ok_or(Error::Invalid(None))?;
        if device == 1 || (p.device_id != 1 && device != p.device_id) {
            return Err(Error::Forbidden);
        }
        self.store.remove_device(p.user_id, device).await?;
        self.end_sessions(p.user_id, &[device]);
        no_content()
    }

    async fn set_push(self: Svc, p: Principal, req: Request) -> Result<Response> {
        let b: body::PushBody = json_body(req).await?;
        let kind = PushKind::parse(&b.kind).ok_or(Error::Invalid(Some("unknown push kind")))?;
        if b.address.is_empty() || b.address.len() > MAX_PUSH_ADDRESS {
            return Err(Error::Invalid(Some("push address")));
        }
        if kind == PushKind::UnifiedPush && !b.address.starts_with("https://") {
            return Err(Error::Invalid(Some("UnifiedPush endpoints must be https URLs")));
        }
        self.store.set_push_endpoint(p.user_id, p.device_id, Some(PushEndpoint { kind, address: b.address })).await?;
        no_content()
    }

    async fn clear_push(self: Svc, p: Principal) -> Result<Response> {
        self.store.set_push_endpoint(p.user_id, p.device_id, None).await?;
        no_content()
    }

    // ---- prekeys ----

    async fn put_keys(self: Svc, p: Principal, req: Request) -> Result<Response> {
        let (parts, body) = req.into_parts();
        let malformed = || Error::InvalidMsg("malformed PreKeyUpload".into());
        let bytes = read_body(&parts.headers, body, 1 << 20).await.map_err(|_| malformed())?;
        let up = wire::PreKeyUpload::decode(bytes).map_err(|_| malformed())?;
        let identity = self.store.identity_key(p.user_id)?;
        if !up.identity_key.is_empty() && !ct_eq(&up.identity_key, &identity) {
            return Err(Error::IdentityMismatch);
        }
        let agreement = !(up.identity_agreement_key.is_empty() && up.identity_agreement_signature.is_empty());
        if agreement {
            verify_agreement(&identity, &up.identity_agreement_key, &up.identity_agreement_signature)?;
        }
        if let Some(spk) = &up.signed_prekey
            && (spk.public_key.len() != 32 || !verify_prekey(&identity, &spk.public_key, &spk.signature))
        {
            return Err(Error::Unauthorized);
        }
        if up.one_time_prekeys.len() > MAX_ONE_TIME_UPLOAD || up.pq_prekeys.len() > MAX_ONE_TIME_UPLOAD {
            return Err(Error::Invalid(Some("at most 200 keys per upload")));
        }
        if up.one_time_prekeys.iter().any(|k| k.public_key.len() != 32) {
            return Err(Error::Invalid(Some("one-time prekey size")));
        }
        for k in up.pq_prekeys.iter().chain(up.last_resort_pq_prekey.iter()) {
            if k.public_key.len() != PQ_KEY_BYTES {
                return Err(Error::Invalid(Some("ML-KEM-768 key must be 1184 bytes")));
            }
            if !verify_prekey(&identity, &k.public_key, &k.signature) {
                return Err(Error::Unauthorized);
            }
        }
        if agreement {
            self.store
                .set_identity_agreement(
                    p.user_id,
                    IdentityAgreement {
                        key: up.identity_agreement_key.to_vec(),
                        signature: up.identity_agreement_signature.to_vec(),
                    },
                )
                .await?;
        }
        self.store.put_pre_keys(p.user_id, p.device_id, store_upload(up)).await?;
        no_content()
    }

    async fn key_count(self: Svc, p: Principal) -> Result<Response> {
        let c = self.store.pre_key_counts(p.user_id, p.device_id)?;
        #[derive(Serialize)]
        struct Count {
            one_time: u32,
            pq: u32,
        }
        ok(StatusCode::OK, &Count { one_time: c.one_time, pq: c.pq })
    }

    /// Key-transparency proof that `{user}`'s current identity is in the log, with a consistency proof from the
    /// caller's last trusted tree size (`?since=N`).
    async fn kt_proof(self: Svc, req: Request, a: Params) -> Result<Response> {
        let log = self.kt_log.get().ok_or(Error::KtUnavailable)?;
        let user = Ulid::parse(a.get("user")).map_err(|_| Error::Store(StoreError::NotFound))?;
        let since = match req.uri().query().and_then(|q| q.split('&').find_map(|kv| kv.strip_prefix("since="))) {
            Some(v) => v.parse::<u64>().map_err(|_| Error::Invalid(Some("since")))?,
            None => 0,
        };
        let p = match self.store.kt_proof(user, since) {
            Err(StoreError::InvalidInput(_)) => return Err(Error::Invalid(Some("since"))),
            r => r?,
        };
        let head = log.head(p.tree_size, &p.root, self.clock.now_ms());
        #[derive(Serialize)]
        struct Proof {
            head: String,
            leaf_index: u64,
            inclusion: Vec<String>,
            consistency: Vec<String>,
            log_key: String,
        }
        let enc = |v: &[[u8; 32]]| v.iter().map(|h| b64::encode(h)).collect::<Vec<_>>();
        let out = Proof {
            head: b64::encode(&head),
            leaf_index: p.leaf_index,
            inclusion: enc(&p.inclusion),
            consistency: enc(&p.consistency),
            log_key: b64::encode(&log.public_key()),
        };
        ok(StatusCode::OK, &out)
    }

    /// Key-transparency consistency proof between two tree sizes (`?from=A&to=B`), for clients that compare a log
    /// head gossiped by a contact with their own: both heads are signed, so the proof is checked against their roots.
    async fn kt_consistency(self: Svc, req: Request) -> Result<Response> {
        self.kt_log.get().ok_or(Error::KtUnavailable)?;
        let query = req.uri().query().unwrap_or("");
        let param = |name: &'static str| -> Result<u64> {
            query
                .split('&')
                .find_map(|kv| kv.strip_prefix(name).and_then(|v| v.strip_prefix('=')))
                .and_then(|v| v.parse::<u64>().ok())
                .ok_or(Error::Invalid(Some(name)))
        };
        let (from, to) = (param("from")?, param("to")?);
        let proof = match self.store.kt_consistency(from, to) {
            Err(StoreError::InvalidInput(_)) => return Err(Error::Invalid(Some("range"))),
            r => r?,
        };
        #[derive(Serialize)]
        struct Consistency {
            consistency: Vec<String>,
        }
        ok(StatusCode::OK, &Consistency { consistency: proof.iter().map(|h| b64::encode(h)).collect() })
    }

    async fn sender_certificate(self: Svc, p: Principal) -> Result<Response> {
        let certs = self.sender_certs.get().ok_or(Error::SealedSenderUnavailable)?;
        let (identity, agreement) = self.store.identity_keys(p.user_id)?;
        let agreement = agreement.ok_or(Error::NoAgreementKey)?;
        let identity: [u8; 32] = identity.try_into().map_err(|_| Error::Internal("identity key size".into()))?;
        let agreement: [u8; 32] = agreement.key.try_into().map_err(|_| Error::Internal("agreement key size".into()))?;
        let expires_at = self.clock.now_ms() + certs.ttl().as_millis() as i64;
        let cert = certs.issue(&p.user_id.to_string(), p.device_id.into(), &identity, &agreement, expires_at);
        #[derive(Serialize)]
        struct Issued {
            certificate: String,
            trust_root: String,
            expires_at: i64,
        }
        let out = Issued { certificate: b64::encode(&cert), trust_root: b64::encode(&certs.trust_root()), expires_at };
        ok(StatusCode::OK, &out)
    }

    async fn bundle(self: Svc, p: Principal, a: Params) -> Result<Response> {
        let user = Ulid::parse(a.get("user")).map_err(|_| Error::Store(StoreError::NotFound))?;
        self.fetch_budget.take(p.user_id, user, self.clock.now_ms()).map_err(Error::Throttled)?;
        if a.get("device") == "*" {
            let mut devices: Vec<u8> = self.store.list_devices(user)?.iter().map(|d| d.device_id).collect();
            devices.sort_unstable();
            let bundles: Vec<_> = self.store.take_bundles(user, devices).await?.into_iter().map(wire_bundle).collect();
            if bundles.is_empty() {
                return Err(Error::Store(StoreError::NotFound));
            }
            return Ok(protobuf(StatusCode::OK, wire::PreKeyBundles { bundles }.encode_to_vec()));
        }
        let device = parse_u8(a.get("device")).filter(|d| *d != 0).ok_or(Error::Invalid(None))?;
        let b = self.store.take_bundle(user, device).await?;
        Ok(protobuf(StatusCode::OK, wire_bundle(b).encode_to_vec()))
    }

    // ---- account security ----

    async fn set_lock(self: Svc, p: Principal, req: Request) -> Result<Response> {
        let b: body::LockToken = json_body(req).await?;
        if b.token.is_empty() {
            return Err(Error::Invalid(None));
        }
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        if b.token.len() != 32 {
            return Err(Error::Invalid(None));
        }
        self.store.set_registration_lock(p.user_id, Some(sha256(&[&b.token]).to_vec())).await?;
        no_content()
    }

    async fn clear_lock(self: Svc, p: Principal) -> Result<Response> {
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        self.store.set_registration_lock(p.user_id, None).await?;
        no_content()
    }

    /// Sets or rotates this account's unauthenticated sealed-sender delivery access key.
    async fn set_delivery_key(self: Svc, p: Principal, req: Request) -> Result<Response> {
        #[derive(serde::Deserialize)]
        struct Body {
            delivery_key: String,
        }
        let b: Body = json_body(req).await?;
        let raw = b64::decode_url(b.delivery_key.trim()).map_err(|_| Error::Invalid(Some("delivery_key")))?;
        if !(16..=64).contains(&raw.len()) {
            return Err(Error::Invalid(Some("delivery_key")));
        }
        self.store.set_delivery_key(p.user_id, salted_delivery_key(&raw)).await?;
        no_content()
    }

    async fn clear_delivery_key(self: Svc, p: Principal) -> Result<Response> {
        self.store.clear_delivery_key(p.user_id).await?;
        no_content()
    }

    async fn add_passkey_start(self: Svc, p: Principal) -> Result<Response> {
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        let nonce = self.put_nonce(ChallengePurpose::PasskeyAdd, p.user_id, 0, CHALLENGE_TTL_MS).await?;
        ok(
            StatusCode::OK,
            &PasskeyStart {
                challenge: b64::encode_url(&nonce),
                rp_id: self.cfg.rp.id.clone(),
                user_handle: Some(b64::encode_url(&p.user_id.0)),
                user_id: Some(p.user_id.to_string()),
            },
        )
    }

    async fn add_passkey_finish(self: Svc, p: Principal, req: Request) -> Result<Response> {
        let b: body::AddPasskeyFinish = json_body(req).await?;
        let c = take(&self, &b.challenge).await?;
        if c.purpose != ChallengePurpose::PasskeyAdd || c.user_id != p.user_id {
            return Err(Error::Unauthorized);
        }
        let cred = self
            .cfg
            .rp
            .verify_registration(&b.challenge, &b.client_data_json, &b.attestation_object, b.credential_id.0.as_deref())
            .map_err(|_| Error::Unauthorized)?;
        let pk = AccountPasskey {
            user_id: p.user_id,
            credential_id: cred.id,
            public_key: cred.public_key,
            sign_count: cred.sign_count,
            created_at: self.now(),
            last_used_at: 0,
        };
        self.store.add_passkey(pk.clone()).await?;
        ok(StatusCode::CREATED, &passkey_response(&pk))
    }

    async fn list_passkeys(self: Svc, p: Principal) -> Result<Response> {
        let mut list = self.store.list_passkeys(p.user_id)?;
        list.sort_by(|a, b| a.created_at.cmp(&b.created_at).then_with(|| a.credential_id.cmp(&b.credential_id)));
        #[derive(Serialize)]
        struct List {
            passkeys: Vec<PasskeyResponse>,
        }
        ok(StatusCode::OK, &List { passkeys: list.iter().map(passkey_response).collect() })
    }

    async fn remove_passkey(self: Svc, p: Principal, a: Params) -> Result<Response> {
        let cred = b64::decode(a.get("credential")).ok().filter(|c| !c.is_empty()).ok_or(Error::Invalid(None))?;
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        self.store.remove_passkey(p.user_id, &cred).await?;
        no_content()
    }

    // ---- companion linking ----

    async fn link_code(self: Svc, p: Principal) -> Result<Response> {
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        let nonce = self.put_nonce(ChallengePurpose::Link, p.user_id, 0, LINK_TTL_MS).await?;
        #[derive(Serialize)]
        struct Code {
            code: String,
            expires_in: i64,
        }
        ok(StatusCode::OK, &Code { code: b64::encode(&nonce), expires_in: LINK_TTL_MS / 1000 })
    }

    async fn put_provisioning(self: Svc, p: Principal, req: Request, a: Params) -> Result<Response> {
        let id = raw_url(a.get("id")).ok_or(Error::Invalid(None))?;
        let b: body::Envelope = json_body(req).await?;
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        if id.len() != 16 || b.envelope.is_empty() || b.envelope.len() > MAX_ENVELOPE {
            return Err(Error::Invalid(Some("provisioning envelope")));
        }
        self.store.put_provisioning(id, b.envelope.into_inner(), self.now() + PROVISIONING_TTL_MS).await?;
        no_content()
    }

    async fn take_provisioning(self: Svc, a: Params) -> Result<Response> {
        let id = raw_url(a.get("id")).filter(|id| id.len() == 16).ok_or(Error::Invalid(None))?;
        let env = self.store.take_provisioning(&id, self.now()).await?;
        #[derive(Serialize)]
        struct Env {
            envelope: String,
        }
        ok(StatusCode::OK, &Env { envelope: b64::encode(&env) })
    }

    async fn link_device(self: Svc, req: Request) -> Result<Response> {
        let b: body::DeviceLink = json_body(req).await?;
        validate(&b.reg(), false)?;
        let c = match self.store.take_challenge(&b.code, self.now()).await {
            Ok(c) => c,
            Err(StoreError::NotFound) => return Err(Error::Unauthorized),
            Err(e) => return Err(e.into()),
        };
        if c.purpose != ChallengePurpose::Link {
            return Err(Error::Unauthorized);
        }
        if !b.identity_key.is_empty() && !ct_eq(&self.store.identity_key(c.user_id)?, &b.identity_key) {
            return Err(Error::IdentityMismatch);
        }
        let now = self.now();
        let d = self.store.add_device(Device { device_id: 0, ..primary_device(c.user_id, &b.reg(), now) }).await?;
        registered(StatusCode::CREATED, c.user_id, d.device_id)
    }

    // ---- history transfer ----

    async fn put_history(self: Svc, p: Principal, req: Request, a: Params) -> Result<Response> {
        let (transfer, index) = history_address(&a)?;
        let (parts, body) = req.into_parts();
        let data = match read_body(&parts.headers, body, MAX_HISTORY_CHUNK).await {
            Ok(d) => Some(d),
            Err(BodyError::TooLarge) => None,
            Err(BodyError::Io(_)) => return Err(Error::Invalid(None)),
        };
        check_history_address(&transfer, index)?;
        let data = data.filter(|d| !d.is_empty()).ok_or(Error::Invalid(Some("history chunk size")))?;
        self.store
            .put_history_chunk(p.user_id, transfer, index as i32, data.to_vec(), self.now() + HISTORY_TTL_MS)
            .await?;
        no_content()
    }

    async fn get_history(self: Svc, p: Principal, a: Params) -> Result<Response> {
        let (transfer, index) = history_address(&a)?;
        check_history_address(&transfer, index)?;
        let data = self.store.get_history_chunk(p.user_id, &transfer, index as i32, self.now())?;
        let mut r = Response::new(h::full(data));
        r.headers_mut().insert(CONTENT_TYPE, HeaderValue::from_static("application/octet-stream"));
        Ok(r)
    }

    async fn delete_history(self: Svc, p: Principal, a: Params) -> Result<Response> {
        let transfer = raw_url(a.get("transfer")).ok_or(Error::Invalid(None))?;
        check_history_address(&transfer, 0)?;
        self.store.delete_history(p.user_id, &transfer).await?;
        no_content()
    }

    // ---- account deletion ----

    async fn delete_challenge(self: Svc, p: Principal) -> Result<Response> {
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        let nonce = self.put_nonce(ChallengePurpose::AccountDelete, p.user_id, 1, CHALLENGE_TTL_MS).await?;
        ok(StatusCode::OK, &NonceResponse { expires_in: CHALLENGE_TTL_MS / 1000, nonce: b64::encode(&nonce) })
    }

    async fn delete_account(self: Svc, req: Request) -> Result<Response> {
        let token = h::bearer_token(req.headers(), req.uri()).into_owned();
        let Some(p) = self.auth.authenticate_token(&token) else {
            // A retry of a deletion that already succeeded carries a token whose device no longer exists.
            if let Ok((p, _)) = self.auth.tokens().verify(&token)
                && self.store.account_deletion(p.user_id).is_ok()
            {
                if let Err(e) = self.purge(p.user_id).await {
                    tracing::warn!(account = %audit_ref(&p.user_id), error = %e, "account deletion retry: purge incomplete");
                }
                return no_content();
            }
            return Ok(ApiError::unauthorized_token().into_response());
        };
        let b: body::DeleteAccount = json_body(req).await?;
        if p.device_id != 1 {
            return Err(Error::Forbidden);
        }
        let c = take(&self, &b.nonce).await?;
        if c.purpose != ChallengePurpose::AccountDelete || c.user_id != p.user_id || c.device_id != p.device_id {
            return Err(Error::Unauthorized);
        }
        let d = self.store.get_device(p.user_id, p.device_id).map_err(|_| Error::Unauthorized)?;
        let msg = device_auth_message(DELETE_DOMAIN, &b.nonce, &p.user_id, p.device_id);
        if b.signature.len() != 64 || !ed25519_verify(&d.auth_key, &msg, &b.signature) {
            return Err(Error::Unauthorized);
        }
        let u = self.store.get_user(p.user_id)?;
        self.check_deletion_lock(&u, &b.registration_lock)?;
        self.delete_everything(p.user_id, DeletionChannel::InApp).await?;
        no_content()
    }

    async fn web_confirm(self: Svc, req: Request) -> Result<Response> {
        let b: body::WebConfirm = json_body(req).await?;
        let id = Ulid::parse(&b.session_id).map_err(|_| Error::BadCode)?;
        let v = self.check_code(id, &b.code, DELETE_CODE_DOMAIN).await?;
        let u = match self.store.user_by_phone_hash(&v.phone_hash) {
            Ok(u) => u,
            Err(StoreError::NotFound) => return no_content(),
            Err(e) => return Err(e.into()),
        };
        self.check_deletion_lock(&u, &b.registration_lock)?;
        self.delete_everything(u.id, DeletionChannel::OnWeb).await?;
        no_content()
    }

    fn check_deletion_lock(&self, u: &User, token: &[u8]) -> Result<()> {
        let Some(lock) = u.registration_lock.as_ref().filter(|l| !l.is_empty()) else { return Ok(()) };
        if !self.delete_lock_rate.allow(format!("delete:{}", u.id).as_bytes(), self.now()) {
            return Err(Error::RateLimited);
        }
        if token.len() != 32 || !ct_eq(&sha256(&[token]), lock) {
            return Err(Error::RegistrationLocked);
        }
        Ok(())
    }

    async fn purge(&self, user: Ulid) -> std::result::Result<u64, String> {
        let mut n = 0;
        for p in self.purgers() {
            n += p.purge(user).await?;
        }
        Ok(n)
    }

    /// Closes the live relay sessions of `devices`. Tokens stop working by themselves once the device row changes, but
    /// an open session is never re-authenticated: left alone, a replaced phone would keep receiving, and by
    /// acknowledging delete, the messages meant for its successor.
    fn end_sessions(&self, user: Ulid, devices: &[u8]) {
        if let Some(r) = self.revoker() {
            r.revoke(user, devices);
        }
    }

    /// Go `deleteAccount`: snapshot the devices, purge external objects (a failure keeps the account), delete
    /// the rows in one transaction, then close live sessions.
    async fn delete_everything(&self, user: Ulid, channel: DeletionChannel) -> Result<()> {
        let devices: Vec<u8> = self.store.list_devices(user)?.iter().map(|d| d.device_id).collect();
        let objects = self.purge(user).await.map_err(|e| Error::Internal(format!("purge: {e}")))?;
        match self.store.delete_account(AccountDeletion { user_id: user, channel, deleted_at: self.now() }).await {
            Ok(()) | Err(StoreError::NotFound) => {}
            Err(e) => return Err(e.into()),
        }
        self.end_sessions(user, &devices);
        tracing::info!(
            account = %audit_ref(&user),
            channel = if channel == DeletionChannel::InApp { "app" } else { "web" },
            devices = devices.len(),
            objects_purged = objects,
            "account deleted"
        );
        Ok(())
    }
}

/// `hex(SHA-256("AETHER-AUDIT-REF-V1" ‖ user)[..8])`: the only account reference written to logs.
pub fn audit_ref(user: &Ulid) -> String {
    phone::hex(&sha256(&[b"AETHER-AUDIT-REF-V1", &user.0])[..8])
}

fn salted_delivery_key(raw: &[u8]) -> [u8; 48] {
    let salt = aether_core::rand::bytes::<16>();
    let hash = sha256(&[&salt, raw]);
    let mut stored = [0u8; 48];
    stored[..16].copy_from_slice(&salt);
    stored[16..].copy_from_slice(&hash);
    stored
}

/// Verifies the proof-of-work nonce for phone-less anonymous account creation.
pub fn verify_anonymous_pow(challenge: &[u8], auth_key: &[u8], pow_nonce: u64, difficulty_bits: u8) -> bool {
    if challenge.len() != 32 || auth_key.len() != 32 || difficulty_bits > 32 {
        return false;
    }
    let digest = sha256(&[ANON_POW_DOMAIN, challenge, auth_key, &pow_nonce.to_be_bytes()]);
    leading_zero_bits(&digest) >= u32::from(difficulty_bits)
}

/// Finds a `pow_nonce` satisfying [`verify_anonymous_pow`] for the given challenge and device auth key.
pub fn solve_anonymous_pow(challenge: &[u8], auth_key: &[u8], difficulty_bits: u8) -> u64 {
    let mut nonce = 0u64;
    loop {
        if verify_anonymous_pow(challenge, auth_key, nonce, difficulty_bits) {
            return nonce;
        }
        nonce = nonce.wrapping_add(1);
    }
}

fn leading_zero_bits(digest: &[u8; 32]) -> u32 {
    let mut bits = 0u32;
    for &b in digest {
        if b == 0 {
            bits += 8;
        } else {
            bits += b.leading_zeros();
            break;
        }
    }
    bits
}

/// Strict unpadded base64url (Go `base64.RawURLEncoding`).
fn raw_url(s: &str) -> Option<Vec<u8>> {
    if s.contains('=') {
        return None;
    }
    b64::decode_url(s).ok()
}

fn history_address(a: &Params) -> Result<(Vec<u8>, i64)> {
    let transfer = raw_url(a.get("transfer")).ok_or(Error::Invalid(None))?;
    let v = a.get("index");
    let index = if v == "manifest" || v.is_empty() { -1 } else { atoi(v).ok_or(Error::Invalid(None))? };
    Ok((transfer, index))
}

fn check_history_address(transfer: &[u8], index: i64) -> Result<()> {
    if transfer.len() != 16 || !(-1..4096).contains(&index) {
        return Err(Error::Invalid(Some("history chunk address")));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn go_integer_parsing() {
        assert_eq!(parse_u8("007"), Some(7));
        assert_eq!(parse_u8("255"), Some(255));
        assert_eq!(parse_u8("0000255"), Some(255));
        assert_eq!(parse_u8("256"), None);
        assert_eq!(parse_u8("+1"), None);
        assert_eq!(parse_u8(""), None);
        assert_eq!(atoi("-0001"), Some(-1));
        assert_eq!(atoi("+5"), Some(5));
        assert_eq!(atoi("0x5"), None);
        assert_eq!(atoi(" 5"), None);
        assert_eq!(atoi("99999999999999999999"), None);
    }

    #[test]
    fn device_auth_message_vector() {
        let user = Ulid::parse("01HWX6PB00041061050R3GG28A").unwrap();
        let nonce: Vec<u8> = (0u8..32).collect();
        assert_eq!(
            phone::hex(&device_auth_message(AUTH_DOMAIN, &nonce, &user, 2)),
            "4145544845522d415554482d5631000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f018f3a6b2c000102030405060708090a02"
        );
    }

    #[test]
    fn agreement_vector() {
        let identity = ed25519_dalek::SigningKey::from_bytes(&[3; 32]).verifying_key();
        let sig = (0..64)
            .map(|i| u8::from_str_radix(&"928373b7da269e910dadc808fed81717d5b5e9440f9089ff94772fe22b75bf3adaf8d4ccdfc344aa513be0359519b8c4dbd3e2ef734d8243a6dfb3af135cf801"[i * 2..i * 2 + 2], 16).unwrap())
            .collect::<Vec<u8>>();
        assert!(verify_agreement(identity.as_bytes(), &[9; 32], &sig).is_ok());
        assert!(matches!(verify_agreement(identity.as_bytes(), &[9; 31], &sig), Err(Error::Invalid(_))));
        assert!(matches!(verify_agreement(identity.as_bytes(), &[8; 32], &sig), Err(Error::Unauthorized)));
    }
}
