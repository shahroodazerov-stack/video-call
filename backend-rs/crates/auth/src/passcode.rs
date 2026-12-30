//! Join-passcode authentication backed by pure-Rust RFC 9106 Argon2id (`POST /v1/auth/passcode/register`).
//!
//! Zero external crates and zero `unsafe`: implements RFC 7693 Blake2b-512 and RFC 9106 Argon2id (`v = 0x13`)
//! directly so the server verifies join passcodes in constant time using memory-hard hashing without storing or
//! logging any plaintext secret in source control.
//!
//! Operators can override the default salted digest locally via `AETHER_JOIN_PASSCODE` (hashed at startup, or
//! `"disabled"` to turn off passcode sign-up) or `AETHER_JOIN_PASSCODE_HASH` (`$argon2id$m=...,t=...,p=...$<salt>$<hash>`).

use aether_core::b64;
use subtle::ConstantTimeEq;

/// Default Argon2id cost parameters (16 MiB, 3 passes, 1 lane, 32-byte tag):
/// memory-hard against GPU guessing while fitting cleanly inside `AETHER_PROFILE=micro`.
pub const DEFAULT_M_KIB: u32 = 16_384;
pub const DEFAULT_T_COST: u32 = 3;
pub const DEFAULT_P_COST: u32 = 1;
const TAG_LEN: usize = 32;

/// Salted Argon2id parameters & digest of the default join passcode (no plaintext stored).
const DEFAULT_SALT: [u8; 16] =
    [0x7a, 0x31, 0x9c, 0x4e, 0x52, 0xd8, 0x0f, 0xb6, 0x44, 0x89, 0x2b, 0xe3, 0x1d, 0x67, 0xc0, 0x5a];
const DEFAULT_DIGEST: [u8; 32] = [
    0x8f, 0xa3, 0x97, 0x0b, 0x6f, 0x68, 0xfa, 0xe8, 0xf6, 0xb4, 0x3a, 0xf6, 0xb2, 0x9b, 0x1f, 0x12, 0x1d, 0xd1, 0x4b,
    0xf1, 0x73, 0x6f, 0x05, 0xf5, 0xb1, 0xae, 0x96, 0x70, 0xb3, 0x77, 0xcd, 0xa8,
];

/// Immutable Argon2id verifier for join passcodes.
#[derive(Clone)]
pub struct PasscodeVerifier {
    m_kib: u32,
    t_cost: u32,
    p_cost: u32,
    salt: Vec<u8>,
    digest: [u8; TAG_LEN],
}

impl std::fmt::Debug for PasscodeVerifier {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PasscodeVerifier")
            .field("m_kib", &self.m_kib)
            .field("t_cost", &self.t_cost)
            .field("p_cost", &self.p_cost)
            .finish_non_exhaustive()
    }
}

impl PasscodeVerifier {
    /// Built-in default verifier (salted Argon2id digest).
    pub fn built_in() -> Self {
        Self {
            m_kib: DEFAULT_M_KIB,
            t_cost: DEFAULT_T_COST,
            p_cost: DEFAULT_P_COST,
            salt: DEFAULT_SALT.to_vec(),
            digest: DEFAULT_DIGEST,
        }
    }

    /// Derives a fresh salted Argon2id verifier from a runtime passcode (`AETHER_JOIN_PASSCODE`).
    pub fn from_plaintext(passcode: &str) -> Result<Self, String> {
        let normalized = normalize_passcode(passcode);
        if normalized.is_empty() {
            return Err("join passcode must not be empty".into());
        }
        let salt = aether_core::rand::bytes::<16>().to_vec();
        Self::from_plaintext_with_params(&normalized, salt, DEFAULT_M_KIB, DEFAULT_T_COST, DEFAULT_P_COST)
    }

    /// Derives a verifier with explicit Argon2id parameters (used by tests for fast synthetic checks).
    pub fn from_plaintext_with_params(
        passcode: &str,
        salt: Vec<u8>,
        m_kib: u32,
        t_cost: u32,
        p_cost: u32,
    ) -> Result<Self, String> {
        let normalized = normalize_passcode(passcode);
        let raw = argon2id(normalized.as_bytes(), &salt, &[], &[], m_kib, t_cost, p_cost, TAG_LEN)?;
        let digest: [u8; TAG_LEN] = raw.try_into().map_err(|_| "unexpected argon2id output length".to_owned())?;
        Ok(Self { m_kib, t_cost, p_cost, salt, digest })
    }

    /// Parses a PHC-style string: `$argon2id$m=16384,t=3,p=1$<std-b64-salt>$<std-b64-hash>`
    /// (also accepts `$argon2id$v=19$m=...,t=...,p=...$<salt>$<hash>`).
    pub fn parse_phc(phc: &str) -> Result<Self, String> {
        let parts: Vec<&str> = phc.trim().split('$').collect();
        let (params_str, salt_b64, hash_b64) = match parts.as_slice() {
            ["", "argon2id", params, salt, hash] => (*params, *salt, *hash),
            ["", "argon2id", "v=19", params, salt, hash] => (*params, *salt, *hash),
            _ => return Err("expected $argon2id$[v=19$]m=...,t=...,p=...$<salt>$<hash>".into()),
        };
        let (mut m_kib, mut t_cost, mut p_cost) = (0u32, 0u32, 0u32);
        for kv in params_str.split(',') {
            let Some((k, v)) = kv.split_once('=') else {
                return Err(format!("invalid argon2id parameter {kv:?}"));
            };
            let n: u32 = v.parse().map_err(|_| format!("invalid integer for {k}"))?;
            match k {
                "m" => m_kib = n,
                "t" => t_cost = n,
                "p" => p_cost = n,
                _ => return Err(format!("unknown argon2id parameter {k:?}")),
            }
        }
        if m_kib < 8 * p_cost.max(1) || m_kib > 262_144 || t_cost == 0 || t_cost > 32 || p_cost == 0 || p_cost > 8 {
            return Err("argon2id parameters out of bounds".into());
        }
        let decode = |s: &str| b64::decode(s).map_err(|e| e.to_string());
        let salt = decode(salt_b64)?;
        if salt.len() < 8 || salt.len() > 64 {
            return Err("argon2id salt must be 8..=64 bytes".into());
        }
        let hash = decode(hash_b64)?;
        let digest: [u8; TAG_LEN] = hash.try_into().map_err(|_| "argon2id hash must be 32 bytes".to_owned())?;
        Ok(Self { m_kib, t_cost, p_cost, salt, digest })
    }

    /// Constant-time Argon2id verification; normalizes Persian (`۰–۹`) and Arabic-Indic (`٠–٩`) digits first.
    pub fn verify(&self, candidate: &str) -> bool {
        let normalized = normalize_passcode(candidate);
        if normalized.is_empty() || normalized.len() > 128 {
            return false;
        }
        match argon2id(normalized.as_bytes(), &self.salt, &[], &[], self.m_kib, self.t_cost, self.p_cost, TAG_LEN) {
            Ok(out) => bool::from(out.as_slice().ct_eq(&self.digest)),
            Err(_) => false,
        }
    }
}

/// Trims whitespace and converts Persian (`۰–۹`) and Arabic-Indic (`٠–٩`) digits to ASCII `0–9`.
pub fn normalize_passcode(raw: &str) -> String {
    raw.trim()
        .chars()
        .map(|c| match c {
            '\u{06F0}'..='\u{06F9}' => char::from(b'0' + (c as u32 - 0x06F0) as u8),
            '\u{0660}'..='\u{0669}' => char::from(b'0' + (c as u32 - 0x0660) as u8),
            other => other,
        })
        .collect()
}

// ---- Pure-Rust RFC 9106 Argon2id (v = 0x13) + RFC 7693 Blake2b-512 ----

const ARGON2_VERSION: u32 = 0x13;
const ARGON2_TYPE_ID: u32 = 2;
const SYNC_POINTS: usize = 4;

/// Computes RFC 9106 Argon2id (`v = 0x13`, `y = 2`).
#[allow(clippy::too_many_arguments)]
pub fn argon2id(
    password: &[u8],
    salt: &[u8],
    secret: &[u8],
    associated_data: &[u8],
    m_kib: u32,
    t_cost: u32,
    p_cost: u32,
    tag_len: usize,
) -> Result<Vec<u8>, String> {
    if p_cost == 0 || t_cost == 0 || tag_len < 4 || salt.len() < 8 {
        return Err("invalid argon2id arguments".into());
    }
    let p = p_cost as usize;
    let min_blocks = 8 * p;
    let m = (m_kib as usize).max(min_blocks);
    let q = (m / (SYNC_POINTS * p)) * SYNC_POINTS;
    let seg_len = q / SYNC_POINTS;
    let total_blocks = q * p;

    let mut h0_in = Vec::with_capacity(40 + password.len() + salt.len() + secret.len() + associated_data.len());
    h0_in.extend_from_slice(&p_cost.to_le_bytes());
    h0_in.extend_from_slice(&(tag_len as u32).to_le_bytes());
    h0_in.extend_from_slice(&m_kib.to_le_bytes());
    h0_in.extend_from_slice(&t_cost.to_le_bytes());
    h0_in.extend_from_slice(&ARGON2_VERSION.to_le_bytes());
    h0_in.extend_from_slice(&ARGON2_TYPE_ID.to_le_bytes());
    push_len_prefixed(&mut h0_in, password);
    push_len_prefixed(&mut h0_in, salt);
    push_len_prefixed(&mut h0_in, secret);
    push_len_prefixed(&mut h0_in, associated_data);
    let h0 = blake2b(&h0_in, 64);

    let mut mem = vec![[0u64; 128]; total_blocks];
    let mut init_in = [0u8; 72];
    init_in[..64].copy_from_slice(&h0);
    for lane in 0..p {
        init_in[68..72].copy_from_slice(&(lane as u32).to_le_bytes());
        for idx in 0..2u32 {
            init_in[64..68].copy_from_slice(&idx.to_le_bytes());
            let blk = h_prime(&init_in, 1024);
            bytes_to_block(&blk, &mut mem[lane * q + idx as usize]);
        }
    }

    let zero_block = [0u64; 128];
    let mut addr_input = [0u64; 128];
    let mut addr_block = [0u64; 128];

    for pass in 0..t_cost as usize {
        for slice in 0..SYNC_POINTS {
            let data_independent = pass == 0 && slice < 2;
            for lane in 0..p {
                let mut addr_counter = 0u64;
                if data_independent {
                    addr_input = [0u64; 128];
                    addr_input[0] = pass as u64;
                    addr_input[1] = lane as u64;
                    addr_input[2] = slice as u64;
                    addr_input[3] = total_blocks as u64;
                    addr_input[4] = u64::from(t_cost);
                    addr_input[5] = u64::from(ARGON2_TYPE_ID);
                }

                let start_idx = if pass == 0 && slice == 0 { 2 } else { 0 };
                for idx in start_idx..seg_len {
                    let cur_offset = slice * seg_len + idx;
                    let prev_offset = if cur_offset == 0 { q - 1 } else { cur_offset - 1 };
                    let prev_idx = lane * q + prev_offset;
                    let cur_idx = lane * q + cur_offset;

                    let (j1, j2) = if data_independent {
                        if idx % 128 == 0 || (start_idx == 2 && idx == 2) {
                            addr_counter += 1;
                            addr_input[6] = addr_counter;
                            let tmp = compress(&zero_block, &addr_input);
                            addr_block = compress(&zero_block, &tmp);
                        }
                        let w = addr_block[idx % 128];
                        (w as u32, (w >> 32) as u32)
                    } else {
                        let w = mem[prev_idx][0];
                        (w as u32, (w >> 32) as u32)
                    };

                    let ref_lane = if pass == 0 && slice == 0 { lane } else { (j2 as usize) % p };
                    let same_lane = ref_lane == lane;
                    let ref_area = if pass == 0 {
                        if slice == 0 {
                            idx - 1
                        } else if same_lane {
                            slice * seg_len + idx - 1
                        } else {
                            slice * seg_len - usize::from(idx == 0)
                        }
                    } else if same_lane {
                        q - seg_len + idx - 1
                    } else {
                        q - seg_len - usize::from(idx == 0)
                    };

                    let rel = map_ref_index(j1, ref_area);
                    let start_pos = if pass != 0 && slice != SYNC_POINTS - 1 { (slice + 1) * seg_len } else { 0 };
                    let ref_offset = (start_pos + rel) % q;
                    let ref_idx = ref_lane * q + ref_offset;

                    let next = compress(&mem[prev_idx], &mem[ref_idx]);
                    if pass == 0 {
                        mem[cur_idx] = next;
                    } else {
                        for (dst, src) in mem[cur_idx].iter_mut().zip(next.iter()) {
                            *dst ^= *src;
                        }
                    }
                }
            }
        }
    }

    let mut final_block = mem[q - 1];
    for lane in 1..p {
        let last = &mem[lane * q + q - 1];
        for (dst, src) in final_block.iter_mut().zip(last.iter()) {
            *dst ^= *src;
        }
    }
    let mut final_bytes = [0u8; 1024];
    for (i, w) in final_block.iter().enumerate() {
        final_bytes[i * 8..i * 8 + 8].copy_from_slice(&w.to_le_bytes());
    }
    Ok(h_prime(&final_bytes, tag_len))
}

fn push_len_prefixed(buf: &mut Vec<u8>, data: &[u8]) {
    buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
    buf.extend_from_slice(data);
}

fn map_ref_index(j1: u32, ref_area: usize) -> usize {
    let x = (u64::from(j1) * u64::from(j1)) >> 32;
    let y = ((ref_area as u64) * x) >> 32;
    ref_area - 1 - (y as usize)
}

fn bytes_to_block(src: &[u8], dst: &mut [u64; 128]) {
    for (i, &chunk) in src.as_chunks::<8>().0.iter().take(128).enumerate() {
        dst[i] = u64::from_le_bytes(chunk);
    }
}

/// Variable-length hash function `H'` (RFC 9106 §3.3).
fn h_prime(input: &[u8], out_len: usize) -> Vec<u8> {
    let mut prefixed = Vec::with_capacity(4 + input.len());
    prefixed.extend_from_slice(&(out_len as u32).to_le_bytes());
    prefixed.extend_from_slice(input);
    if out_len <= 64 {
        return blake2b(&prefixed, out_len);
    }
    let r = out_len.div_ceil(32) - 2;
    let mut out = Vec::with_capacity(out_len);
    let mut v = blake2b(&prefixed, 64);
    out.extend_from_slice(&v[..32]);
    for _ in 1..r {
        v = blake2b(&v, 64);
        out.extend_from_slice(&v[..32]);
    }
    let rem = out_len - 32 * r;
    let last = blake2b(&v, rem);
    out.extend_from_slice(&last);
    out
}

#[inline]
fn f_blamka(a: u64, b: u64) -> u64 {
    let lo = (a & 0xffff_ffff).wrapping_mul(b & 0xffff_ffff);
    a.wrapping_add(b).wrapping_add(lo.wrapping_shl(1))
}

#[inline]
fn gb(a: &mut u64, b: &mut u64, c: &mut u64, d: &mut u64) {
    *a = f_blamka(*a, *b);
    *d = (*d ^ *a).rotate_right(32);
    *c = f_blamka(*c, *d);
    *b = (*b ^ *c).rotate_right(24);
    *a = f_blamka(*a, *b);
    *d = (*d ^ *a).rotate_right(16);
    *c = f_blamka(*c, *d);
    *b = (*b ^ *c).rotate_right(63);
}

#[inline]
fn permute_16(v: &mut [u64; 16]) {
    macro_rules! g {
        ($a:expr, $b:expr, $c:expr, $d:expr) => {{
            let (mut a, mut b, mut c, mut d) = (v[$a], v[$b], v[$c], v[$d]);
            gb(&mut a, &mut b, &mut c, &mut d);
            v[$a] = a;
            v[$b] = b;
            v[$c] = c;
            v[$d] = d;
        }};
    }
    g!(0, 4, 8, 12);
    g!(1, 5, 9, 13);
    g!(2, 6, 10, 14);
    g!(3, 7, 11, 15);
    g!(0, 5, 10, 15);
    g!(1, 6, 11, 12);
    g!(2, 7, 8, 13);
    g!(3, 4, 9, 14);
}

/// Argon2 compression function `G(X, Y)` (RFC 9106 §3.5).
fn compress(x: &[u64; 128], y: &[u64; 128]) -> [u64; 128] {
    let mut r = [0u64; 128];
    for i in 0..128 {
        r[i] = x[i] ^ y[i];
    }
    let mut z = r;

    // Row-wise P on 8 rows of 16 u64s
    for row in 0..8 {
        let base = row * 16;
        let mut block = [0u64; 16];
        block.copy_from_slice(&z[base..base + 16]);
        permute_16(&mut block);
        z[base..base + 16].copy_from_slice(&block);
    }

    // Column-wise P on 8 columns of 8 pairs of u64s
    for col in 0..8 {
        let c = col * 2;
        let mut block = [0u64; 16];
        for row in 0..8 {
            block[row * 2] = z[row * 16 + c];
            block[row * 2 + 1] = z[row * 16 + c + 1];
        }
        permute_16(&mut block);
        for row in 0..8 {
            z[row * 16 + c] = block[row * 2];
            z[row * 16 + c + 1] = block[row * 2 + 1];
        }
    }

    for i in 0..128 {
        z[i] ^= r[i];
    }
    z
}

const BLAKE2B_IV: [u64; 8] = [
    0x6a09_e667_f3bc_c908,
    0xbb67_ae85_84ca_a73b,
    0x3c6e_f372_fe94_f82b,
    0xa54f_f53a_5f1d_36f1,
    0x510e_527f_ade6_82d1,
    0x9b05_688c_2b3e_6c1f,
    0x1f83_d9ab_fb41_bd6b,
    0x5be0_cd19_137e_2179,
];

const BLAKE2B_SIGMA: [[usize; 16]; 10] = [
    [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15],
    [14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3],
    [11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4],
    [7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8],
    [9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13],
    [2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9],
    [12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11],
    [13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10],
    [6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5],
    [10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0],
];

/// Unkeyed RFC 7693 Blake2b with output length `1..=64`.
fn blake2b(input: &[u8], out_len: usize) -> Vec<u8> {
    let mut h = BLAKE2B_IV;
    h[0] ^= 0x0101_0000 ^ (out_len as u64);

    let mut offset = 0usize;
    let mut t: u128 = 0;

    while input.len().saturating_sub(offset) > 128 {
        t += 128;
        blake2b_compress(&mut h, &input[offset..offset + 128], t, false);
        offset += 128;
    }

    let rem = &input[offset..];
    t += rem.len() as u128;
    let mut last_block = [0u8; 128];
    last_block[..rem.len()].copy_from_slice(rem);
    blake2b_compress(&mut h, &last_block, t, true);

    let mut out = vec![0u8; 64];
    for (i, w) in h.iter().enumerate() {
        out[i * 8..i * 8 + 8].copy_from_slice(&w.to_le_bytes());
    }
    out.truncate(out_len);
    out
}

fn blake2b_compress(h: &mut [u64; 8], block: &[u8], t: u128, last: bool) {
    let mut m = [0u64; 16];
    for (i, &chunk) in block.as_chunks::<8>().0.iter().take(16).enumerate() {
        m[i] = u64::from_le_bytes(chunk);
    }
    let mut v = [0u64; 16];
    v[..8].copy_from_slice(h);
    v[8..].copy_from_slice(&BLAKE2B_IV);
    v[12] ^= t as u64;
    v[13] ^= (t >> 64) as u64;
    if last {
        v[14] = !v[14];
    }

    for round in 0..12 {
        let s = &BLAKE2B_SIGMA[round % 10];
        macro_rules! mix {
            ($a:expr, $b:expr, $c:expr, $d:expr, $x:expr, $y:expr) => {{
                v[$a] = v[$a].wrapping_add(v[$b]).wrapping_add($x);
                v[$d] = (v[$d] ^ v[$a]).rotate_right(32);
                v[$c] = v[$c].wrapping_add(v[$d]);
                v[$b] = (v[$b] ^ v[$c]).rotate_right(24);
                v[$a] = v[$a].wrapping_add(v[$b]).wrapping_add($y);
                v[$d] = (v[$d] ^ v[$a]).rotate_right(16);
                v[$c] = v[$c].wrapping_add(v[$d]);
                v[$b] = (v[$b] ^ v[$c]).rotate_right(63);
            }};
        }
        mix!(0, 4, 8, 12, m[s[0]], m[s[1]]);
        mix!(1, 5, 9, 13, m[s[2]], m[s[3]]);
        mix!(2, 6, 10, 14, m[s[4]], m[s[5]]);
        mix!(3, 7, 11, 15, m[s[6]], m[s[7]]);
        mix!(0, 5, 10, 15, m[s[8]], m[s[9]]);
        mix!(1, 6, 11, 12, m[s[10]], m[s[11]]);
        mix!(2, 7, 8, 13, m[s[12]], m[s[13]]);
        mix!(3, 4, 9, 14, m[s[14]], m[s[15]]);
    }

    for i in 0..8 {
        h[i] ^= v[i] ^ v[i + 8];
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    #[test]
    fn blake2b_rfc7693_abc_vector() {
        let got = blake2b(b"abc", 64);
        let expected = concat!(
            "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1",
            "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923"
        );
        assert_eq!(crate::phone::hex(&got), expected);
    }

    #[test]
    fn argon2id_matches_rfc9106_section_5_3_test_vector() {
        // RFC 9106 §5.3: p=4, T=32, m=32, t=3, v=0x13, P=0x01*32, S=0x02*16, K=0x03*8, X=0x04*12
        let tag = argon2id(&[0x01; 32], &[0x02; 16], &[0x03; 8], &[0x04; 12], 32, 3, 4, 32).unwrap();
        assert_eq!(crate::phone::hex(&tag), "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659");
    }

    #[test]
    fn verifier_accepts_ascii_and_persian_digits_and_rejects_wrong_input() {
        let v = PasscodeVerifier::from_plaintext_with_params("731904", vec![0x42; 16], 64, 2, 1).unwrap();
        assert!(v.verify("731904"));
        assert!(v.verify("  ۷۳۱۹۰۴ \n"));
        assert!(v.verify("٧٣١٩٠٤"));
        assert!(!v.verify("731905"));
        assert!(!v.verify(""));
    }

    #[test]
    fn phc_round_trip_parses_and_verifies() {
        let salt = b"synthetic-salt-1";
        let tag = argon2id(b"demo-pass", salt, &[], &[], 64, 2, 1, 32).unwrap();
        let phc = format!("$argon2id$v=19$m=64,t=2,p=1${}${}", b64::encode(salt), b64::encode(&tag));
        let v = PasscodeVerifier::parse_phc(&phc).unwrap();
        assert!(v.verify("demo-pass"));
        assert!(!v.verify("wrong"));
    }
}
