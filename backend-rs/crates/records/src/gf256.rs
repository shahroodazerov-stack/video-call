//! Pure-Rust, zero-unsafe systematic Cauchy Reed-Solomon erasure code over GF(2^8).
//!
//! Uses primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11d) with generator 2.
//! Every k x k submatrix of the (k + m) x k systematic Cauchy generator matrix is
//! guaranteed non-singular for k + m <= 256.

use std::io;

const INVALID: io::ErrorKind = io::ErrorKind::InvalidData;

struct Tables {
    exp: [u8; 510],
    log: [u8; 256],
}

const fn build_tables() -> Tables {
    let mut exp = [0u8; 510];
    let mut log = [0u8; 256];
    let mut x: u16 = 1;
    let mut i = 0;
    while i < 255 {
        exp[i] = x as u8;
        exp[i + 255] = x as u8;
        log[x as usize] = i as u8;
        x <<= 1;
        if x & 0x100 != 0 {
            x ^= 0x11d;
        }
        i += 1;
    }
    Tables { exp, log }
}

const GF: Tables = build_tables();

#[inline]
const fn gf_mul(a: u8, b: u8) -> u8 {
    if a == 0 || b == 0 {
        0
    } else {
        GF.exp[GF.log[a as usize] as usize + GF.log[b as usize] as usize]
    }
}

#[inline]
const fn gf_inv(a: u8) -> u8 {
    GF.exp[255 - GF.log[a as usize] as usize]
}

/// Systematic GF(2^8) Reed-Solomon encoder/decoder for `data_shards + parity_shards <= 256`.
pub(crate) struct ReedSolomon {
    data: usize,
    parity: usize,
    /// Parity rows: `parity` rows of length `data`, Cauchy entry `1 / ((data + i) ^ j)`.
    cauchy: Vec<u8>,
}

impl ReedSolomon {
    pub(crate) fn new(data: usize, parity: usize) -> io::Result<Self> {
        if data == 0 || parity == 0 || data + parity > 256 {
            return Err(INVALID.into());
        }
        let mut cauchy = Vec::with_capacity(parity * data);
        for i in 0..parity {
            let x = (data + i) as u8;
            for j in 0..data {
                let y = j as u8;
                cauchy.push(gf_inv(x ^ y));
            }
        }
        Ok(Self { data, parity, cauchy })
    }

    pub(crate) const fn data_shard_count(&self) -> usize {
        self.data
    }

    pub(crate) const fn total_shard_count(&self) -> usize {
        self.data + self.parity
    }

    /// Populates parity shards `shards[data..data+parity]` from `shards[0..data]`.
    pub(crate) fn encode(&self, shards: &mut [Vec<u8>]) -> io::Result<()> {
        if shards.len() != self.total_shard_count() {
            return Err(INVALID.into());
        }
        let width = shards[0].len();
        if shards.iter().any(|s| s.len() != width) {
            return Err(INVALID.into());
        }
        let (data_shards, parity_shards) = shards.split_at_mut(self.data);
        for (i, dst) in parity_shards.iter_mut().enumerate() {
            dst.fill(0);
            let row = &self.cauchy[i * self.data..(i + 1) * self.data];
            for (j, &coeff) in row.iter().enumerate() {
                mul_acc(dst, &data_shards[j], coeff);
            }
        }
        Ok(())
    }

    /// Reconstructs missing data shards `0..data` in place from any `data` present shards.
    pub(crate) fn reconstruct_data(&self, shards: &mut [Option<Vec<u8>>]) -> io::Result<()> {
        if shards.len() != self.total_shard_count() {
            return Err(INVALID.into());
        }
        if shards[..self.data].iter().all(Option::is_some) {
            return Ok(());
        }
        let mut present_idx = Vec::with_capacity(self.data);
        let mut width = None;
        for (idx, shard) in shards.iter().enumerate() {
            if let Some(buf) = shard {
                match width {
                    None => width = Some(buf.len()),
                    Some(w) if w != buf.len() => return Err(INVALID.into()),
                    Some(_) => {}
                }
                present_idx.push(idx);
                if present_idx.len() == self.data {
                    break;
                }
            }
        }
        let Some(width) = width else {
            return Err(INVALID.into());
        };
        if present_idx.len() < self.data {
            return Err(INVALID.into());
        }
        let k = self.data;
        let mut sub = vec![0u8; k * k];
        for (row_i, &shard_idx) in present_idx.iter().enumerate() {
            let dst = &mut sub[row_i * k..(row_i + 1) * k];
            if shard_idx < k {
                dst[shard_idx] = 1;
            } else {
                let p = shard_idx - k;
                dst.copy_from_slice(&self.cauchy[p * k..(p + 1) * k]);
            }
        }
        let inv = invert_square(&mut sub, k)?;
        let mut recovered: Vec<Vec<u8>> = Vec::with_capacity(k);
        for row_i in 0..k {
            if let Some(existing) = &shards[row_i] {
                recovered.push(existing.clone());
                continue;
            }
            let mut out = vec![0u8; width];
            let inv_row = &inv[row_i * k..(row_i + 1) * k];
            for (col_j, &coeff) in inv_row.iter().enumerate() {
                if coeff == 0 {
                    continue;
                }
                let src = shards[present_idx[col_j]].as_ref().ok_or(INVALID)?;
                mul_acc(&mut out, src, coeff);
            }
            recovered.push(out);
        }
        for (i, buf) in recovered.into_iter().enumerate() {
            shards[i] = Some(buf);
        }
        Ok(())
    }
}

fn mul_acc(dst: &mut [u8], src: &[u8], coeff: u8) {
    if coeff == 0 {
        return;
    }
    if coeff == 1 {
        for (d, &s) in dst.iter_mut().zip(src.iter()) {
            *d ^= s;
        }
        return;
    }
    let log_c = GF.log[coeff as usize] as usize;
    for (d, &s) in dst.iter_mut().zip(src.iter()) {
        if s != 0 {
            *d ^= GF.exp[log_c + GF.log[s as usize] as usize];
        }
    }
}

fn invert_square(matrix: &mut [u8], n: usize) -> io::Result<Vec<u8>> {
    let mut inv = vec![0u8; n * n];
    for i in 0..n {
        inv[i * n + i] = 1;
    }
    for col in 0..n {
        let pivot = (col..n).find(|&r| matrix[r * n + col] != 0).ok_or(INVALID)?;
        if pivot != col {
            for c in 0..n {
                matrix.swap(col * n + c, pivot * n + c);
                inv.swap(col * n + c, pivot * n + c);
            }
        }
        let scale = gf_inv(matrix[col * n + col]);
        if scale != 1 {
            for c in 0..n {
                matrix[col * n + c] = gf_mul(matrix[col * n + c], scale);
                inv[col * n + c] = gf_mul(inv[col * n + c], scale);
            }
        }
        for r in 0..n {
            if r == col {
                continue;
            }
            let factor = matrix[r * n + col];
            if factor == 0 {
                continue;
            }
            for c in 0..n {
                matrix[r * n + c] ^= gf_mul(factor, matrix[col * n + c]);
                inv[r * n + c] ^= gf_mul(factor, inv[col * n + c]);
            }
        }
    }
    Ok(inv)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn gf256_tables_form_valid_field() {
        let mut seen = [false; 256];
        for (i, &v) in GF.exp[..255].iter().enumerate() {
            assert_ne!(v, 0);
            assert!(!seen[v as usize]);
            seen[v as usize] = true;
            assert_eq!(GF.log[v as usize] as usize, i);
            assert_eq!(gf_mul(v, gf_inv(v)), 1);
        }
    }

    #[test]
    fn recovers_from_mixed_and_pure_parity_subsets() {
        let rs = ReedSolomon::new(10, 48).unwrap();
        let mut shards: Vec<Vec<u8>> = (0..58)
            .map(|i| if i < 10 { (0..120).map(|b| ((i * 31 + b * 7) & 0xff) as u8).collect() } else { vec![0; 120] })
            .collect();
        rs.encode(&mut shards).unwrap();
        let original: Vec<Vec<u8>> = shards[..10].to_vec();

        // Keep only parity shards 10..20.
        let mut recv: Vec<Option<Vec<u8>>> = vec![None; 58];
        for i in 10..20 {
            recv[i] = Some(shards[i].clone());
        }
        rs.reconstruct_data(&mut recv).unwrap();
        for i in 0..10 {
            assert_eq!(recv[i].as_ref().unwrap(), &original[i]);
        }

        // Keep scattered mix of data and high parity indices.
        let mut mixed: Vec<Option<Vec<u8>>> = vec![None; 58];
        for i in [0, 3, 9, 11, 17, 23, 31, 42, 50, 57] {
            mixed[i] = Some(shards[i].clone());
        }
        rs.reconstruct_data(&mut mixed).unwrap();
        for i in 0..10 {
            assert_eq!(mixed[i].as_ref().unwrap(), &original[i]);
        }
    }
}
