//! Pure-Rust, zero-unsafe, constant-time RFC 7748 X25519 Diffie-Hellman.
//!
//! Supports persistent static bridge keys (unlike `ring::agreement::EphemeralPrivateKey`,
//! which is single-use) on every target architecture without platform-specific assembly.
//! Field arithmetic uses 5x51-bit limbs modulo p = 2^255 - 19 with `subtle` constant-time swaps.

use ring::rand::{SecureRandom, SystemRandom};
use subtle::{Choice, ConditionallySelectable, ConstantTimeEq};
use zeroize::Zeroize;

/// Base point u = 9 on Curve25519 (RFC 7748 §4.1).
pub const BASEPOINT: [u8; 32] = {
    let mut b = [0u8; 32];
    b[0] = 9;
    b
};

/// A 32-byte X25519 secret scalar, zeroized on drop.
#[derive(Clone)]
pub struct SecretKey([u8; 32]);

impl Drop for SecretKey {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

impl Zeroize for SecretKey {
    fn zeroize(&mut self) {
        self.0.zeroize();
    }
}

/// A 32-byte X25519 public key (Montgomery u-coordinate).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct PublicKey(pub [u8; 32]);

impl SecretKey {
    /// Generates a fresh random secret key from OS CSPRNG.
    pub fn generate() -> Result<Self, &'static str> {
        let mut bytes = [0u8; 32];
        SystemRandom::new().fill(&mut bytes).map_err(|_| "csprng failed")?;
        Ok(Self::from_bytes(bytes))
    }

    /// Loads a secret key from 32 raw bytes and applies RFC 7748 clamping.
    pub fn from_bytes(mut bytes: [u8; 32]) -> Self {
        bytes[0] &= 248;
        bytes[31] &= 127;
        bytes[31] |= 64;
        Self(bytes)
    }

    pub fn to_bytes(&self) -> [u8; 32] {
        self.0
    }

    pub fn public_key(&self) -> PublicKey {
        PublicKey(x25519(&self.0, &BASEPOINT))
    }

    /// Computes X25519(self, peer), rejecting low-order all-zero outputs (RFC 7748 §6.1).
    pub fn diffie_hellman(&self, peer: &PublicKey) -> Option<[u8; 32]> {
        let shared = x25519(&self.0, &peer.0);
        let zero = [0u8; 32];
        if bool::from(shared.ct_eq(&zero)) {
            None
        } else {
            Some(shared)
        }
    }
}

/// RFC 7748 `X25519(k, u)` Montgomery ladder.
pub fn x25519(k: &[u8; 32], u: &[u8; 32]) -> [u8; 32] {
    let mut scalar = *k;
    scalar[0] &= 248;
    scalar[31] &= 127;
    scalar[31] |= 64;

    let x_1 = Field::from_bytes(u);
    let mut x_2 = Field::ONE;
    let mut z_2 = Field::ZERO;
    let mut x_3 = x_1;
    let mut z_3 = Field::ONE;
    let mut swap = Choice::from(0u8);

    for t in (0..255).rev() {
        let k_t = Choice::from((scalar[t >> 3] >> (t & 7)) & 1);
        let cond = swap ^ k_t;
        Field::cswap(&mut x_2, &mut x_3, cond);
        Field::cswap(&mut z_2, &mut z_3, cond);
        swap = k_t;

        let a = x_2.add(&z_2);
        let aa = a.square();
        let b = x_2.sub(&z_2);
        let bb = b.square();
        let e = aa.sub(&bb);
        let c = x_3.add(&z_3);
        let d = x_3.sub(&z_3);
        let da = d.mul(&a);
        let cb = c.mul(&b);
        x_3 = da.add(&cb).square();
        z_3 = x_1.mul(&da.sub(&cb).square());
        x_2 = aa.mul(&bb);
        z_2 = e.mul(&aa.add(&e.mul_a24()));
    }

    Field::cswap(&mut x_2, &mut x_3, swap);
    Field::cswap(&mut z_2, &mut z_3, swap);
    scalar.zeroize();

    x_2.mul(&z_2.invert()).to_bytes()
}

/// Element of GF(2^255 - 19) in 5 radix-2^51 limbs.
#[derive(Clone, Copy)]
struct Field([u64; 5]);

const MASK51: u64 = (1u64 << 51) - 1;

impl Field {
    const ZERO: Self = Self([0, 0, 0, 0, 0]);
    const ONE: Self = Self([1, 0, 0, 0, 0]);

    fn from_bytes(bytes: &[u8; 32]) -> Self {
        let load8 = |i: usize| -> u64 {
            u64::from_le_bytes([
                bytes[i],
                bytes[i + 1],
                bytes[i + 2],
                bytes[i + 3],
                bytes[i + 4],
                bytes[i + 5],
                bytes[i + 6],
                bytes[i + 7],
            ])
        };
        let l0 = load8(0) & MASK51;
        let l1 = (load8(6) >> 3) & MASK51;
        let l2 = (load8(12) >> 6) & MASK51;
        let l3 = (load8(19) >> 1) & MASK51;
        // RFC 7748 §5: mask bit 255 of the u-coordinate.
        let l4 = (load8(24) >> 12) & MASK51;
        Self([l0, l1, l2, l3, l4])
    }

    fn cswap(a: &mut Self, b: &mut Self, swap: Choice) {
        for i in 0..5 {
            u64::conditional_swap(&mut a.0[i], &mut b.0[i], swap);
        }
    }

    #[inline]
    fn reduce(mut t: [u64; 5]) -> Self {
        let c0 = t[0] >> 51;
        t[0] &= MASK51;
        t[1] += c0;
        let c1 = t[1] >> 51;
        t[1] &= MASK51;
        t[2] += c1;
        let c2 = t[2] >> 51;
        t[2] &= MASK51;
        t[3] += c2;
        let c3 = t[3] >> 51;
        t[3] &= MASK51;
        t[4] += c3;
        let c4 = t[4] >> 51;
        t[4] &= MASK51;
        t[0] += c4 * 19;
        let c0 = t[0] >> 51;
        t[0] &= MASK51;
        t[1] += c0;
        Self(t)
    }

    fn add(&self, rhs: &Self) -> Self {
        Self([
            self.0[0] + rhs.0[0],
            self.0[1] + rhs.0[1],
            self.0[2] + rhs.0[2],
            self.0[3] + rhs.0[3],
            self.0[4] + rhs.0[4],
        ])
    }

    fn sub(&self, rhs: &Self) -> Self {
        // Add 2p (every limb < 2^52, safe from underflow).
        const TWO_P0: u64 = 0x000f_ffff_ffff_ffda; // 2 * (2^51 - 19)
        const TWO_P1234: u64 = 0x000f_ffff_ffff_fffe; // 2 * (2^51 - 1)
        Self::reduce([
            (self.0[0] + TWO_P0) - rhs.0[0],
            (self.0[1] + TWO_P1234) - rhs.0[1],
            (self.0[2] + TWO_P1234) - rhs.0[2],
            (self.0[3] + TWO_P1234) - rhs.0[3],
            (self.0[4] + TWO_P1234) - rhs.0[4],
        ])
    }

    fn mul(&self, rhs: &Self) -> Self {
        let a = self.0;
        let b = rhs.0;
        let b1_19 = b[1] * 19;
        let b2_19 = b[2] * 19;
        let b3_19 = b[3] * 19;
        let b4_19 = b[4] * 19;

        let m = |x: u64, y: u64| -> u128 { u128::from(x) * u128::from(y) };

        let mut t0 = m(a[0], b[0]) + m(a[1], b4_19) + m(a[2], b3_19) + m(a[3], b2_19) + m(a[4], b1_19);
        let mut t1 = m(a[0], b[1]) + m(a[1], b[0]) + m(a[2], b4_19) + m(a[3], b3_19) + m(a[4], b2_19);
        let mut t2 = m(a[0], b[2]) + m(a[1], b[1]) + m(a[2], b[0]) + m(a[3], b4_19) + m(a[4], b3_19);
        let mut t3 = m(a[0], b[3]) + m(a[1], b[2]) + m(a[2], b[1]) + m(a[3], b[0]) + m(a[4], b4_19);
        let mut t4 = m(a[0], b[4]) + m(a[1], b[3]) + m(a[2], b[2]) + m(a[3], b[1]) + m(a[4], b[0]);

        t1 += t0 >> 51;
        t0 &= u128::from(MASK51);
        t2 += t1 >> 51;
        t1 &= u128::from(MASK51);
        t3 += t2 >> 51;
        t2 &= u128::from(MASK51);
        t4 += t3 >> 51;
        t3 &= u128::from(MASK51);
        t0 += (t4 >> 51) * 19;
        t4 &= u128::from(MASK51);
        t1 += t0 >> 51;
        t0 &= u128::from(MASK51);

        Self([t0 as u64, t1 as u64, t2 as u64, t3 as u64, t4 as u64])
    }

    fn square(&self) -> Self {
        self.mul(self)
    }

    fn mul_a24(&self) -> Self {
        const A24: u128 = 121_665;
        let mut t0 = u128::from(self.0[0]) * A24;
        let mut t1 = u128::from(self.0[1]) * A24;
        let mut t2 = u128::from(self.0[2]) * A24;
        let mut t3 = u128::from(self.0[3]) * A24;
        let mut t4 = u128::from(self.0[4]) * A24;
        t1 += t0 >> 51;
        t0 &= u128::from(MASK51);
        t2 += t1 >> 51;
        t1 &= u128::from(MASK51);
        t3 += t2 >> 51;
        t2 &= u128::from(MASK51);
        t4 += t3 >> 51;
        t3 &= u128::from(MASK51);
        t0 += (t4 >> 51) * 19;
        t4 &= u128::from(MASK51);
        t1 += t0 >> 51;
        t0 &= u128::from(MASK51);
        Self([t0 as u64, t1 as u64, t2 as u64, t3 as u64, t4 as u64])
    }

    fn pow2k(&self, k: usize) -> Self {
        let mut r = *self;
        for _ in 0..k {
            r = r.square();
        }
        r
    }

    /// Computes self^(p - 2) mod p = self^(2^255 - 21) mod p.
    fn invert(&self) -> Self {
        let t0 = self.square();
        let t1 = t0.pow2k(2);
        let t1 = self.mul(&t1);
        let t0 = t0.mul(&t1);
        let t2 = t0.square();
        let t1 = t1.mul(&t2);
        let t2 = t1.pow2k(5);
        let t1 = t2.mul(&t1);
        let t2 = t1.pow2k(10);
        let t2 = t2.mul(&t1);
        let t3 = t2.pow2k(20);
        let t2 = t3.mul(&t2);
        let t2 = t2.pow2k(10);
        let t1 = t2.mul(&t1);
        let t2 = t1.pow2k(50);
        let t2 = t2.mul(&t1);
        let t3 = t2.pow2k(100);
        let t2 = t3.mul(&t2);
        let t2 = t2.pow2k(50);
        let t1 = t2.mul(&t1);
        let t1 = t1.pow2k(5);
        t1.mul(&t0)
    }

    fn to_bytes(self) -> [u8; 32] {
        let mut l = Self::reduce(self.0).0;
        // Canonical reduction mod p = 2^255 - 19: compute l + 19, carry through, subtract p if >= p.
        let mut q = (l[0] + 19) >> 51;
        q = (l[1] + q) >> 51;
        q = (l[2] + q) >> 51;
        q = (l[3] + q) >> 51;
        q = (l[4] + q) >> 51;

        l[0] += 19 * q;
        let c0 = l[0] >> 51;
        l[0] &= MASK51;
        l[1] += c0;
        let c1 = l[1] >> 51;
        l[1] &= MASK51;
        l[2] += c1;
        let c2 = l[2] >> 51;
        l[2] &= MASK51;
        l[3] += c2;
        let c3 = l[3] >> 51;
        l[3] &= MASK51;
        l[4] += c3;
        l[4] &= MASK51;

        let mut out = [0u8; 32];
        let mut put = |offset: usize, v: u64| {
            let b = v.to_le_bytes();
            for (i, &byte) in b.iter().enumerate() {
                if offset + i < 32 {
                    out[offset + i] |= byte;
                }
            }
        };
        put(0, l[0]);
        put(6, l[1] << 3);
        put(12, l[2] << 6);
        put(19, l[3] << 1);
        put(25, l[4] << 4);
        out
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn hex(s: &str) -> [u8; 32] {
        let mut out = [0u8; 32];
        for i in 0..32 {
            out[i] = u8::from_str_radix(&s[i * 2..i * 2 + 2], 16).unwrap();
        }
        out
    }

    #[test]
    fn rfc7748_test_vectors() {
        // RFC 7748 §5.2 vector 1
        let scalar = hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4");
        let u = hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c");
        let expected = hex("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552");
        assert_eq!(x25519(&scalar, &u), expected);

        // RFC 7748 §5.2 vector 2
        let scalar2 = hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d");
        let u2 = hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493");
        let expected2 = hex("95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957");
        assert_eq!(x25519(&scalar2, &u2), expected2);

        // RFC 7748 §6.1 Diffie-Hellman Alice & Bob
        let alice_sk = SecretKey::from_bytes(hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"));
        let alice_pk = alice_sk.public_key();
        assert_eq!(alice_pk.0, hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"));
        let bob_sk = SecretKey::from_bytes(hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"));
        let bob_pk = bob_sk.public_key();
        assert_eq!(bob_pk.0, hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"));
        let expected_shared = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742");
        assert_eq!(alice_sk.diffie_hellman(&bob_pk).unwrap(), expected_shared);
        assert_eq!(bob_sk.diffie_hellman(&alice_pk).unwrap(), expected_shared);
    }

    #[test]
    fn matches_ring_x25519() {
        let rng = SystemRandom::new();
        let ring_sk = ring::agreement::EphemeralPrivateKey::generate(&ring::agreement::X25519, &rng).unwrap();
        let ring_pk_bytes: [u8; 32] = ring_sk.compute_public_key().unwrap().as_ref().try_into().unwrap();
        let our_sk = SecretKey::generate().unwrap();
        let our_pk = our_sk.public_key();
        let our_shared = our_sk.diffie_hellman(&PublicKey(ring_pk_bytes)).unwrap();
        let ring_shared = ring::agreement::agree_ephemeral(
            ring_sk,
            &ring::agreement::UnparsedPublicKey::new(&ring::agreement::X25519, our_pk.0),
            |material| <[u8; 32]>::try_from(material).unwrap(),
        )
        .unwrap();
        assert_eq!(our_shared, ring_shared);
    }
}
