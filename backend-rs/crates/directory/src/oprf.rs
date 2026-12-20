//! The discovery OPRF (contract 05 §7): key derivation, try-and-increment hash-to-curve, bucket/tag, and
//! evaluation `x(k·Q)` of a client's blinded point (graviola's constant-time ECDH does the multiplication).

use crate::p256::{self, Field};
use graviola::key_agreement::p256::{PublicKey, StaticPrivateKey};
use hmac::{Hmac, KeyInit, Mac};
use sha2::{Digest, Sha256};

const H2C_DOMAIN: &[u8] = b"Aether_Discovery_H2C_v1";
const TAG_DOMAIN: &[u8] = b"Aether_Discovery_Tag_v1";
const BUCKET_DOMAIN: &[u8] = b"Aether_Discovery_Bucket_v1";
const KEY_DOMAIN: &[u8] = b"Aether_Discovery_OPRF_Key_v1";

/// Why an OPRF operation failed.
#[derive(Debug, PartialEq, Eq)]
pub enum OprfError {
    /// No HMAC candidate in 256 tries was a valid scalar.
    NoKey,
    /// The bytes are not an accepted SEC1 encoding of a P-256 point.
    BadPoint,
}

/// The server's OPRF key.
pub struct Oprf {
    key: StaticPrivateKey,
    field: Field,
}

impl std::fmt::Debug for Oprf {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Oprf").finish_non_exhaustive()
    }
}

impl Oprf {
    /// `NewOPRFKey(secret)`: the first `HMAC-SHA256(secret, domain ‖ BE32(ctr))` in `1..n` (never reduced).
    pub fn new(secret: &[u8]) -> Result<Oprf, OprfError> {
        for ctr in 0u32..=255 {
            let Ok(mut mac) = Hmac::<Sha256>::new_from_slice(secret) else {
                return Err(OprfError::NoKey);
            };
            mac.update(KEY_DOMAIN);
            mac.update(&ctr.to_be_bytes());
            let cand = mac.finalize().into_bytes();
            if let Ok(key) = StaticPrivateKey::from_bytes(&cand) {
                return Ok(Oprf { key, field: Field::new() });
            }
        }
        Err(OprfError::NoKey)
    }

    /// The scalar, big-endian (tests only need it).
    pub fn scalar(&self) -> [u8; 32] {
        self.key.as_bytes()
    }

    /// The curve field helper.
    pub fn field(&self) -> &Field {
        &self.field
    }

    /// `x(k·Q)` for a SEC1 point (65-byte uncompressed or 33-byte compressed).
    pub fn evaluate(&self, point: &[u8]) -> Result<[u8; 32], OprfError> {
        let pk = parse_point(&self.field, point)?;
        self.key.diffie_hellman(&pk).map(|s| s.0).map_err(|_| OprfError::BadPoint)
    }

    /// `(Bucket(e164), Tag(x(k·HashToCurve(e164))))`.
    pub fn entry(&self, e164: &str) -> Result<(i32, [u8; 32]), OprfError> {
        let point = hash_to_curve(&self.field, e164);
        let x = self.evaluate(&point)?;
        Ok((bucket(e164), tag(&x)))
    }
}

/// Parses an accepted SEC1 encoding, pre-checking `(len, tag)` so only `04‖x‖y` and `02|03‖x` pass.
pub fn parse_point(field: &Field, b: &[u8]) -> Result<PublicKey, OprfError> {
    match (b.len(), b.first()) {
        (65, Some(0x04)) => PublicKey::from_x962_uncompressed(b).map_err(|_| OprfError::BadPoint),
        (33, Some(&t @ (0x02 | 0x03))) => {
            let mut xb = [0u8; 32];
            xb.copy_from_slice(&b[1..]);
            let x = p256::from_be(&xb);
            if !p256::lt(&x, &p256::P) {
                return Err(OprfError::BadPoint);
            }
            let y = field.lift_x(&x, t == 0x03).ok_or(OprfError::BadPoint)?;
            PublicKey::from_x962_uncompressed(&uncompressed(&xb, &p256::to_be(&y))).map_err(|_| OprfError::BadPoint)
        }
        _ => Err(OprfError::BadPoint),
    }
}

fn uncompressed(x: &[u8; 32], y: &[u8; 32]) -> [u8; 65] {
    let mut out = [0u8; 65];
    out[0] = 0x04;
    out[1..33].copy_from_slice(x);
    out[33..].copy_from_slice(y);
    out
}

/// `HashToCurve(e164)`: try-and-increment over a one-byte counter; the even root; 65-byte SEC1.
pub fn hash_to_curve(field: &Field, e164: &str) -> [u8; 65] {
    for ctr in 0u8..=255 {
        let digest: [u8; 32] =
            Sha256::new().chain_update(H2C_DOMAIN).chain_update([ctr]).chain_update(e164.as_bytes()).finalize().into();
        let x = field.reduce(&p256::from_be(&digest));
        if let Some(y) = field.lift_x(&x, false) {
            return uncompressed(&p256::to_be(&x), &p256::to_be(&y));
        }
    }
    // Every counter failing has probability 2⁻²⁵⁶; Go panics here too. Fall back to the generator's encoding
    // rather than aborting the process (the resulting tag simply never matches).
    let mut g = [0u8; 65];
    g[0] = 0x04;
    g[1..].copy_from_slice(&GENERATOR);
    g
}

const GENERATOR: [u8; 64] = [
    0x6b, 0x17, 0xd1, 0xf2, 0xe1, 0x2c, 0x42, 0x47, 0xf8, 0xbc, 0xe6, 0xe5, 0x63, 0xa4, 0x40, 0xf2, 0x77, 0x03, 0x7d,
    0x81, 0x2d, 0xeb, 0x33, 0xa0, 0xf4, 0xa1, 0x39, 0x45, 0xd8, 0x98, 0xc2, 0x96, 0x4f, 0xe3, 0x42, 0xe2, 0xfe, 0x1a,
    0x7f, 0x9b, 0x8e, 0xe7, 0xeb, 0x4a, 0x7c, 0x0f, 0x9e, 0x16, 0x2b, 0xce, 0x33, 0x57, 0x6b, 0x31, 0x5e, 0xce, 0xcb,
    0xb6, 0x40, 0x68, 0x37, 0xbf, 0x51, 0xf5,
];

/// `BE16(SHA-256(domain ‖ e164)[0..2])`.
pub fn bucket(e164: &str) -> i32 {
    let d = Sha256::new().chain_update(BUCKET_DOMAIN).chain_update(e164.as_bytes()).finalize();
    i32::from(u16::from_be_bytes([d[0], d[1]]))
}

/// `SHA-256(domain ‖ x)`.
pub fn tag(x: &[u8; 32]) -> [u8; 32] {
    Sha256::new().chain_update(TAG_DOMAIN).chain_update(x).finalize().into()
}

impl aether_auth::Discovery for Oprf {
    fn entry(&self, e164: &str) -> Result<(i32, Vec<u8>), String> {
        Oprf::entry(self, e164).map(|(b, t)| (b, t.to_vec())).map_err(|e| format!("{e:?}"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::p256::{Modulus, N};

    fn hex(b: &[u8]) -> String {
        b.iter().map(|x| format!("{x:02x}")).collect()
    }

    fn unhex(s: &str) -> Vec<u8> {
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
    }

    #[test]
    fn cross_language_vectors() {
        let k = Oprf::new(b"test-pepper").unwrap();
        assert_eq!(hex(&k.scalar()), "8d49956a6e383415dda119965c7bb7d111825fdde4b75bc52a75f3f035de7c10");
        let p = hash_to_curve(k.field(), "+447400123456");
        assert_eq!(
            hex(&p),
            "04dede15bc12541459f1bdab57753d8a6c00a4af6e31d1f8eb8c059484d6ccd9e907870aac22e293a9e6d7c13d32a79a0529a5fc5d695a04c9eaf3bdc056ddeaf0"
        );
        let (b, t) = k.entry("+447400123456").unwrap();
        assert_eq!(b, 30166);
        assert_eq!(hex(&t), "f0d599473a011ed50405da73553dbbe19c5d8bdda78ba9db65b6147d0ed9a2e7");
        assert_eq!(
            hex(&Oprf::new(b"pepper").unwrap().scalar()),
            "13293f608424248353bb3a06185d33e0219ef393aed2fb2777c2197fa0366448"
        );
    }

    #[test]
    fn additional_vectors() {
        let k = Oprf::new(b"test-pepper").unwrap();
        for (e164, bucket_v, x, t) in [
            (
                "+15551234567",
                16589,
                "7fa96a06eb66845671e23749e11af577a5b568a06645cff059390e913ec81397",
                "d9d6f8debc9a81d0403475fc543fab156716d5f14c1812dc44dfc75d5765165d",
            ),
            (
                "+15550000001",
                7707,
                "7e28dca21200237bed1e514a5c7154430783bf8eff6fe96b78020f52217421f7",
                "2247637aefeda1d049b751ce14a5762503a4ef46996d9a61483b25cd0384e3c6",
            ),
            (
                "+15550000002",
                15010,
                "beebf0d98845dc0fe1396cb340589b2564f608a88f333cf758d6aa5db313df66",
                "687f530fc37db52dc3e98eb34e7fc89a1d16e5a9f4ca741e7d890da1279fc649",
            ),
            (
                "+15550000003",
                13521,
                "991581649913bbe8ecf4f660f11748389156ebe295d0b1fc2ef800e07a724a36",
                "6544eeacbef9e90564ea5f91334a2f547432a9b0af4e2199623ff5bc80dbbb0a",
            ),
        ] {
            let p = hash_to_curve(k.field(), e164);
            assert_eq!(hex(&k.evaluate(&p).unwrap()), x, "{e164}");
            assert_eq!(bucket(e164), bucket_v);
            assert_eq!(hex(&k.entry(e164).unwrap().1), t);
        }
    }

    #[test]
    fn evaluate_accepts_all_three_encodings_and_rejects_others() {
        let k = Oprf::new(b"test-pepper").unwrap();
        let x = "3b26993ec2b08a951a870bd398f0a8658ebbfc41fc23f1780f65637477249525";
        let c = unhex("02dede15bc12541459f1bdab57753d8a6c00a4af6e31d1f8eb8c059484d6ccd9e9");
        assert_eq!(hex(&k.evaluate(&c).unwrap()), x);
        let mut c3 = c.clone();
        c3[0] = 3;
        assert_eq!(hex(&k.evaluate(&c3).unwrap()), x);
        let u = hash_to_curve(k.field(), "+447400123456");
        assert_eq!(hex(&k.evaluate(&u).unwrap()), x);
        let mut hybrid = u;
        hybrid[0] = 0x06;
        for bad in [&[][..], &[0u8][..], &[2, 1, 2][..], &hybrid[..], &u[..64], &[5u8; 33][..]] {
            assert_eq!(k.evaluate(bad), Err(OprfError::BadPoint));
        }
        let mut off = u;
        off[64] ^= 1;
        assert_eq!(k.evaluate(&off), Err(OprfError::BadPoint));
        let mut big = [0xffu8; 33];
        big[0] = 2;
        assert_eq!(k.evaluate(&big), Err(OprfError::BadPoint));
    }

    /// Client-side unblinding: x(k·B) lifted and multiplied by r⁻¹ gives x(k·P), whose tag is the stored one.
    #[test]
    fn fixed_blind_vector_unblinds_to_the_tag() {
        let k = Oprf::new(b"test-pepper").unwrap();
        let f = k.field();
        let p = hash_to_curve(f, "+447400123456");
        let r = [0x11u8; 32];
        let rk = StaticPrivateKey::from_bytes(&r).unwrap();
        let bx = rk.diffie_hellman(&PublicKey::from_x962_uncompressed(&p).unwrap()).unwrap().0;
        let mut blinded = vec![2u8];
        blinded.extend_from_slice(&bx);
        assert_eq!(hex(&blinded), "028a8c1e75c986944958320ccc73208ea4cb6b223435ce42dbdff8d94269180541");
        let ev = k.evaluate(&blinded).unwrap();
        assert_eq!(hex(&ev), "dafc186da45965c93b3de7766caa1ecb498c0c18a984f0f82d295d2e0f6c41be");

        let n = Modulus::new(N);
        let mut e = N;
        e[0] -= 2;
        let rinv = n.from_mont(&n.pow(&n.to_mont(&p256::from_be(&r)), &e));
        let rinv = StaticPrivateKey::from_bytes(&p256::to_be(&rinv)).unwrap();
        let mut lifted = vec![2u8];
        lifted.extend_from_slice(&ev);
        let unblinded = rinv.diffie_hellman(&parse_point(f, &lifted).unwrap()).unwrap().0;
        assert_eq!(hex(&tag(&unblinded)), "f0d599473a011ed50405da73553dbbe19c5d8bdda78ba9db65b6147d0ed9a2e7");
    }

    #[test]
    fn hostile_points_never_panic() {
        let k = Oprf::new(b"test-pepper").unwrap();
        let g = unhex("036b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296");
        let g_full = unhex(
            "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c2964fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5",
        );
        let mut rng = aether_core::fuzz::Rng::new(0x0f);
        rng.exercise(&[&g, &g_full], 3000, 70, |b| {
            assert_eq!(parse_point(&k.field, b).is_ok(), k.evaluate(b).is_ok());
        });
        // Every x below p either lifts to a point or is refused.
        for _ in 0..300 {
            let mut b = rng.bytes(33);
            b[0] = 2 + (b[0] & 1);
            let _ = parse_point(&k.field, &b);
        }
    }
}
