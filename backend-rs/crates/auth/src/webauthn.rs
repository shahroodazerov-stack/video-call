//! Passkey ceremonies (contract 01 §9): `clientDataJSON` checks, authenticator data, attestation objects whose
//! statements are deliberately not verified (only the `fmt` allow-list), ES256 / EdDSA COSE keys stored as PKIX
//! SubjectPublicKeyInfo DER, and assertions with the signature-counter rule.

use crate::cbor::{self, Value};
use graviola::hashing::Sha256 as GSha256;
use graviola::signing::ecdsa::{P256, VerifyingKey as EcKey};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

const FLAG_UP: u8 = 0x01;
const FLAG_UV: u8 = 0x04;
const FLAG_AT: u8 = 0x40;

/// DER prefix of a P-256 SubjectPublicKeyInfo (followed by `04 ‖ X ‖ Y`).
pub const P256_SPKI_PREFIX: [u8; 26] = [
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a, 0x86, 0x48, 0xce,
    0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
];
/// DER prefix of an Ed25519 SubjectPublicKeyInfo (followed by the 32-byte key).
pub const ED25519_SPKI_PREFIX: [u8; 12] = [0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00];

/// Attestation formats accepted (statements are not verified).
const FORMATS: [&str; 5] = ["none", "packed", "android-key", "android-safetynet", "apple"];

/// A verification failure (always answered as 401 `unauthorized`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Failed(pub &'static str);

/// The relying party.
#[derive(Debug, Clone)]
pub struct RelyingParty {
    pub id: String,
    pub origins: Vec<String>,
}

/// A newly registered credential.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Credential {
    pub id: Vec<u8>,
    /// PKIX SubjectPublicKeyInfo DER.
    pub public_key: Vec<u8>,
    pub sign_count: u32,
}

struct AuthData<'a> {
    rp_id_hash: &'a [u8],
    flags: u8,
    sign_count: u32,
    credential: Option<(&'a [u8], Value)>,
}

impl RelyingParty {
    fn check_client_data(&self, typ: &str, challenge: &[u8], cdj: &[u8]) -> Result<(), Failed> {
        let v: serde_json::Value = serde_json::from_slice(cdj).map_err(|_| Failed("client data"))?;
        let field = |name: &str| -> Option<&str> {
            // Go's decoder matches keys case-insensitively; exact keys are tried first.
            let o = v.as_object()?;
            o.get(name).or_else(|| o.iter().find(|(k, _)| k.eq_ignore_ascii_case(name)).map(|(_, v)| v))?.as_str()
        };
        if field("type") != Some(typ) {
            return Err(Failed("client data type"));
        }
        let got = aether_core::b64::decode_url(field("challenge").unwrap_or("")).map_err(|_| Failed("challenge"))?;
        if field("challenge").is_some_and(|c| c.contains('=')) || !bool::from(got.ct_eq(challenge)) {
            return Err(Failed("challenge"));
        }
        let origin = field("origin").unwrap_or("");
        if !self.origins.iter().any(|o| o == origin) {
            return Err(Failed("origin"));
        }
        Ok(())
    }

    fn check_auth_data(&self, a: &AuthData<'_>) -> Result<(), Failed> {
        let want = Sha256::digest(self.id.as_bytes());
        if !bool::from(want.as_slice().ct_eq(a.rp_id_hash)) {
            return Err(Failed("rp id hash"));
        }
        if a.flags & FLAG_UP == 0 || a.flags & FLAG_UV == 0 {
            return Err(Failed("user presence/verification"));
        }
        Ok(())
    }

    /// Verifies a registration ceremony. `expected_id` is the request's `credential_id` when the field was present
    /// (even empty); `None` skips the comparison.
    pub fn verify_registration(
        &self,
        challenge: &[u8],
        client_data_json: &[u8],
        attestation_object: &[u8],
        expected_id: Option<&[u8]>,
    ) -> Result<Credential, Failed> {
        self.check_client_data("webauthn.create", challenge, client_data_json)?;
        let (att, _) = cbor::decode(attestation_object).map_err(|_| Failed("attestation cbor"))?;
        if !matches!(att, Value::Map(_)) {
            return Err(Failed("attestation not a map"));
        }
        let auth_data: &[u8] = match att.text("authData") {
            Some(Value::Bytes(b)) => b,
            _ => &[],
        };
        let fmt_ok = match att.text("fmt") {
            Some(Value::Text(t)) => FORMATS.iter().any(|f| f.as_bytes() == t.as_slice()),
            _ => false,
        };
        if !fmt_ok {
            return Err(Failed("attestation format"));
        }
        let a = parse_auth_data(auth_data)?;
        self.check_auth_data(&a)?;
        let Some((id, cose)) = a.credential else { return Err(Failed("no attested credential")) };
        if let Some(want) = expected_id
            && want != id
        {
            return Err(Failed("credential id"));
        }
        Ok(Credential { id: id.to_vec(), public_key: cose_to_spki(&cose)?, sign_count: a.sign_count })
    }

    /// Verifies an assertion against a stored SPKI key and counter; returns the new counter.
    pub fn verify_assertion(
        &self,
        challenge: &[u8],
        client_data_json: &[u8],
        authenticator_data: &[u8],
        signature: &[u8],
        public_key: &[u8],
        stored_count: u32,
    ) -> Result<u32, Failed> {
        self.check_client_data("webauthn.get", challenge, client_data_json)?;
        let a = parse_auth_data(authenticator_data)?;
        self.check_auth_data(&a)?;
        let mut signed = Vec::with_capacity(authenticator_data.len() + 32);
        signed.extend_from_slice(authenticator_data);
        signed.extend_from_slice(&Sha256::digest(client_data_json));
        verify_spki(public_key, &signed, signature)?;
        let new = a.sign_count;
        if (new != 0 || stored_count != 0) && new <= stored_count {
            return Err(Failed("signature counter did not increase"));
        }
        Ok(new)
    }
}

fn parse_auth_data(b: &[u8]) -> Result<AuthData<'_>, Failed> {
    if b.len() < 37 {
        return Err(Failed("authenticator data too short"));
    }
    let flags = b[32];
    let sign_count = u32::from_be_bytes([b[33], b[34], b[35], b[36]]);
    let mut credential = None;
    if flags & FLAG_AT != 0 {
        let rest = &b[37..];
        if rest.len() < 18 {
            return Err(Failed("attested data too short"));
        }
        let n = usize::from(u16::from_be_bytes([rest[16], rest[17]]));
        if n == 0 || n > 1023 || rest.len() < 18 + n {
            return Err(Failed("credential id length"));
        }
        let id = &rest[18..18 + n];
        let (key, _) = cbor::decode(&rest[18 + n..]).map_err(|_| Failed("cose key"))?;
        if !matches!(key, Value::Map(_)) {
            return Err(Failed("cose key not a map"));
        }
        credential = Some((id, key));
    }
    Ok(AuthData { rp_id_hash: &b[..32], flags, sign_count, credential })
}

fn cose_to_spki(k: &Value) -> Result<Vec<u8>, Failed> {
    let (kty, alg, crv) = (Value::as_i64(k.int(1)), Value::as_i64(k.int(3)), Value::as_i64(k.int(-1)));
    let bytes = |label: i64| match k.int(label) {
        Some(Value::Bytes(b)) => b.as_slice(),
        _ => &[],
    };
    match (kty, alg, crv) {
        (2, -7, 1) => {
            let (x, y) = (bytes(-2), bytes(-3));
            if x.len() != 32 || y.len() != 32 {
                return Err(Failed("ec2 coordinates"));
            }
            let mut point = [0u8; 65];
            point[0] = 4;
            point[1..33].copy_from_slice(x);
            point[33..].copy_from_slice(y);
            EcKey::<P256>::from_x962_uncompressed(&point).map_err(|_| Failed("point not on P-256"))?;
            Ok([&P256_SPKI_PREFIX[..], &point[..]].concat())
        }
        (1, -8, 6) => {
            let x = bytes(-2);
            if x.len() != 32 {
                return Err(Failed("okp key"));
            }
            Ok([&ED25519_SPKI_PREFIX[..], x].concat())
        }
        _ => Err(Failed("unsupported COSE key")),
    }
}

fn verify_spki(spki: &[u8], msg: &[u8], sig: &[u8]) -> Result<(), Failed> {
    if let Some(point) = spki.strip_prefix(&P256_SPKI_PREFIX[..]) {
        let key = EcKey::<P256>::from_x962_uncompressed(point).map_err(|_| Failed("stored key"))?;
        return key.verify_asn1::<GSha256>(&[msg], sig).map_err(|_| Failed("signature"));
    }
    if let Some(raw) = spki.strip_prefix(&ED25519_SPKI_PREFIX[..]) {
        let raw: [u8; 32] = raw.try_into().map_err(|_| Failed("stored key"))?;
        let sig: [u8; 64] = sig.try_into().map_err(|_| Failed("signature"))?;
        let key = ed25519_dalek::VerifyingKey::from_bytes(&raw).map_err(|_| Failed("stored key"))?;
        return key.verify_strict_or_go(msg, &sig);
    }
    Err(Failed("stored key type"))
}

/// Go `crypto/ed25519.Verify` semantics: cofactorless, canonical `S` required, small-order keys accepted.
pub trait GoVerify {
    fn verify_strict_or_go(&self, msg: &[u8], sig: &[u8; 64]) -> Result<(), Failed>;
}

impl GoVerify for ed25519_dalek::VerifyingKey {
    fn verify_strict_or_go(&self, msg: &[u8], sig: &[u8; 64]) -> Result<(), Failed> {
        use ed25519_dalek::Verifier;
        let sig = ed25519_dalek::Signature::from_bytes(sig);
        self.verify(msg, &sig).map_err(|_| Failed("signature"))
    }
}

/// Ed25519 verification with Go semantics over raw key bytes.
pub fn ed25519_verify(public_key: &[u8], msg: &[u8], sig: &[u8]) -> bool {
    let (Ok(pk), Ok(sig)) = (<[u8; 32]>::try_from(public_key), <[u8; 64]>::try_from(sig)) else { return false };
    let Ok(key) = ed25519_dalek::VerifyingKey::from_bytes(&pk) else { return false };
    key.verify_strict_or_go(msg, &sig).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
    }

    fn rp() -> RelyingParty {
        RelyingParty { id: "aether.local".into(), origins: vec!["android:apk-key-hash:test".into()] }
    }

    const ATT: &str = "a363666d74646e6f6e656761747453746d74a06861757468446174615870c977d60a96438483268b9c2714d466c53b87f6ac7c90f1a0502ebb59c9e89ebc450000000100000000000000000000000000000000000f63726564656e7469616c2d30303031a4010103272006215820ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c";

    fn challenge() -> Vec<u8> {
        (0u8..32).collect()
    }

    fn cdj(typ: &str) -> Vec<u8> {
        format!(r#"{{"challenge":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8","crossOrigin":false,"origin":"android:apk-key-hash:test","type":"{typ}"}}"#).into_bytes()
    }

    #[test]
    fn go_vectors_register_and_assert() {
        let cred = rp().verify_registration(&challenge(), &cdj("webauthn.create"), &hex(ATT), None).unwrap();
        assert_eq!(cred.id, b"credential-0001");
        assert_eq!(
            cred.public_key,
            hex("302a300506032b6570032100ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c")
        );
        assert_eq!(cred.sign_count, 1);
        assert!(rp().verify_registration(&challenge(), &cdj("webauthn.create"), &hex(ATT), Some(b"")).is_err());
        assert!(rp().verify_registration(&challenge(), &cdj("webauthn.get"), &hex(ATT), None).is_err());

        let ad = hex("c977d60a96438483268b9c2714d466c53b87f6ac7c90f1a0502ebb59c9e89ebc0500000002");
        let sig = hex(
            "f8fd60c41a7bca55e690a8493eb5e1642273190968dbb09b76a815196ac13a0372c49532d52b661ef5600938283714676121c534910ab55c008fcf164a31f904",
        );
        assert_eq!(rp().verify_assertion(&challenge(), &cdj("webauthn.get"), &ad, &sig, &cred.public_key, 1), Ok(2));
        assert!(rp().verify_assertion(&challenge(), &cdj("webauthn.get"), &ad, &sig, &cred.public_key, 2).is_err());
        let mut wrong = rp();
        wrong.origins = vec!["https://evil".into()];
        assert!(wrong.verify_assertion(&challenge(), &cdj("webauthn.get"), &ad, &sig, &cred.public_key, 1).is_err());
    }

    #[test]
    fn p256_generator_spki() {
        let x = hex("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296");
        let y = hex("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5");
        let key = Value::Map(vec![
            (cbor::Key::Int(1), Value::Int(2)),
            (cbor::Key::Int(3), Value::Int(-7)),
            (cbor::Key::Int(-1), Value::Int(1)),
            (cbor::Key::Int(-2), Value::Bytes(x)),
            (cbor::Key::Int(-3), Value::Bytes(y.clone())),
        ]);
        assert_eq!(
            cose_to_spki(&key).unwrap(),
            hex(
                "3059301306072a8648ce3d020106082a8648ce3d030107034200046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c2964fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
            )
        );
        let mut bad = y;
        bad[31] ^= 1;
        let off = Value::Map(vec![
            (cbor::Key::Int(1), Value::Int(2)),
            (cbor::Key::Int(3), Value::Int(-7)),
            (cbor::Key::Int(-1), Value::Int(1)),
            (cbor::Key::Int(-2), Value::Bytes(vec![1; 32])),
            (cbor::Key::Int(-3), Value::Bytes(bad)),
        ]);
        assert!(cose_to_spki(&off).is_err());
    }

    #[test]
    fn hostile_ceremonies_never_panic_or_pass() {
        let att = hex(ATT);
        let ad = hex("c977d60a96438483268b9c2714d466c53b87f6ac7c90f1a0502ebb59c9e89ebc0500000002");
        let cred = rp().verify_registration(&challenge(), &cdj("webauthn.create"), &att, None).unwrap();
        let sig = hex(
            "f8fd60c41a7bca55e690a8493eb5e1642273190968dbb09b76a815196ac13a0372c49532d52b661ef5600938283714676121c534910ab55c008fcf164a31f904",
        );
        let get = cdj("webauthn.get");
        let create = cdj("webauthn.create");
        let mut rng = aether_core::fuzz::Rng::new(0xa7);
        rng.exercise(&[&att], 4000, 64, |b| {
            let _ = rp().verify_registration(&challenge(), &create, b, None);
            let _ = parse_auth_data(b);
        });
        rng.exercise(&[&create, &get], 4000, 64, |b| {
            let _ = rp().verify_registration(&challenge(), b, &att, None);
        });
        rng.exercise(&[&ad, &sig, &get], 4000, 64, |b| {
            // Any change to the signed data, the signature or the client data must fail the assertion.
            for (a, s, c) in [(b, &sig[..], &get[..]), (&ad[..], b, &get[..]), (&ad[..], &sig[..], b)] {
                if (a, s, c) != (&ad[..], &sig[..], &get[..]) {
                    let r = rp().verify_assertion(&challenge(), c, a, s, &cred.public_key, 1);
                    assert!(r.is_err(), "{a:?} {s:?} {c:?}");
                }
            }
        });
    }
}
