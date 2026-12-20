//! The P-256 arithmetic the OPRF needs beyond what graviola exposes: modular arithmetic in Montgomery form for
//! the field (`p`, for hash-to-curve and point decompression) and the group order (`n`, for client-side
//! unblinding in tests). Scalar multiplication itself is graviola's constant-time ECDH, which yields exactly
//! the x-coordinate `x(k·Q)` the protocol sends.
//!
//! Four 64-bit limbs, little-endian; CIOS Montgomery multiplication with a branch-free final subtraction.

/// A 256-bit integer as little-endian 64-bit limbs.
pub type U256 = [u64; 4];

/// A modulus with its Montgomery constants.
pub struct Modulus {
    m: U256,
    /// `-m⁻¹ mod 2⁶⁴`.
    inv: u64,
    /// `R² mod m` with `R = 2²⁵⁶`.
    r2: U256,
}

/// The field prime `p = 2²⁵⁶ − 2²²⁴ + 2¹⁹² + 2⁹⁶ − 1`.
pub const P: U256 = [0xffff_ffff_ffff_ffff, 0x0000_0000_ffff_ffff, 0, 0xffff_ffff_0000_0001];
/// The group order `n`.
pub const N: U256 = [0xf3b9_cac2_fc63_2551, 0xbce6_faad_a717_9e84, 0xffff_ffff_ffff_ffff, 0xffff_ffff_0000_0000];
/// The curve constant `b`.
const B: U256 = [0x3bce_3c3e_27d2_604b, 0x651d_06b0_cc53_b0f6, 0xb3eb_bd55_7698_86bc, 0x5ac6_35d8_aa3a_93e7];

impl Modulus {
    /// Derives the Montgomery constants for an odd modulus `m` with its top bit set.
    pub fn new(m: U256) -> Modulus {
        // Newton iteration doubles the correct low bits each round: 1 → 64 in six rounds.
        let mut x: u64 = 1;
        for _ in 0..6 {
            x = x.wrapping_mul(2u64.wrapping_sub(m[0].wrapping_mul(x)));
        }
        let mut r2 = [1u64, 0, 0, 0];
        for _ in 0..512 {
            let t = r2;
            r2 = add_mod(&t, &t, &m);
        }
        Modulus { m, inv: x.wrapping_neg(), r2 }
    }

    /// `a·b·R⁻¹ mod m` (inputs `< m`).
    pub fn mul(&self, a: &U256, b: &U256) -> U256 {
        let m = &self.m;
        let mut t = [0u64; 6];
        for &bi in b {
            let mut c: u128 = 0;
            for j in 0..4 {
                let s = u128::from(t[j]) + u128::from(a[j]) * u128::from(bi) + c;
                t[j] = s as u64;
                c = s >> 64;
            }
            let s = u128::from(t[4]) + c;
            t[4] = s as u64;
            t[5] = (s >> 64) as u64;

            let q = t[0].wrapping_mul(self.inv);
            let s = u128::from(t[0]) + u128::from(q) * u128::from(m[0]);
            let mut c = s >> 64;
            for j in 1..4 {
                let s = u128::from(t[j]) + u128::from(q) * u128::from(m[j]) + c;
                t[j - 1] = s as u64;
                c = s >> 64;
            }
            let s = u128::from(t[4]) + c;
            t[3] = s as u64;
            let s = u128::from(t[5]) + (s >> 64);
            t[4] = s as u64;
            t[5] = 0;
        }
        reduce_once([t[0], t[1], t[2], t[3]], t[4], m)
    }

    /// Into Montgomery form.
    pub fn to_mont(&self, a: &U256) -> U256 {
        self.mul(a, &self.r2)
    }

    /// Out of Montgomery form.
    pub fn from_mont(&self, a: &U256) -> U256 {
        self.mul(a, &[1, 0, 0, 0])
    }

    /// `aᵉ` for `a` in Montgomery form and a public exponent; the result is in Montgomery form.
    pub fn pow(&self, a: &U256, e: &U256) -> U256 {
        let mut acc = self.to_mont(&[1, 0, 0, 0]);
        for i in (0..256).rev() {
            acc = self.mul(&acc, &acc);
            if (e[i / 64] >> (i % 64)) & 1 == 1 {
                acc = self.mul(&acc, a);
            }
        }
        acc
    }

    pub fn add(&self, a: &U256, b: &U256) -> U256 {
        add_mod(a, b, &self.m)
    }

    pub fn sub(&self, a: &U256, b: &U256) -> U256 {
        let (d, borrow) = sub_raw(a, b);
        // Add m back when the subtraction wrapped (mask is all ones then).
        let mask = 0u64.wrapping_sub(borrow);
        let m = self.m.map(|l| l & mask);
        add_raw(&d, &m).0
    }

    /// The modulus.
    pub fn modulus(&self) -> &U256 {
        &self.m
    }
}

fn add_raw(a: &U256, b: &U256) -> (U256, u64) {
    let mut out = [0u64; 4];
    let mut c = 0u64;
    for i in 0..4 {
        let (s1, c1) = a[i].overflowing_add(b[i]);
        let (s2, c2) = s1.overflowing_add(c);
        out[i] = s2;
        c = u64::from(c1) + u64::from(c2);
    }
    (out, c)
}

fn sub_raw(a: &U256, b: &U256) -> (U256, u64) {
    let mut out = [0u64; 4];
    let mut borrow = 0u64;
    for i in 0..4 {
        let (d1, b1) = a[i].overflowing_sub(b[i]);
        let (d2, b2) = d1.overflowing_sub(borrow);
        out[i] = d2;
        borrow = u64::from(b1) + u64::from(b2);
    }
    (out, borrow)
}

/// `(hi·2²⁵⁶ + a) mod m` for a value below `2m`, without a data-dependent branch.
fn reduce_once(a: U256, hi: u64, m: &U256) -> U256 {
    let (d, borrow) = sub_raw(&a, m);
    // Keep `a` only when a − m underflowed and there was no carry out of the top limb.
    let keep_a = borrow & (1 ^ (hi & 1));
    let mask = 0u64.wrapping_sub(keep_a);
    let mut out = [0u64; 4];
    for i in 0..4 {
        out[i] = (a[i] & mask) | (d[i] & !mask);
    }
    out
}

fn add_mod(a: &U256, b: &U256, m: &U256) -> U256 {
    let (s, c) = add_raw(a, b);
    reduce_once(s, c, m)
}

/// Big-endian bytes → limbs.
pub fn from_be(b: &[u8; 32]) -> U256 {
    let mut out = [0u64; 4];
    for (i, limb) in out.iter_mut().enumerate() {
        let start = 32 - 8 * (i + 1);
        let mut w = [0u8; 8];
        w.copy_from_slice(&b[start..start + 8]);
        *limb = u64::from_be_bytes(w);
    }
    out
}

/// Limbs → big-endian bytes.
pub fn to_be(a: &U256) -> [u8; 32] {
    let mut out = [0u8; 32];
    for (i, limb) in a.iter().enumerate() {
        let start = 32 - 8 * (i + 1);
        out[start..start + 8].copy_from_slice(&limb.to_be_bytes());
    }
    out
}

/// `a < b`.
pub fn lt(a: &U256, b: &U256) -> bool {
    sub_raw(a, b).1 == 1
}

/// The P-256 field and its curve equation.
pub struct Field {
    fp: Modulus,
    /// `(p + 1) / 4`, the square-root exponent (`p ≡ 3 mod 4`).
    sqrt_exp: U256,
    b_mont: U256,
}

impl Default for Field {
    fn default() -> Self {
        Self::new()
    }
}

impl Field {
    pub fn new() -> Field {
        let fp = Modulus::new(P);
        // (p + 1) / 4: p + 1 does not overflow 256 bits (p < 2²⁵⁶ − 1).
        let (p1, _) = add_raw(&P, &[1, 0, 0, 0]);
        let mut sqrt_exp = [0u64; 4];
        for i in 0..4 {
            let hi = if i < 3 { p1[i + 1] << 62 } else { 0 };
            sqrt_exp[i] = (p1[i] >> 2) | hi;
        }
        let b_mont = fp.to_mont(&B);
        Field { fp, sqrt_exp, b_mont }
    }

    /// `x mod p` for any 256-bit `x` (one subtraction suffices: `2²⁵⁶ < 2p`).
    pub fn reduce(&self, x: &U256) -> U256 {
        reduce_once(*x, 0, &P)
    }

    /// The even-or-odd `y` with `y² = x³ − 3x + b`, or `None` when `x` is not on the curve. `x < p`.
    pub fn lift_x(&self, x: &U256, odd: bool) -> Option<U256> {
        let f = &self.fp;
        let xm = f.to_mont(x);
        let x3 = f.mul(&f.mul(&xm, &xm), &xm);
        let three_x = f.add(&f.add(&xm, &xm), &xm);
        let rhs = f.add(&f.sub(&x3, &three_x), &self.b_mont);
        let y = f.pow(&rhs, &self.sqrt_exp);
        if f.mul(&y, &y) != rhs {
            return None;
        }
        let y = f.from_mont(&y);
        let is_odd = y[0] & 1 == 1;
        Some(if is_odd == odd { y } else { f.sub(&[0; 4], &y) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn montgomery_round_trip_and_inverse() {
        let n = Modulus::new(N);
        let a = [0x1111_1111_1111_1111; 4];
        let am = n.to_mont(&a);
        assert_eq!(n.from_mont(&am), a);
        // Fermat inverse: a · a^(n−2) = 1.
        let (e, _) = sub_raw(&N, &[2, 0, 0, 0]);
        let inv = n.pow(&am, &e);
        assert_eq!(n.from_mont(&n.mul(&am, &inv)), [1, 0, 0, 0]);
    }

    #[test]
    fn generator_lifts_to_its_y() {
        let f = Field::new();
        let gx = from_be(&hex32("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"));
        let gy = from_be(&hex32("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"));
        assert_eq!(f.lift_x(&gx, true), Some(gy));
        assert_eq!(f.lift_x(&gx, false), Some(f.fp.sub(&[0; 4], &gy)));
    }

    pub(crate) fn hex32(s: &str) -> [u8; 32] {
        let mut out = [0u8; 32];
        for (i, o) in out.iter_mut().enumerate() {
            *o = u8::from_str_radix(&s[2 * i..2 * i + 2], 16).unwrap_or(0);
        }
        out
    }
}
