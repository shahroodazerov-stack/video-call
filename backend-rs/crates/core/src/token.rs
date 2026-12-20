//! EdDSA (Ed25519) access tokens, format-compatible with the Go gateway's golang-jwt tokens:
//!
//! ```text
//! base64url({"alg":"EdDSA","typ":"JWT"}) . base64url(claims) . base64url(ed25519 signature)
//! claims = {"iss","sub"=user ULID,"exp","nbf"=iat-30s,"iat","jti"=ULID,"dev"=device id,"dkf"=key fingerprint}
//! ```
//!
//! `dkf` binds a token to the device's auth key, so a re-registered or re-linked device slot with the same id does
//! not inherit tokens issued to its predecessor. Verification checks the algorithm, signature, issuer, expiry
//! (required), not-before, the subject and the device range 1..=6.

use crate::b64;
use crate::clock::Clock;
use crate::http::{ApiError, bearer_token};
use crate::ulid::Ulid;
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::sync::Arc;
use std::time::Duration;
use subtle::ConstantTimeEq;

/// An authenticated device.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Principal {
    pub user_id: Ulid,
    pub device_id: u8,
}

/// The token binding for a device auth key: base64url(SHA-256(key)[..12]).
pub fn key_fingerprint(auth_key: &[u8]) -> String {
    let h = Sha256::digest(auth_key);
    b64::encode_url(&h[..12])
}

/// Why a token was refused (never shown to clients, who only see 401).
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum TokenError {
    #[error("token malformed")]
    Malformed,
    #[error("token algorithm not allowed")]
    Algorithm,
    #[error("token signature invalid")]
    Signature,
    #[error("token issuer mismatch")]
    Issuer,
    #[error("token expired")]
    Expired,
    #[error("token not valid yet")]
    NotYetValid,
    #[error("token subject invalid")]
    Subject,
    #[error("token device id out of range")]
    Device,
}

const HEADER: &str = "{\"alg\":\"EdDSA\",\"typ\":\"JWT\"}";

#[derive(Serialize, Deserialize)]
struct Claims {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    iss: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    sub: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    exp: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    nbf: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    iat: Option<f64>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    jti: String,
    #[serde(default)]
    dev: u8,
    #[serde(default)]
    dkf: String,
}

#[derive(Deserialize)]
struct Header {
    alg: String,
}

/// Issues and verifies access tokens.
pub struct Tokens {
    signing: SigningKey,
    verifying: VerifyingKey,
    issuer: String,
    ttl: Duration,
    clock: Clock,
}

impl Tokens {
    /// A token service signing with the Ed25519 `seed`.
    pub fn new(seed: &[u8; 32], issuer: impl Into<String>, ttl: Duration, clock: Clock) -> Tokens {
        let signing = SigningKey::from_bytes(seed);
        let verifying = signing.verifying_key();
        Tokens { signing, verifying, issuer: issuer.into(), ttl, clock }
    }

    /// The token lifetime.
    pub fn ttl(&self) -> Duration {
        self.ttl
    }

    /// Returns a signed token for `p` bound to the auth-key fingerprint `key_fp`.
    pub fn issue(&self, p: Principal, key_fp: &str) -> String {
        let now = self.clock.now_secs();
        let claims = Claims {
            iss: self.issuer.clone(),
            sub: p.user_id.to_string(),
            exp: Some((now + self.ttl.as_secs() as i64) as f64),
            nbf: Some((now - 30) as f64),
            iat: Some(now as f64),
            jti: Ulid::new().to_string(),
            dev: p.device_id,
            dkf: key_fp.to_owned(),
        };
        // Integers are written without a fraction, matching golang-jwt's NumericDate at second precision.
        let claims =
            serde_json::to_string(&claims).map(|s| s.replace(".0,", ",").replace(".0}", "}")).unwrap_or_default();
        let mut token = String::with_capacity(256);
        token.push_str(&b64::encode_url(HEADER.as_bytes()));
        token.push('.');
        token.push_str(&b64::encode_url(claims.as_bytes()));
        let sig = self.signing.sign(token.as_bytes());
        token.push('.');
        token.push_str(&b64::encode_url(&sig.to_bytes()));
        token
    }

    /// Validates a token and returns its principal and key binding.
    pub fn verify(&self, token: &str) -> Result<(Principal, String), TokenError> {
        let mut parts = token.splitn(3, '.');
        let (Some(h), Some(c), Some(s)) = (parts.next(), parts.next(), parts.next()) else {
            return Err(TokenError::Malformed);
        };
        let header: Header =
            b64::decode_url(h).ok().and_then(|b| serde_json::from_slice(&b).ok()).ok_or(TokenError::Malformed)?;
        if header.alg != "EdDSA" {
            return Err(TokenError::Algorithm);
        }
        let sig = b64::decode_url(s).map_err(|_| TokenError::Malformed)?;
        let sig = Signature::from_slice(&sig).map_err(|_| TokenError::Signature)?;
        let signed = &token[..h.len() + 1 + c.len()];
        self.verifying.verify(signed.as_bytes(), &sig).map_err(|_| TokenError::Signature)?;
        let claims: Claims =
            b64::decode_url(c).ok().and_then(|b| serde_json::from_slice(&b).ok()).ok_or(TokenError::Malformed)?;
        if !bool::from(claims.iss.as_bytes().ct_eq(self.issuer.as_bytes())) {
            return Err(TokenError::Issuer);
        }
        let now = self.clock.now_secs() as f64;
        match claims.exp {
            Some(exp) if now < exp => {}
            _ => return Err(TokenError::Expired),
        }
        if claims.nbf.is_some_and(|nbf| now < nbf) {
            return Err(TokenError::NotYetValid);
        }
        let user_id = Ulid::parse(&claims.sub).map_err(|_| TokenError::Subject)?;
        if !(1..=6).contains(&claims.dev) {
            return Err(TokenError::Device);
        }
        Ok((Principal { user_id, device_id: claims.dev }, claims.dkf))
    }
}

/// Looks up a registered device's auth key (implemented by the store).
pub trait DeviceAuthKeys: Send + Sync {
    /// The Ed25519 auth key of `(user, device)`, or `None` when the device is not registered.
    fn device_auth_key(&self, user: &Ulid, device: u8) -> Option<Vec<u8>>;
}

/// Authenticates bearer tokens: a valid signature AND a still-registered device whose auth key matches the token's
/// binding (revoked companions and re-registered accounts lose access immediately).
#[derive(Clone)]
pub struct Authenticator {
    tokens: Arc<Tokens>,
    keys: Arc<dyn DeviceAuthKeys>,
}

impl Authenticator {
    /// Combines the token service with the device registry.
    pub fn new(tokens: Arc<Tokens>, keys: Arc<dyn DeviceAuthKeys>) -> Authenticator {
        Authenticator { tokens, keys }
    }

    /// The token service.
    pub fn tokens(&self) -> &Arc<Tokens> {
        &self.tokens
    }

    /// Validates `token` against the device registry.
    pub fn authenticate_token(&self, token: &str) -> Option<Principal> {
        let (p, fp) = self.tokens.verify(token).ok()?;
        let key = self.keys.device_auth_key(&p.user_id, p.device_id)?;
        let want = key_fingerprint(&key);
        bool::from(want.as_bytes().ct_eq(fp.as_bytes())).then_some(p)
    }

    /// The principal of a request's access token (header or `access_token` query), or the 401 the Go middleware
    /// answers.
    pub fn require<B>(&self, req: &http::Request<B>) -> Result<Principal, ApiError> {
        self.authenticate_token(&bearer_token(req.headers(), req.uri())).ok_or_else(ApiError::unauthorized_token)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use std::sync::Mutex;

    struct Keys(Mutex<HashMap<(Ulid, u8), Vec<u8>>>);
    impl DeviceAuthKeys for Keys {
        fn device_auth_key(&self, user: &Ulid, device: u8) -> Option<Vec<u8>> {
            self.0.lock().ok()?.get(&(*user, device)).cloned()
        }
    }

    #[test]
    fn issue_verify_and_binding() {
        let clock = Clock::manual(1_765_000_000_000);
        let tokens = Arc::new(Tokens::new(&[7; 32], "aether-gateway", Duration::from_secs(3600), clock.clone()));
        let p = Principal { user_id: Ulid::new(), device_id: 2 };
        let key = vec![9u8; 32];
        let t = tokens.issue(p, &key_fingerprint(&key));
        assert_eq!(tokens.verify(&t).map(|v| v.0), Ok(p));
        let keys = Arc::new(Keys(Mutex::new(HashMap::from([((p.user_id, 2), key)]))));
        let auth = Authenticator::new(tokens.clone(), keys.clone());
        assert_eq!(auth.authenticate_token(&t), Some(p));
        // Re-linked slot with another key: the old token no longer works.
        keys.0.lock().map(|mut m| m.insert((p.user_id, 2), vec![1u8; 32])).ok();
        assert_eq!(auth.authenticate_token(&t), None);
        clock.advance(Duration::from_secs(3600));
        assert_eq!(tokens.verify(&t).err(), Some(TokenError::Expired));
        let other = Tokens::new(&[8; 32], "aether-gateway", Duration::from_secs(3600), clock);
        assert_eq!(other.verify(&t).err(), Some(TokenError::Signature));
    }

    #[test]
    fn claims_are_integers() {
        let tokens = Tokens::new(&[1; 32], "iss", Duration::from_secs(60), Clock::manual(1_000_000));
        let t = tokens.issue(Principal { user_id: Ulid([1; 16]), device_id: 1 }, "fp");
        let claims = t.split('.').nth(1).and_then(|c| b64::decode_url(c).ok()).unwrap_or_default();
        let s = String::from_utf8(claims).unwrap_or_default();
        assert!(s.contains("\"exp\":1060,") && s.contains("\"iat\":1000,") && s.contains("\"nbf\":970,"), "{s}");
    }

    #[test]
    fn mutated_tokens_never_panic_and_never_verify() {
        let clock = Clock::manual(1_765_000_000_000);
        let tokens = Tokens::new(&[7; 32], "aether-gateway", Duration::from_secs(3600), clock);
        let good = tokens.issue(Principal { user_id: Ulid::new(), device_id: 2 }, "fp");
        let mut rng = crate::fuzz::Rng::new(0x70c);
        rng.exercise(&[good.as_bytes()], 4000, 200, |b| {
            let s = String::from_utf8_lossy(b);
            if s != good {
                assert!(tokens.verify(&s).is_err(), "{s}");
            }
        });
    }
}
