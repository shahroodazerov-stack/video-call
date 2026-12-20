//! Signed download URLs (contract 04 §1.11): `exp` (Unix seconds) and
//! `sig = base64url(HMAC-SHA256(key, "aether-media-v1" ‖ 0 ‖ id ‖ 0 ‖ exp))`.

use aether_core::Ulid;
use hmac::{Hmac, KeyInit, Mac};
use sha2::Sha256;
use subtle::ConstantTimeEq;

/// Why a signed URL was refused.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UrlError {
    /// Malformed or wrong signature (403).
    Signature,
    /// Valid but past `exp` (410).
    Expired,
}

/// Mints and checks download URLs.
pub struct Signer {
    key: Vec<u8>,
    ttl_secs: i64,
}

impl Signer {
    pub fn new(key: Vec<u8>, ttl_secs: i64) -> Signer {
        Signer { key, ttl_secs }
    }

    fn mac(&self, id: &Ulid, exp: i64) -> [u8; 32] {
        // HMAC takes keys of any length, so this never fails.
        let Ok(mut m) = <Hmac<Sha256> as KeyInit>::new_from_slice(&self.key) else { return [0; 32] };
        m.update(b"aether-media-v1\0");
        m.update(id.to_string().as_bytes());
        m.update(b"\0");
        m.update(exp.to_string().as_bytes());
        m.finalize().into_bytes().into()
    }

    /// `(exp, sig)` for `id` at `now_ms`.
    pub fn sign(&self, id: &Ulid, now_ms: i64) -> (i64, String) {
        let exp = (now_ms + self.ttl_secs * 1000).div_euclid(1000);
        (exp, aether_core::b64::encode_url(&self.mac(id, exp)))
    }

    /// Checks query values `exp` and `sig` at `now_secs`.
    pub fn verify(&self, id: &Ulid, exp: &str, sig: &str, now_secs: i64) -> Result<(), UrlError> {
        let exp: i64 = exp.parse().map_err(|_| UrlError::Signature)?;
        let sig = aether_core::b64::decode_url(sig).map_err(|_| UrlError::Signature)?;
        if !bool::from(sig.ct_eq(&self.mac(id, exp))) {
            return Err(UrlError::Signature);
        }
        if now_secs > exp {
            return Err(UrlError::Expired);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn id() -> Ulid {
        Ulid::parse("01ARZ3NDEKTSV4RRFFQ69G5FAV").unwrap()
    }

    #[test]
    fn go_vectors() {
        let s = Signer::new((0u8..32).collect(), 900);
        let (exp, sig) = s.sign(&id(), 1_800_000_000_000);
        assert_eq!((exp, sig.as_str()), (1_800_000_900, "uZR5nLlCj6etzJ6pjybTwdz3dqUqWCIO1GpRisNkN2s"));
        assert_eq!(s.sign(&id(), 1_800_000_000_999).0, 1_800_000_900, "floored to the second");
        assert_eq!(s.verify(&id(), "1800000900", &sig, 1_800_000_900), Ok(()));
        assert_eq!(s.verify(&id(), "1800000900", &sig, 1_800_000_901), Err(UrlError::Expired));
        assert_eq!(s.verify(&id(), "1800000900", &format!("{sig}="), 0), Err(UrlError::Signature));
        assert_eq!(s.verify(&id(), "+1800000900", &sig, 0), Ok(()));
        assert_eq!(s.verify(&id(), "01800000900", &sig, 0), Ok(()));
        assert_eq!(s.verify(&id(), "1800004500", &sig, 0), Err(UrlError::Signature));
        assert_eq!(s.verify(&id(), "", &sig, 0), Err(UrlError::Signature));
        let lower = Ulid::parse("01arz3ndektsv4rrffq69g5fav").unwrap();
        assert_eq!(s.verify(&lower, "1800000900", &sig, 0), Ok(()));
        assert_eq!(Signer::new(vec![1; 32], 900).verify(&id(), "1800000900", &sig, 0), Err(UrlError::Signature));
        let k = Signer::new(b"k".to_vec(), 60);
        assert_eq!(k.sign(&id(), 1_800_000_000_000).1, "f_gYjBYby4pw8ZjdISAcL5Toq8se0Pe_rHJXPpVpcNk");
    }
}
